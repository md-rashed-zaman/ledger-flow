package com.ledgerflow.core.service;

import com.ledgerflow.core.model.Account;
import com.ledgerflow.core.model.JournalEntry;
import com.ledgerflow.core.model.Transaction;
import com.ledgerflow.core.model.TransferResult;
import com.ledgerflow.core.repository.AccountRepository;
import com.ledgerflow.core.repository.JournalEntryRepository;
import com.ledgerflow.core.repository.TransactionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@Slf4j
@RequiredArgsConstructor
public class LedgerService {

    private final AccountRepository accountRepository;
    private final TransactionRepository transactionRepository;
    private final JournalEntryRepository journalEntryRepository;
    
    private final ApplicationEventPublisher eventPublisher;

    @Transactional
    public void processTransaction(Transaction tx, String currency) {
        log.info("Processing transaction: {}", tx.getReferenceId());

        // 1. IDEMPOTENCY CHECK (The Guard)
        // If we already have a transaction with this ID, stop immediately.
        // Copies that race past this check are stopped by the unique constraint on referenceId.
        if (isAlreadyProcessed(tx)) {
            log.warn("Duplicate transaction detected: {}. Skipping.", tx.getReferenceId());
            return;
        }

        // 2. Fetch and Lock Accounts (held until commit, so balances cannot change under us)
        Map<String, Account> accounts = accountRepository
                .lockByAccountNumbers(List.of(tx.getSourceAccount(), tx.getTargetAccount())).stream()
                .collect(Collectors.toMap(Account::getAccountNumber, Function.identity()));
        Account source = accounts.get(tx.getSourceAccount());
        Account target = accounts.get(tx.getTargetAccount());

        // 3. Validation Logic
        if (source == null || target == null) {
            failTransaction(tx, "Invalid accounts");
            return;
        }

        if (!currency.equals(source.getCurrency()) || !currency.equals(target.getCurrency())) {
            failTransaction(tx, "Currency mismatch");
            return;
        }

        if (source.getBalance().compareTo(tx.getAmount()) < 0) {
            failTransaction(tx, "Insufficient funds");
            return;
        }

        // 4. EXECUTE TRANSFER (Double-Entry Logic)
        
        // A. Update Balances (The Read Cache)
        source.setBalance(source.getBalance().subtract(tx.getAmount()));
        target.setBalance(target.getBalance().add(tx.getAmount()));

        // B. Create Journal Entries (The Source of Truth)
        // Entry 1: Debit the Sender (Negative Amount)
        JournalEntry debitEntry = new JournalEntry(
                tx.getReferenceId(),
                source.getAccountNumber(),
                "DEBIT",
                tx.getAmount().negate() // -100
        );

        // Entry 2: Credit the Receiver (Positive Amount)
        JournalEntry creditEntry = new JournalEntry(
                tx.getReferenceId(),
                target.getAccountNumber(),
                "CREDIT",
                tx.getAmount() // +100
        );

        // Update Transaction Status
        tx.setStatus("COMPLETED");
        tx.setTimestamp(LocalDateTime.now());

        // 5. Save Everything
        accountRepository.save(source);
        accountRepository.save(target);
        transactionRepository.save(tx);
        
        // Save the Double Entries
        journalEntryRepository.save(debitEntry);
        journalEntryRepository.save(creditEntry);

        log.info("✅ Transaction Successful: {}", tx.getReferenceId());

        // 5. NOTIFY (Close the Loop)
        sendNotification(tx.getReferenceId(), "COMPLETED", "Transfer successful");
    }

    /** A reused key with different details is a caller mistake, not a duplicate, so it is rejected. */
    public boolean isAlreadyProcessed(Transaction tx) {
        Transaction existing = transactionRepository.findByReferenceId(tx.getReferenceId()).orElse(null);
        if (existing == null) {
            return false;
        }
        if (!existing.getSourceAccount().equals(tx.getSourceAccount())
                || !existing.getTargetAccount().equals(tx.getTargetAccount())
                || existing.getAmount().compareTo(tx.getAmount()) != 0) {
            throw new IllegalArgumentException(
                    "Idempotency key reused with different details: " + tx.getReferenceId());
        }
        return true;
    }

    private void failTransaction(Transaction tx, String reason) {
        tx.setStatus("FAILED");
        tx.setTimestamp(LocalDateTime.now());
        transactionRepository.save(tx);
        log.error("Transaction failed: {}", reason);
        sendNotification(tx.getReferenceId(), "FAILED", reason);
    }

    private void sendNotification(String refId, String status, String msg) {
        // TransferResultPublisher sends this to Kafka only after the database commit
        eventPublisher.publishEvent(new TransferResult(refId, status, msg));
    }
}