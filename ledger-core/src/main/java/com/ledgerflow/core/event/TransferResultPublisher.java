package com.ledgerflow.core.event;

import com.ledgerflow.core.model.TransferResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@Slf4j
@RequiredArgsConstructor
public class TransferResultPublisher {

    private final KafkaTemplate<String, Object> kafkaTemplate;

    // shortcut: a crash between commit and send loses the result event, add an outbox when a service depends on it
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void publish(TransferResult result) {
        kafkaTemplate.send("transfer-results", result.getReferenceId(), result)
                .whenComplete((sent, error) -> {
                    if (error != null) {
                        log.error("Could not publish result for {}", result.getReferenceId(), error);
                    }
                });
    }
}
