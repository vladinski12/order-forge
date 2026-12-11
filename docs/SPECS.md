# OrderForge — Specification

## 1. Scope

OrderForge takes orders, records the money for each order in a double-entry ledger, and marks the order confirmed once the ledger has recorded it.

In scope:

- Order placement and status
- Double-entry ledger recording
- Event publishing and consumption (RabbitMQ, outbox)

Out of scope:

- Real payments (simulated)
- Frontend
- Ledger corrections (reversal transactions), for now
- Hosting and deployment, for now

## 2. Architecture overview

Services:

1) **Gateway**: JWT auth, routing, rate limiting. Stateless.
2) **Orders**: accepts orders, owns order state.
3) **Ledger**: records balanced transactions.

Communication:

- Client → Gateway → Orders: sync REST (the client needs an immediate answer).
- Orders ↔ Ledger: async events (Ledger can be down without blocking checkout).

Data ownership: each service owns its own database. No service reads another's database; data is shared only through events or APIs.

## 3. Domain flow

### 3.1 Happy path

1) Client sends `POST /orders` through the Gateway.
2) Gateway authenticates and forwards to Orders.
3) Orders saves the order (`PENDING`) and an `order.placed` outbox row in **one DB transaction**, then returns `202 Accepted`.
4) Orders' outbox relay publishes `order.placed`.
5) Ledger consumes it and writes the transaction, entries, and a `ledger.recorded` outbox row in **one DB transaction**, then acks.
6) Ledger's outbox relay publishes `ledger.recorded`.
7) Orders consumes it and sets the order to `CONFIRMED`.
8) Client polls `GET /orders/{id}` to see the status.

Outbox relay: a background process that reads the outbox table and publishes messages to RabbitMQ. It runs in a separate transaction from the main service logic, so a crash never loses a message.
Simply put, the outbox relay is a "publish after commit" mechanism.

### 3.2 Failure paths

- **Ledger down:** `order.placed` stays in the queue and is processed when Ledger is back.
- **Duplicate delivery:** the insert violates `UNIQUE(message_id)`, the transaction rolls back, and the message is acked as already processed.
- **Poison message (malformed):** sent straight to the DLQ without retries.
- **Transient error (e.g. DB timeout):** retried, then sent to the DLQ.
- **Orders crashes after commit, before publish:** the outbox row is still there, so the relay publishes it on restart.
- **Ledger crashes after commit, before publish:** same; the outbox row is still there, so `ledger.recorded` is still sent.

## 4. Event contract

### 4.1 Envelope

| Field | Why |
| --- | --- |
| `messageId` | Deduplication key |
| `type` | Routing and dispatch |
| `version` | Schema evolution |
| `occurredAt` | Ordering and debugging |
| `payload` | Event data |

Rules:

- Money is integer minor units plus `currency`. No floats.
- Consumers ignore unknown fields.
- New fields are optional. A breaking change means a new `version`.

### 4.2 Event types

#### `order.placed`

- **Producer:** Orders
- **Consumer:** Ledger
- **Payload:** `orderId`, `customerId`, `totalAmount` (minor units), `currency`

#### `ledger.recorded`

- **Producer:** Ledger
- **Consumer:** Orders
- **Payload:** `orderId`, `transactionId`

## 5. Ledger service

### 5.1 Responsibility

Consumes `order.placed`, writes one balanced transaction per order, and publishes `ledger.recorded`.

### 5.2 Data model

#### `accounts`

- `id`: UUID, PK
- `name`: TEXT, NOT NULL

Balance = sum of the account's entries. No balance column.

#### `transactions`

- `id`: UUID, PK
- `message_id`: TEXT, NOT NULL, UNIQUE
- `order_id`: UUID, NOT NULL, UNIQUE
- `currency`: CHAR(3), NOT NULL
- `created_at`: TIMESTAMPTZ, NOT NULL

#### `entries`

- `id`: UUID, PK
- `transaction_id`: UUID, NOT NULL, FK → `transactions.id`
- `account_id`: UUID, NOT NULL, FK → `accounts.id`
- `amount`: BIGINT, NOT NULL, `CHECK (amount > 0)`
- `type`: TEXT, NOT NULL, `CHECK (type IN ('DEBIT','CREDIT'))`

### 5.3 Invariants

1) **Debits = credits per transaction.** Enforced by a Postgres `CONSTRAINT TRIGGER ... DEFERRABLE INITIALLY DEFERRED` that checks the sums at commit.
2) **One currency per transaction.** Currency is stored on the transaction, not on entries.
3) **Immutable.** The service's DB user has no `UPDATE` or `DELETE` on ledger tables.
4) **One transaction per order.** `UNIQUE(order_id)`.

### 5.4 Idempotency

- **Key:** `message_id` (redelivery) and `order_id` (business duplicate).
- **Second copy:** the insert hits a UNIQUE violation, rolls back, and is acked as already processed.
- **Concurrent copies:** same; the database lets only one insert win. No locks needed.

### 5.5 Messaging

- **Consumes:** `order.placed`. **Publishes:** `ledger.recorded` (through the outbox).
- **Ack:** after the DB commit, so a crash never loses a message.
- **Retries:** transient errors only, up to 5 times, then DLQ. Permanent errors go straight to the DLQ.
- **Replay:** move the message from the DLQ back to `order.placed`. Idempotency makes this safe.

### 5.6 API

`GET /ledger/entries`: returns `id`, `transaction_id`, `account_id`, `amount`, `type`. Admin only.

No write endpoints. Ledger is written only through events.

### 5.7 Testing

One test per invariant:

- An unbalanced transaction is rejected by the DB.
- Two concurrent copies of the same message produce one transaction.
- The same order with two different `messageId`s produces one transaction.
- An `UPDATE` on `entries` is denied.

## 6. Non-functional requirements

- A duplicate message never produces a second transaction (test in 5.7).
- An event is never lost between DB commit and publish (outbox).

## 7. Security

<!-- Link to docs/threat-model.md. List the decisions the threat model forced into this spec. -->

## 8. Open questions

- Retry backoff: RabbitMQ has no native backoff. Use TTL delay queues or in-process retries?
- Which ledger accounts does an order debit and credit?
