package com.ledgerflow.core.event;

import com.ledgerflow.core.model.Transaction;
import com.ledgerflow.core.model.TransferRequest;
import com.ledgerflow.core.service.LedgerService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
@Slf4j
@RequiredArgsConstructor
public class TransferRequestConsumer {

    private final LedgerService ledgerService;

    // Exceptions are left to the error handler in KafkaErrorConfig (retry, then dead-letter topic)
    @KafkaListener(topics = "transfer-requests", groupId = "ledger-group")
    public void consumeTransferRequest(TransferRequest request) {
        log.info("Received Transfer Request: {}", request);
        validate(request);

        // 1. Map Payload to Transaction Object
        Transaction tx = new Transaction();
        tx.setReferenceId(request.idempotencyKey());
        tx.setSourceAccount(request.sourceAccount());
        tx.setTargetAccount(request.targetAccount());
        tx.setAmount(request.amount());

        // 2. Process the Business Logic
        try {
            ledgerService.processTransaction(tx, request.currency());
        } catch (DataIntegrityViolationException e) {
            // Another copy of this message committed first. Any other violation is a real error.
            if (!ledgerService.isAlreadyProcessed(tx)) {
                throw e;
            }
            log.warn("Duplicate transaction stopped by unique constraint: {}", tx.getReferenceId());
        }
    }

    private void validate(TransferRequest request) {
        if (!StringUtils.hasText(request.idempotencyKey())
                || !StringUtils.hasText(request.sourceAccount())
                || !StringUtils.hasText(request.targetAccount())
                || !StringUtils.hasText(request.currency())) {
            throw new IllegalArgumentException("Missing idempotency key, account or currency");
        }
        if (request.sourceAccount().equals(request.targetAccount())) {
            throw new IllegalArgumentException("Source and target account must be different");
        }
        // The database stores two decimals, so anything finer would be rounded silently
        if (request.amount() == null || request.amount().signum() <= 0 || request.amount().scale() > 2) {
            throw new IllegalArgumentException("Amount must be positive with at most 2 decimals");
        }
    }
}
