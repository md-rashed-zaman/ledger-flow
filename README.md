# LedgerFlow 💸

> An event-driven distributed ledger system for financial transactions.

![Go](https://img.shields.io/badge/Go-1.25+-00ADD8?style=flat&logo=go)
![Java](https://img.shields.io/badge/Java-21%20(Spring%20Boot)-ED8B00?style=flat&logo=openjdk)
![Kafka](https://img.shields.io/badge/Apache%20Kafka-Event%20Streaming-231F20?style=flat&logo=apachekafka)
![Postgres](https://img.shields.io/badge/PostgreSQL-ACID%20Database-336791?style=flat&logo=postgresql)
![Docker](https://img.shields.io/badge/Docker-Containerization-2496ED?style=flat&logo=docker)

## 📖 Overview

LedgerFlow is a banking backend that handles money transfers between accounts. Unlike simple CRUD applications, it uses an **Event-Driven Architecture** to decouple the ingestion layer from the transactional core.

It solves critical FinTech challenges:
- **Double-Spending:** Prevented via idempotency keys (a repeated request is applied once) and row locks (simultaneous transfers cannot spend the same balance).
- **Data Integrity:** Ensured via Double-Entry Bookkeeping (ACID).
- **Resiliency:** Handled via Asynchronous Messaging (Kafka), limited retries, and a dead-letter topic.

## 🏗 System Architecture

The gateway only accepts and queues requests. The ledger core processes them asynchronously and is the only service that touches the database.

```mermaid
flowchart TD
    User[User]
    PG[Payment Gateway<br/>Golang]
    Kafka[Apache Kafka]
    LC[Ledger Core<br/>Spring Boot]
    DB[(PostgreSQL)]

    User -->|POST /transfer| PG
    PG -->|Produces Event| Kafka
    Kafka -->|Consumes Event| LC
    LC -->|Atomic Transaction| DB
    LC -->|Publish Result after Commit| Kafka
    LC -->|Failed Messages| Kafka
```

### Components

**Payment Gateway (Golang):**
- Acts as the entry point (REST API).
- Validates requests and pushes events to Kafka.
- Forwards the amount digit for digit, never as a floating point number.

**Message Broker (Apache Kafka):**
- Buffers requests to handle traffic spikes.
- Decouples the services.

**Ledger Core (Spring Boot 3 + Java 21):**
- Consumes events from Kafka.
- Manages the PostgreSQL database.
- Executes atomic transactions (Debit Sender → Credit Receiver).

## 🔄 Data Flow (Sequence)

How a transaction moves through the system:

```mermaid
sequenceDiagram
    participant U as User
    participant G as Go Gateway
    participant K as Kafka
    participant J as Java Core
    participant D as PostgreSQL

    U->>G: POST /transfer (Amount: $100)
    activate G
    G->>G: Validate Request
    G->>K: Publish to transfer-requests
    G-->>U: 202 Accepted
    deactivate G
    
    activate J
    K->>J: Consume Event
    J->>D: BEGIN TRANSACTION
    J->>D: Check Idempotency Key
    J->>D: Lock Both Accounts & Check Currency and Balance
    alt Currency Mismatch or Insufficient Funds
        J->>D: Record FAILED Transaction
    else Sufficient Funds
        J->>D: Debit Alice / Credit Bob
    end
    J->>D: COMMIT TRANSACTION
    J->>K: Publish COMPLETED or FAILED to transfer-results
    deactivate J
```

## 🛠 Tech Stack

| Component | Technology | Reason |
|-----------|-----------|--------|
| Ingestion Service | Golang (Gin) | Low memory footprint, goroutine per request. |
| Core Service | Java 21 (Spring Boot) | Robust ecosystem for complex transaction management (JPA/Hibernate). |
| Messaging | Apache Kafka | Durable event streaming and decoupling. |
| Database | PostgreSQL | ACID compliance for financial data. |
| Infrastructure | Docker Compose | Orchestration of the multi-container environment. |

## 🚀 Getting Started

### Prerequisites

- Docker & Docker Compose
- Curl (for testing)

### Installation & Running

**1. Clone the repository**

```bash
git clone https://github.com/md-rashed-zaman/ledger-flow.git
cd ledger-flow
```

**2. Start the System**

This command builds the Go and Java images and starts them with Kafka, Zookeeper, Postgres, Kafka UI, and Swagger UI.

```bash
docker compose up --build -d
```

**3. Verify Status**

Ensure all seven containers are up:

```bash
docker ps
```

If a container cannot start because a port is taken, free it or change the host port in `docker-compose.yml`. The stack uses 5432, 8080, 8081, 8082, 8083, and 9092.

**4. API Documentation**
View the interactive Swagger/OpenAPI documentation here:
[http://localhost:8083](http://localhost:8083)

## 🧪 Testing the API

The system automatically seeds two test accounts on startup:
- `ACC_ALICE` (Balance: $1000)
- `ACC_BOB` (Balance: $0)

### 1. Initiate a Transfer ($100 from Alice to Bob)

```bash
curl -X POST http://localhost:8081/api/v1/transfer \
  -H "Content-Type: application/json" \
  -d '{
    "idempotency_key": "tx-unique-001",
    "source_account": "ACC_ALICE",
    "target_account": "ACC_BOB",
    "amount": 100.00,
    "currency": "USD"
  }'
```

### 2. Check Transaction Status (Database)

```bash
docker exec -it ledger_postgres psql -U ledger_user -d ledger_db -c "SELECT * FROM transactions;"
```

### 3. View Kafka Messages

Open your browser and navigate to the Kafka UI:
```
http://localhost:8080
```

### 4. Run the Automated Tests

The ledger core tests start real PostgreSQL and Kafka containers with Testcontainers, so they need Docker, Java 21, and Maven. The gateway tests need Go.

```bash
(cd ledger-core && mvn test)
(cd payment-gateway && go test ./...)
```

They cover:
- A normal transfer, insufficient funds, and a currency mismatch.
- The same message delivered twice, copies racing each other, and a reused key with different details.
- 60 simultaneous transfers from one account, and transfers in opposite directions without a deadlock.
- A temporary failure that succeeds on retry, and a permanent one that reaches the dead-letter topic.
- Exact amounts through the gateway and the ledger, and rejection of invalid requests.

## 🛡 Design Decisions

### Why Hybrid (Go + Java)?

I utilized Go for the gateway to leverage its goroutines for handling concurrent connections efficiently. Java/Spring Boot was chosen for the core ledger because of its mature ORM (Hibernate) and transaction management capabilities, which are critical for ensuring financial correctness.

### Handling Failures

- **Gateway Startup:** The Go producer tries to connect to Kafka up to 15 times, waiting a fixed 2 seconds between attempts.
- **Consumer Retries:** If processing fails, the Ledger Core retries with exponential backoff (1s, 2s, 4s), then moves the message to the `transfer-requests.DLT` topic. Invalid messages go there without retries. Nothing replays that topic automatically.
- **Idempotency:** The Ledger Core checks `reference_id` before processing. If two copies race past that check, the unique constraint on the column stops the second one and it is treated as already processed. A key reused with a different amount or account is not a duplicate, so it goes to the dead-letter topic.
- **Concurrency:** Both account rows are locked (`SELECT ... FOR NO KEY UPDATE`) in account number order, so simultaneous transfers cannot overwrite a balance and opposite transfers cannot deadlock.
- **Money:** Amounts are exact decimals from the JSON request to the `numeric(38,2)` columns. Amounts with more than 2 decimal places are rejected.
- **Currency:** There is no conversion. A transfer is recorded as `FAILED` unless its currency matches both accounts.
- **Result Events:** Published only after the database commit. A crash between the commit and the publish loses the event but not the transfer. PostgreSQL is the source of truth, and a transactional outbox would close that gap.

## ⚠️ Current Limitations

- There is no authentication, so anyone who can reach the API can request a transfer.
- The API has no endpoint to look up the result of a transfer. Check the database or the `transfer-results` topic.
- The default setup has one partition and one consumer, so transfers are processed one at a time.

## 🔮 Future Improvements

- Add authentication and a check that the caller owns the source account.
- Add a transfer status endpoint.
- Replay messages from the dead-letter topic.
- Use versioned database migrations instead of Hibernate schema updates.
- Implement Distributed Tracing (Jaeger/OpenTelemetry).
- Add Kubernetes (Helm Charts) for cloud deployment.