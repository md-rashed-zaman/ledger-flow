package model

import (
	"encoding/json"
	"regexp"
	"strings"
)

type TransferRequest struct {
	IdempotencyKey string      `json:"idempotency_key" binding:"required"` // Unique ID to prevent double spending
	SourceAccount  string      `json:"source_account" binding:"required"`
	TargetAccount  string      `json:"target_account" binding:"required,nefield=SourceAccount"`
	Amount         json.Number `json:"amount" binding:"required"`         // Kept as text, a float64 would round it
	Currency       string      `json:"currency" binding:"required,len=3"` // e.g., USD
}

// Matches the numeric(38,2) columns in PostgreSQL
var amountFormat = regexp.MustCompile(`^[0-9]{1,36}(\.[0-9]{1,2})?$`)

// HasValidAmount reports whether the amount is above zero with at most 2 decimals.
func (r TransferRequest) HasValidAmount() bool {
	amount := r.Amount.String()
	return amountFormat.MatchString(amount) && strings.Trim(amount, "0.") != ""
}
