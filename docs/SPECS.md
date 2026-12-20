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
- **Duplicate delivery:** the insert finds the `message_id` or `order_id` already stored (`ON CONFLICT DO NOTHING`), writes nothing, and the message is acked as already processed.
- **Conflicting duplicate:** an `order.placed` whose `messageId` or `orderId` is already recorded, but for a different order, amount or currency: sent to the DLQ as a permanent error; nothing is written.
- **Poison message (malformed):** sent straight to the DLQ without retries.
- **Transient error (e.g. DB timeout):** retried with backoff, then sent to the DLQ (§5.5).
- **Orders crashes after commit, before publish:** the outbox row is still there, so the relay publishes it on restart.
- **Ledger crashes after commit, before publish:** same; the outbox row is still there, so `ledger.recorded` is still sent.
- **Ledger crashes after commit, before ack:** RabbitMQ redelivers the message; it is handled as a duplicate delivery.

## 4. Event contract

### 4.1 Envelope

| Field | Why | Format |
| --- | --- | --- |
| `messageId` | Deduplication key | Non-blank string, at most 128 characters. Producers emit a UUIDv7. |
| `type` | Routing and dispatch | Event name, e.g. `order.placed`. Also the routing key. |
| `version` | Schema evolution | Integer, starting at 1. |
| `occurredAt` | Ordering and debugging | ISO-8601 timestamp in UTC, with offset. |
| `payload` | Event data | JSON object. |

Rules:

- Money is integer minor units plus `currency`. No floats.
- Consumers ignore unknown fields.
- New fields are optional. A breaking change means a new `version`.
- A consumer sends a message with an unknown `type` or `version` to the DLQ. So a consumer deploys support for a new `version` before any producer emits it.
- Messages are JSON, at most 64 KiB. Larger messages are malformed.
- AMQP properties mirror the envelope: `message_id` = `messageId`, `type` = `type`, `content_type` = `application/json`. The body is authoritative.
- A re-published event keeps its `messageId`.

### 4.2 Event types

#### `order.placed`

- **Producer:** Orders
- **Consumer:** Ledger
- **Payload:** `orderId` (UUID), `customerId`, `totalAmount` (minor units: a JSON integer from 1 to 2^63−1; a fraction, an exponent or anything out of range is malformed), `currency` (three uppercase letters, ISO 4217)

#### `ledger.recorded`

- **Producer:** Ledger
- **Consumer:** Orders
- **Payload:** `orderId` (UUID), `transactionId` (UUID)

### 4.3 Topology (RabbitMQ)

- Each producer owns one durable topic exchange: `orders.events`, `ledger.events`. The routing key is the event `type`.
- Each consumer owns its queues and bindings. Ledger:
  - `ledger.order-placed`: quorum queue, bound to `orders.events` with `order.placed`. Arguments: `x-dead-letter-exchange: ledger.dlx`, `x-delivery-limit: 10`, `x-dead-letter-strategy: at-least-once`, `x-overflow: reject-publish`. The delivery limit only bounds broker redeliveries (crashes, requeues); retries happen in-process (§5.5).
  - `ledger.dlx`: fanout exchange, so a message reaches the DLQ whatever its routing key.
  - `ledger.order-placed.dlq`: quorum queue bound to `ledger.dlx`, with no dead-lettering of its own.
- Each service declares its own topology at startup. A consumer also declares the exchange it binds to, with identical arguments, so it can start before the producer exists.
- Publishers use publisher confirms and `mandatory`. A message the broker did not confirm, or could not route to any queue, counts as not published.

## 5. Ledger service

### 5.1 Responsibility

Consumes `order.placed`, writes one balanced transaction per order, and publishes `ledger.recorded`.

### 5.2 Data model

#### `currencies`

- `code`: CHAR(3), PK (ISO 4217, e.g. `EUR`)

The currencies the ledger accepts, seeded by migration (EUR in V1); the service never creates them. `accounts` and `transactions` reference it, so an unknown code is rejected with SQLSTATE `23503` (foreign key violation). Rows are never changed or deleted (§5.3).

#### `accounts`

- `id`: UUID, PK
- `name`: TEXT, NOT NULL
- `currency`: CHAR(3), NOT NULL, FK → `currencies.code`
- `UNIQUE (name, currency)`

Balance = sum of the account's entries. No balance column. Accounts are seeded by migration with fixed ids; the service never creates them. An account can be renamed, but its `currency` never changes and it is never deleted (§5.3).

#### `transactions`

- `id`: UUID, PK
- `message_id`: TEXT, NOT NULL, UNIQUE, 1 to 128 characters
- `order_id`: UUID, NOT NULL, UNIQUE
- `currency`: CHAR(3), NOT NULL, FK → `currencies.code`
- `created_at`: TIMESTAMPTZ, NOT NULL, the start time of the DB transaction that inserted the row
- `created_xact`: XID8, NOT NULL, the id of that DB transaction

A trigger always sets `created_at` and `created_xact`, whatever the client sends (§5.3).

#### `entries`

- `id`: UUID, PK
- `transaction_id`: UUID, NOT NULL, FK → `transactions.id`
- `account_id`: UUID, NOT NULL, FK → `accounts.id`
- `amount`: BIGINT, NOT NULL, `CHECK (amount > 0)`
- `type`: TEXT, NOT NULL, `CHECK (type IN ('DEBIT','CREDIT'))`
- `created_at`: TIMESTAMPTZ, NOT NULL, default `now()`; `ledger_app` may not set it (§5.3)

#### `outbox`

- `id`: BIGINT identity, PK (publish order)
- `message_id`: UUID, NOT NULL, UNIQUE (the event's `messageId`, reused on re-publish)
- `type`: TEXT, NOT NULL
- `envelope`: JSONB, NOT NULL (the complete message as published)
- `created_at`: TIMESTAMPTZ, NOT NULL, default `now()`
- `published_at`: TIMESTAMPTZ, NULL until the broker confirms

Published rows are kept.

#### Accounts per order

For each supported currency there is one pair of accounts:

- `payments-clearing`: asset, the money the (simulated) payment provider owes us.
- `sales-revenue`: revenue.

Each order debits `payments-clearing` and credits `sales-revenue` with `totalAmount`. A currency is supported once it has a `currencies` row and its account pair, starting with EUR; adding a currency is one migration that seeds both. An order in any other currency is a permanent error.

### 5.3 Invariants

1) **Debits = credits per transaction.** Enforced by Postgres `CONSTRAINT TRIGGER ... DEFERRABLE INITIALLY DEFERRED` on **both** `entries` and `transactions` (after insert), checking at commit that the transaction has at least one entry and that its debits equal its credits. The trigger on `transactions` catches a transaction with no entries. A `BEFORE INSERT` trigger on `entries` rejects an entry whose transaction was not inserted by the same DB transaction, so a committed transaction can never gain entries, not even a balanced pair. Mechanism: a `BEFORE INSERT` trigger on `transactions` sets `created_xact` to `pg_current_xact_id()` (the current DB transaction's id) and `created_at` to `now()` (its start time), and the trigger on `entries` requires both to equal the parent's. The id is 64-bit, so it never wraps around, and it is the top-level id, so savepoints don't affect it. Ids start again in a new database cluster, so after a dump and restore an old row's id can come up again; its `created_at` still can't match. This fails closed: an entry whose parent doesn't exist or isn't visible yet is rejected too, before the foreign key is checked. The trigger functions pin `search_path` with `pg_temp` last, so a temporary table can't stand in for a ledger table. The service also checks balance in code before inserting.
2) **One currency per transaction.** Currency is stored on the transaction, not on entries. The same deferred trigger checks that every entry's account has the transaction's currency.
3) **Immutable.** The ledger tables are `currencies`, `accounts`, `transactions` and `entries`. `ledger_app` has no `UPDATE`, `DELETE` or `TRUNCATE` on them. In addition, triggers raise on any `UPDATE`, `DELETE` or `TRUNCATE` of `currencies`, `transactions` and `entries`, and on any `DELETE`, `TRUNCATE` or change of `currency` in `accounts`, so these statements fail for the schema owner too, unless a migration visibly drops a trigger. Structure changes by the owner (`DROP TABLE`, `ALTER COLUMN ... USING`) don't fire triggers; review every migration for them. `outbox` is not a ledger table: `ledger_app` may set `published_at`.
4) **One transaction per order.** `UNIQUE(order_id)`.

All ledger triggers raise SQLSTATE `23514` (`check_violation`), so the service classifies their errors as permanent (§5.5).

#### Roles and grants

| Role | Used by | Privileges |
| --- | --- | --- |
| `ledger_owner` | Migrations only | Owns the schema |
| `ledger_app` | The running service | `SELECT` on `currencies`, `accounts`; `SELECT, INSERT` on `transactions`, `entries` (no `INSERT` on `entries.created_at`); `SELECT, INSERT, UPDATE (published_at)` on `outbox` |
| `ledger_readonly` | Debugging | `SELECT` on all tables |

- Migrations (Flyway) run as `ledger_owner` in a separate one-shot step, never at service startup. The running service never holds owner credentials.
- Roles and their passwords are created outside migrations, by a superuser (locally and in the tests by `services/ledger/db/init-roles.sh`). The `GRANT`s live in migrations and use the role names above directly.
- No ledger role is a superuser or a member of another role, and only `ledger_owner` owns anything.
- None of the three may create temporary tables: they are found before real ones, so they could stand in for ledger tables in the service's own queries. Nor may they create large objects (files stored inside Postgres), which table permissions don't cover.
- The service's environment holds only the `ledger_app` password. Locally it has its own `services/ledger/.env`, separate from the one `compose.yaml` reads.
- `ledger_app` has `idle_in_transaction_session_timeout` set (30 s) by the same script, because `ledger_owner` may not change another role. With it, a transaction stuck waiting on the broker can't hold locks and a connection indefinitely.

### 5.4 Idempotency

- **Key:** `message_id` (redelivery) and `order_id` (business duplicate).
- **Write:** `INSERT INTO transactions ... ON CONFLICT DO NOTHING RETURNING id`. No row returned means already processed: write nothing else (no entries, no outbox row), commit, ack.
- **Conflicting duplicate:** when no row is returned, look up the stored transaction by `message_id` or `order_id`. Ack only if exactly one transaction is found and it has the same `order_id`, the same currency, and DEBIT entries that sum to `totalAmount`. Anything else is a conflicting duplicate: permanent error, DLQ.
- **Concurrent copies:** the second insert waits for the first one's commit, then conflicts. If the first rolls back, the second inserts normally. No locks needed. This holds because the consumer's DB transaction runs at `READ COMMITTED` (the Postgres default); at stricter isolation levels the second copy would fail with a serialization error instead.

### 5.5 Messaging

- **Consumes:** `order.placed` from `ledger.order-placed`. **Publishes:** `ledger.recorded` (through the outbox).
- **Ack:** after the DB commit, so a crash never loses a message. The listener container acks automatically when the listener returns, and the listener commits its DB transaction explicitly before returning. No transaction annotation around the listener and no RabbitMQ channel transactions.
- **Permanent errors** go straight to the DLQ: malformed JSON, missing or invalid fields, unknown `type` or `version`, a `totalAmount` that is not a positive integer, a currency without accounts, a conflicting duplicate, a failed balance check in code, a message over 64 KiB, and any DB error that would repeat on retry: SQLSTATE class `22` (invalid data) and class `23` (constraint violations, including the ledger triggers; the unique keys of §5.4 never raise).
- **Transient errors** are everything else. They are retried in-process with exponential backoff: up to 5 retries, at 0.5, 1, 2, 4 and 8 s, then DLQ.
- **DLQ:** the service republishes the failed message to `ledger.dlx` with `mandatory` and the reason in headers (`x-exception-message` and a capped stack trace; no secrets). It acks the original only once the broker has confirmed **and** routed the copy; otherwise the original is requeued, and the queue's delivery limit (§4.3) bounds that loop.
- **Replay:** move the message from `ledger.order-placed.dlq` back to `ledger.order-placed`, directly to the queue rather than through `orders.events`, so other consumers don't receive it again. Idempotency makes this safe.
- **Outbox relay:** a scheduled job inside the service, about every 500 ms. In one DB transaction it selects up to 50 unpublished rows in `id` order `FOR UPDATE SKIP LOCKED`, publishes each, waits at most 5 s for the confirms, sets `published_at` on the ones confirmed and routed, and commits. The rest stay for the next run. A crash after publishing and before the commit re-publishes with the same `messageId` (at-least-once; consumers deduplicate). `SKIP LOCKED` lets several replicas run the relay safely.

### 5.6 API

`GET /ledger/entries`: returns `id`, `transaction_id`, `account_id`, `amount`, `type`. Admin only. Deferred until the gateway exists.

- The ledger validates the JWT itself (signature, issuer, audience, expiry) and checks the admin claim server-side. It never trusts identity headers set by the gateway.
- Keyset pagination, at most 100 entries per page.

No write endpoints. Ledger is written only through events.

### 5.7 Testing

One test per invariant, against a real Postgres (and a real RabbitMQ for messaging):

- An unbalanced transaction is rejected by the DB at commit.
- A transaction with no entries is rejected at commit.
- An entry whose transaction was inserted by another DB transaction is rejected by the `BEFORE INSERT` trigger at insert time, before any balance check runs.
- A balanced pair of entries added to an already committed transaction is rejected.
- An entry for a restored transaction whose `created_xact` equals the current id is rejected, because its `created_at` differs.
- An entry whose account currency differs from the transaction's is rejected.
- An entry with `amount` ≤ 0 is rejected.
- An account or transaction whose currency is not in `currencies` is rejected.
- `UPDATE`, `DELETE` and `TRUNCATE` on every ledger table, and `INSERT` on `currencies` and `accounts`, are denied for `ledger_app` (SQLSTATE `42501`). Its grants are exactly the ones in §5.3.
- `ledger_app` can't disable triggers, switch to another role, or create tables, temporary ones included. Neither it nor `ledger_readonly` can create large objects.
- `ledger_app` can't set `created_at` on an entry.
- The append-only triggers block `UPDATE`, `DELETE` and `TRUNCATE` of `currencies`, `transactions` and `entries`, and `DELETE`, `TRUNCATE` and currency changes of `accounts`, even for `ledger_owner`.
- `ledger_readonly` can read but not write.
- Two concurrent copies of the same message produce one transaction.
- The same order with two different `messageId`s produces one transaction.
- A conflicting duplicate (same `messageId` with a different `orderId`; same `orderId` with a different amount or currency) goes to the DLQ and writes nothing.
- A duplicate is acked without a second transaction or outbox row.
- A malformed message goes to the DLQ on the first attempt, with a reason header; this includes a fractional `totalAmount`.
- A DB error of class `22` or `23` goes to the DLQ on the first attempt.
- A transient error is retried 5 times, then goes to the DLQ with a reason header.
- A DLQ republish that is not routed leaves the original unacked.
- A commit followed by a crash before the ack produces one transaction.
- A committed outbox row is published and marked; with the broker down it stays and is published later; an unroutable message stays unpublished.

## 6. Non-functional requirements

- A duplicate message never produces a second transaction (test in 5.7).
- An event is never lost between DB commit and publish (outbox).

## 7. Security

<!-- Link to docs/threat-model.md. List the decisions the threat model forced into this spec. -->

## 8. Open questions

None open.

### Decisions

- **Retry backoff:** in-process exponential backoff, 5 retries over about 15 s, then DLQ (§5.5). Why: simplest to build and test; covers short outages, and longer ones end in the DLQ for replay.
- **Accounts per order:** debit `payments-clearing`, credit `sales-revenue`, one pair per currency (§5.2). Why: balances never mix currencies, and the seeded accounts define the supported currencies.
- **Currencies as a table, not a format check** (§5.2). Why: one list of allowed codes instead of a pattern repeated in each table, and it also rejects well-formed but unsupported codes such as `XYZ`.
- **Idempotent write:** `ON CONFLICT DO NOTHING` instead of catching a unique violation (§5.4). Why: the same database guarantee, without exception-driven flow or aborted transactions.
- **Conflicting duplicate → DLQ** (§5.4). Why: it signals a bug upstream and must not disappear silently.
- **Balance triggers on both tables, plus a check in code** (§5.3). Why: closes the empty-transaction hole, and the code gives clearer errors.
- **Append-only triggers on top of grants** (§5.3). Why: even a migration run as the owner can't rewrite history silently.
- **Committed transactions can't gain entries** (`BEFORE INSERT` trigger on `entries`, §5.3). Why: a balanced pair added later would pass the balance check and silently double an order's amount.
- **`created_xact` column instead of `xmin`** (§5.3). Why: `xmin` is 32-bit and wraps around, so a new DB transaction could one day match an old ledger transaction and add entries to it.
- **Creation time checked next to `created_xact`** (§5.3). Why: after a restore into a new cluster an old id can come up again, and this keeps old transactions closed without relying on a manual restore step.
- **Conflict check by both keys** (§5.4). Why: a reused `messageId` for a different order must not be acked as "already processed".
- **Fanout DLX; DLQ republish counts only if confirmed and routed** (§4.3, §5.5). Why: the broker confirms unroutable messages too, so a confirm alone could ack a message that never reached the DLQ.
- **Quorum queue delivery limit 10, at-least-once dead-lettering** (§4.3). Why: bounds a requeue loop without the broker dropping the message.
- **Deterministic DB errors are permanent** (§5.5). Why: retrying them only blocks a consumer thread for 15 s before the same failure.
- **Role names written directly in migrations** (§5.3). Why: they are fixed by this spec, so placeholders would only add configuration.
- **No temporary tables for ledger roles** (§5.3). Why: they could trick the service's own queries; the triggers are already protected.
- **The service can't set `entries.created_at`** (§5.3). Why: a compromised service could otherwise back-date entries; a missing permission needs no extra trigger and fails with a clear error.
- **No large objects for ledger roles** (§5.3). Why: even a read-only user could fill the disk with them, and the ledger doesn't use them.
- **A separate local env file for the service** (§5.3). Why: one shared file would hand the running service the owner's password.
- **Three roles; migrations as a separate step** (§5.3). Why: a compromised service can't drop the triggers or grant itself `UPDATE`.
- **DLQ by republishing with reason headers** (§5.5). Why: whoever inspects or replays the DLQ sees why each message is there.
- **Producer-owned exchanges, consumer-owned queues** (§4.3). Why: ownership mirrors database-per-service, and replay can target a single queue.
- **Outbox relay by polling with `SKIP LOCKED`** (§5.5). Why: no new infrastructure, and safe with several replicas.
- **Lenient `messageId`** (any string up to 128 characters) (§4.1). Why: strict about what the ledger needs, lenient about the rest.
- **Admin endpoint deferred** (§5.6). Why: its auth depends on the gateway's tokens.
- **Ledger stack:** Java 25, Spring Boot 4.2, Maven, Spring JDBC (`JdbcClient`, plain SQL), Flyway, Testcontainers. Why: already installed and allowed by the sandbox; plain SQL keeps the database rules visible.
