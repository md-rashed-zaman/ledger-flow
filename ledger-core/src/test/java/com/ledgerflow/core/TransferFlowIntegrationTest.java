package com.ledgerflow.core;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.StringUtils;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Drives the service only through Kafka and checks PostgreSQL and the output topics.
 * Four partitions and four listener threads make transfers really run at the same time.
 */
@SpringBootTest(properties = "spring.kafka.listener.concurrency=4")
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class TransferFlowIntegrationTest {

    private static final int PARTITIONS = 4;
    private static final Duration TIMEOUT = Duration.ofSeconds(40);

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");

    @Container
    @ServiceConnection
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.5.0"));

    @TestConfiguration
    static class Topics {
        @Bean
        NewTopic transferRequests() {
            return new NewTopic("transfer-requests", PARTITIONS, (short) 1);
        }
    }

    static KafkaProducer<String, String> producer;
    static KafkaConsumer<String, String> output;
    static final List<ConsumerRecord<String, String>> received = new ArrayList<>();

    @Autowired
    JdbcTemplate jdbc;

    @BeforeAll
    static void openClients() {
        producer = new KafkaProducer<>(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()),
                new StringSerializer(), new StringSerializer());
        output = new KafkaConsumer<>(Map.of("bootstrap.servers", KAFKA.getBootstrapServers(),
                "group.id", "test-output", "auto.offset.reset", "earliest", "metadata.max.age.ms", "500"),
                new StringDeserializer(), new StringDeserializer());
        output.subscribe(List.of("transfer-results", "transfer-requests.DLT"));
    }

    @AfterAll
    static void closeClients() {
        producer.close();
        output.close();
    }

    @BeforeEach
    void resetAccounts() {
        jdbc.execute("TRUNCATE transactions, journal_entries");
        setBalance("ACC_ALICE", "1000.00");
        setBalance("ACC_BOB", "0.00");
    }

    @AfterEach
    void removeInjectedFailure() {
        jdbc.execute("DROP TRIGGER IF EXISTS fail_at_commit ON journal_entries");
        jdbc.execute("DROP SEQUENCE IF EXISTS attempts");
    }

    @Test
    void normalTransferMovesMoneyAndWritesBothEntries() {
        send("normal", "ACC_ALICE", "ACC_BOB", "100.50");

        awaitResult("normal", "COMPLETED");
        assertThat(balance("ACC_ALICE")).isEqualByComparingTo("899.50");
        assertThat(balance("ACC_BOB")).isEqualByComparingTo("100.50");
        assertThat(entry("normal", "DEBIT")).isEqualByComparingTo("-100.50");
        assertThat(entry("normal", "CREDIT")).isEqualByComparingTo("100.50");
    }

    @Test
    void amountsStayExact() {
        setBalance("ACC_ALICE", "90071992547409931.23");

        // More digits than a double can hold
        send("exact", "ACC_ALICE", "ACC_BOB", "90071992547409931.22");
        awaitResult("exact", "COMPLETED");
        assertThat(balance("ACC_ALICE")).isEqualByComparingTo("0.01");

        // A whole number too big for an int
        setBalance("ACC_ALICE", "3000000000.00");
        send("big-whole", "ACC_ALICE", "ACC_BOB", "3000000000");
        awaitResult("big-whole", "COMPLETED");
        assertThat(balance("ACC_ALICE")).isEqualByComparingTo("0");
    }

    @Test
    void sameMessageDeliveredTwiceIsAppliedOnce() {
        send("twice", "ACC_ALICE", "ACC_BOB", "100.00");
        send("twice", "ACC_ALICE", "ACC_BOB", "100.00");
        // Same key means same partition, so once this one is done both copies have been handled
        producer.send(new ProducerRecord<>("transfer-requests", "twice",
                json("after-twice", "ACC_ALICE", "ACC_BOB", "1.00")));

        awaitResult("after-twice", "COMPLETED");
        assertThat(balance("ACC_ALICE")).isEqualByComparingTo("899.00");
        assertThat(count("transactions", "reference_id = 'twice'")).isEqualTo(1);
        assertThat(count("journal_entries", "transaction_id = 'twice'")).isEqualTo(2);
        assertThat(records("transfer-results", "twice")).hasSize(1);
    }

    @Test
    void reusedKeyWithDifferentDetailsIsDeadLetteredAndLeavesTheFirstTransferAlone() {
        send("reused", "ACC_ALICE", "ACC_BOB", "100.00");
        send("reused", "ACC_ALICE", "ACC_BOB", "500.00");

        awaitRecord("transfer-requests.DLT", "reused");
        assertThat(records("transfer-requests.DLT", "reused").get(0).value()).contains("500.00");
        assertThat(balance("ACC_ALICE")).isEqualByComparingTo("900.00");
        assertThat(records("transfer-results", "reused")).hasSize(1);
    }

    @Test
    void duplicatesRacingEachOtherAreStoppedByTheUniqueConstraint(CapturedOutput log) throws Exception {
        try (Connection blocker = jdbc.getDataSource().getConnection()) {
            blocker.setAutoCommit(false);
            blocker.createStatement().execute("SELECT * FROM accounts FOR UPDATE");

            for (int partition = 0; partition < PARTITIONS; partition++) {
                producer.send(new ProducerRecord<>("transfer-requests", partition, "race",
                        json("race", "ACC_ALICE", "ACC_BOB", "100.00")));
            }
            // All four copies are now past the duplicate check and waiting on the database
            await().atMost(TIMEOUT).until(() -> count("pg_locks", "NOT granted") == PARTITIONS);
            blocker.rollback();
        }

        awaitResult("race", "COMPLETED");
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(StringUtils.countOccurrencesOf(
                log.getOut(), "Duplicate transaction stopped by unique constraint: race")).isEqualTo(PARTITIONS - 1));
        assertThat(balance("ACC_ALICE")).isEqualByComparingTo("900.00");
        assertThat(count("journal_entries", "transaction_id = 'race'")).isEqualTo(2);
        assertThat(records("transfer-results", "race")).hasSize(1);
        assertThat(records("transfer-requests.DLT", "race")).isEmpty();
    }

    @Test
    void manySimultaneousTransfersNeverLoseAnUpdateOrOverdraw() {
        // $1000 covers exactly 50 of these 60 transfers
        for (int i = 0; i < 60; i++) {
            send("many-" + i, "ACC_ALICE", "ACC_BOB", "20.00");
        }

        await().atMost(TIMEOUT).until(() -> count("transactions", "reference_id LIKE 'many-%'") == 60);
        assertThat(balance("ACC_ALICE")).isEqualByComparingTo("0.00");
        assertThat(balance("ACC_BOB")).isEqualByComparingTo("1000.00");
        assertThat(count("transactions", "status = 'COMPLETED'")).isEqualTo(50);
        assertThat(count("transactions", "status = 'FAILED'")).isEqualTo(10);
    }

    @Test
    void transfersInOppositeDirectionsDoNotDeadlock(CapturedOutput log) {
        setBalance("ACC_BOB", "1000.00");
        for (int i = 0; i < 100; i++) {
            boolean forward = i % 2 == 0;
            send("opposite-" + i, forward ? "ACC_ALICE" : "ACC_BOB", forward ? "ACC_BOB" : "ACC_ALICE", "10.00");
        }

        await().atMost(TIMEOUT).until(() -> count("transactions", "status = 'COMPLETED'") == 100);
        assertThat(balance("ACC_ALICE")).isEqualByComparingTo("1000.00");
        assertThat(balance("ACC_BOB")).isEqualByComparingTo("1000.00");
        assertThat(log.getOut()).doesNotContain("deadlock detected");
    }

    @Test
    void insufficientFundsIsRecordedAsFailedAndMovesNothing() {
        send("poor", "ACC_ALICE", "ACC_BOB", "1000.01");

        awaitResult("poor", "FAILED");
        assertThat(balance("ACC_ALICE")).isEqualByComparingTo("1000.00");
        assertThat(balance("ACC_BOB")).isEqualByComparingTo("0.00");
        assertThat(count("journal_entries", "transaction_id = 'poor'")).isZero();
        assertThat(count("transactions", "reference_id = 'poor' AND status = 'FAILED'")).isEqualTo(1);
    }

    @Test
    void currencyThatDoesNotMatchTheAccountsIsRecordedAsFailedAndMovesNothing() {
        producer.send(new ProducerRecord<>("transfer-requests", "euros",
                json("euros", "ACC_ALICE", "ACC_BOB", "100.00").replace("USD", "EUR")));

        awaitResult("euros", "FAILED");
        assertThat(records("transfer-results", "euros").get(0).value()).contains("Currency mismatch");
        assertThat(balance("ACC_ALICE")).isEqualByComparingTo("1000.00");
        assertThat(balance("ACC_BOB")).isEqualByComparingTo("0.00");
        assertThat(count("journal_entries", "transaction_id = 'euros'")).isZero();
    }

    @Test
    void transferThatKeepsFailingIsRetriedThenDeadLetteredAndNeverAnnounced() {
        failCommits("commit-fails", 1000);

        send("commit-fails", "ACC_ALICE", "ACC_BOB", "100.00");

        awaitRecord("transfer-requests.DLT", "commit-fails");
        assertThat(records("transfer-requests.DLT", "commit-fails").get(0).value()).contains("\"amount\":100.00");
        // First attempt plus three retries
        assertThat(jdbc.queryForObject("SELECT last_value FROM attempts", Long.class)).isEqualTo(4);
        assertThat(balance("ACC_ALICE")).isEqualByComparingTo("1000.00");
        assertThat(count("transactions", "reference_id = 'commit-fails'")).isZero();
        assertThat(records("transfer-results", "commit-fails")).isEmpty();
    }

    @Test
    void temporaryFailureIsRetriedAndSucceeds() {
        failCommits("flaky", 2);

        send("flaky", "ACC_ALICE", "ACC_BOB", "100.00");

        awaitResult("flaky", "COMPLETED");
        assertThat(balance("ACC_ALICE")).isEqualByComparingTo("900.00");
        assertThat(records("transfer-results", "flaky")).hasSize(1);
        assertThat(records("transfer-requests.DLT", "flaky")).isEmpty();
    }

    @Test
    void invalidMessagesGoStraightToTheDeadLetterTopic() {
        producer.send(new ProducerRecord<>("transfer-requests", "not-json", "not json"));
        send("negative", "ACC_ALICE", "ACC_BOB", "-50.00");
        send("sub-cent", "ACC_ALICE", "ACC_BOB", "0.001");
        send("same-account", "ACC_ALICE", "ACC_ALICE", "10.00");

        awaitRecord("transfer-requests.DLT", "not-json");
        awaitRecord("transfer-requests.DLT", "same-account");
        awaitRecord("transfer-requests.DLT", "negative");
        awaitRecord("transfer-requests.DLT", "sub-cent");
        assertThat(records("transfer-requests.DLT", "not-json").get(0).value()).isEqualTo("not json");
        assertThat(count("transactions", "true")).isZero();
        assertThat(balance("ACC_ALICE")).isEqualByComparingTo("1000.00");
    }

    // --- helpers ---

    /** Makes PostgreSQL reject the COMMIT itself, for the first {@code times} attempts. */
    private void failCommits(String referenceId, int times) {
        // Sequences are not rolled back, so this counts attempts across failed transactions
        jdbc.execute("CREATE SEQUENCE attempts");
        jdbc.execute("""
                CREATE OR REPLACE FUNCTION fail_at_commit() RETURNS trigger AS $$
                BEGIN
                    IF nextval('attempts') <= %d THEN RAISE EXCEPTION 'injected commit failure'; END IF;
                    RETURN NULL;
                END $$ LANGUAGE plpgsql""".formatted(times));
        jdbc.execute("""
                CREATE CONSTRAINT TRIGGER fail_at_commit AFTER INSERT ON journal_entries
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                WHEN (NEW.transaction_id = '%s' AND NEW.type = 'DEBIT')
                EXECUTE FUNCTION fail_at_commit()""".formatted(referenceId));
    }

    private void send(String referenceId, String source, String target, String amount) {
        producer.send(new ProducerRecord<>("transfer-requests", referenceId, json(referenceId, source, target, amount)));
    }

    private String json(String referenceId, String source, String target, String amount) {
        return """
                {"idempotency_key":"%s","source_account":"%s","target_account":"%s","amount":%s,"currency":"USD"}"""
                .formatted(referenceId, source, target, amount);
    }

    private void awaitResult(String referenceId, String status) {
        awaitRecord("transfer-results", referenceId);
        assertThat(records("transfer-results", referenceId).get(0).value()).contains("\"" + status + "\"");
    }

    private void awaitRecord(String topic, String key) {
        await().atMost(TIMEOUT).until(() -> !records(topic, key).isEmpty());
    }

    private List<ConsumerRecord<String, String>> records(String topic, String key) {
        output.poll(Duration.ofMillis(300)).forEach(received::add);
        return received.stream().filter(r -> r.topic().equals(topic) && key.equals(r.key())).toList();
    }

    private void setBalance(String account, String balance) {
        jdbc.update("UPDATE accounts SET balance = ? WHERE account_number = ?", new BigDecimal(balance), account);
    }

    private BigDecimal balance(String account) {
        return jdbc.queryForObject("SELECT balance FROM accounts WHERE account_number = ?", BigDecimal.class, account);
    }

    private BigDecimal entry(String referenceId, String type) {
        return jdbc.queryForObject("SELECT amount FROM journal_entries WHERE transaction_id = ? AND type = ?",
                BigDecimal.class, referenceId, type);
    }

    private int count(String table, String condition) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE " + condition, Integer.class);
    }
}
