package com.ledgerflow.core.model;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;

// The event published by the Go gateway
public record TransferRequest(
        @JsonProperty("idempotency_key") String idempotencyKey,
        @JsonProperty("source_account") String sourceAccount,
        @JsonProperty("target_account") String targetAccount,
        @JsonProperty("amount") BigDecimal amount,
        @JsonProperty("currency") String currency) {
}
