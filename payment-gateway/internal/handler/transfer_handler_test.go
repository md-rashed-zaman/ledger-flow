package handler

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/gin-gonic/gin"
	"go.uber.org/zap"
)

type fakeProducer struct{ sent []string }

func (f *fakeProducer) SendTransferEvent(_ string, payload interface{}) error {
	b, err := json.Marshal(payload)
	f.sent = append(f.sent, string(b))
	return err
}

func (f *fakeProducer) Close() error { return nil }

func post(amount string) (int, []string) { return postTo("B", amount) }

func postTo(target, amount string) (int, []string) {
	gin.SetMode(gin.TestMode)
	producer := &fakeProducer{}
	r := gin.New()
	r.POST("/api/v1/transfer", NewTransferHandler(producer, zap.NewNop()).CreateTransfer)

	body := `{"idempotency_key":"k","source_account":"A","target_account":"` + target + `","amount":` + amount + `,"currency":"USD"}`
	w := httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/api/v1/transfer", strings.NewReader(body)))
	return w.Code, producer.sent
}

func TestAmountIsForwardedDigitForDigit(t *testing.T) {
	for _, amount := range []string{"100", "100.50", "0.01", "90071992547409931.22"} {
		code, sent := post(amount)
		if code != http.StatusAccepted || len(sent) != 1 || !strings.Contains(sent[0], `"amount":`+amount+`,`) {
			t.Errorf("amount %s: status %d, sent %v", amount, code, sent)
		}
	}
}

func TestInvalidAmountIsRejected(t *testing.T) {
	for _, amount := range []string{"0", "0.00", "-5", "0.001", "1e400", "1e2147483647", "null", `""`, `"abc"`} {
		if code, sent := post(amount); code != http.StatusBadRequest || len(sent) != 0 {
			t.Errorf("amount %s: status %d, sent %v", amount, code, sent)
		}
	}
}

func TestTransferToSameAccountIsRejected(t *testing.T) {
	if code, sent := postTo("A", "10.00"); code != http.StatusBadRequest || len(sent) != 0 {
		t.Errorf("status %d, sent %v", code, sent)
	}
}
