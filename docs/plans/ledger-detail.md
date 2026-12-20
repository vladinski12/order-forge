# Ledger service plan (services/ledger)

## Context

The ledger is first in the build order and `services/` is empty. It unblocks #1 (hooks need build tooling), #2 (read-only role needs a running Postgres with migrations), #6 (Claude review waits on Semgrep + SCA, which #8 says arrive with the ledger) and #7 (worktrees need the event contract settled). Approach: settle the design in SPECS first, then a skeleton split into four small PRs (2a–2d; 2a is written by hand by the author and already builds, tests and runs in CI), then grow PR by PR, each proving SPECS invariants against real Postgres/RabbitMQ (Testcontainers).

Environment: Java 25 (Temurin) + Maven via SDKMAN; sandbox allows Maven Central and `~/.m2`. The Docker socket is blocked in the sandbox, so `./mvnw verify` (ITs) runs unsandboxed behind an approval prompt; `./mvnw test` (unit only) runs sandboxed.

## PR sequence

1. **docs(ledger): settle ledger design in SPECS** (docs only; details below). Settles the event contract and unblocks #7.
2. **Skeleton**, four PRs (exact scope below):
   - **2a feat(ledger): skeleton that builds, runs and is tested in CI**: written by hand by the author, CI workflow included. Unblocks #1.
   - **2b feat(ledger): balance triggers and seeded accounts**: `Money`, the code-side balance rule and their unit tests are written by hand by the author; Claude writes the triggers, their ITs and ArchUnit.
   - **2c feat(ledger): roles, grants and append-only triggers**. Unblocks #2.
   - **2d ci: Semgrep and Dependabot for Maven**.
3. **ci(ledger): OWASP Dependency-Check**: Maven plugin 13.x, fails at CVSS 7 or higher; suppression file with a reason and an end date per entry; OSS Index off. Runs on main (nightly and when the libraries change) download the NVD data with the `NVD_API_KEY` secret and save it with actions/cache; PRs that change the libraries scan with that copy, without the key. With Semgrep from 2d, unblocks #6. After merge: user marks `dependency-check` as a required check.
4. **#1 Claude Code hooks**: PostToolUse Spotless apply/check on `services/ledger/**/*.java`; Stop runs `./mvnw test` when ledger files changed; `stop_hook_active` guard.
5. **#2 read-only DB access**: `ledger_readonly` already exists from 2c; verify sandboxed `psql` reaches `127.0.0.1:5433`, document in CLAUDE.md.
6. **feat(ledger): record order idempotently with outbox row**: RecordOrder use case; `transactions` insert with `ON CONFLICT DO NOTHING RETURNING id`; entries; outbox row; one DB tx. Code-side balance check. Conflict check (same order, different amount/currency → `ConflictingDuplicateException`, permanent). Migration adds `outbox` + grants.
   Tests: two concurrent copies (latch) → one txn; same order, two messageIds → one txn; conflicting duplicate → permanent error, nothing written; failure mid-write → no outbox row; duplicate writes no second outbox row.
7. **feat(ledger): consume order.placed**: Spring AMQP topology, envelope validation, 64 KiB cap, error classification, in-process retry, RepublishMessageRecoverer (with confirms) to DLX, AUTO ack with explicit TransactionTemplate commit; compose adds RabbitMQ.
   Tests: happy path; duplicate acked, one txn; poison → DLQ on the first attempt with a reason header; transient (injected) → 1+5 attempts → DLQ with reason; conflict → DLQ with reason; unknown fields ignored; unknown version → DLQ; commit then crash before ack → redelivered → one txn.
8. **feat(ledger): outbox relay publishes ledger.recorded**: `@Scheduled` ~500ms; `FOR UPDATE SKIP LOCKED` batch of 50; publisher confirms + mandatory; mark `published_at` only for rows confirmed and routed.
   Tests: committed row published and marked; broker down → row stays, publishes after recovery; unroutable → stays unpublished; crash between publish and mark → re-published with the same messageId; two relays don't double-publish in the normal case.

- **Deferred:** `GET /ledger/entries` until the gateway exists. Replay tooling stays with the "RabbitMQ DLX/replay" build-order item.

## Decisions (to record in SPECS in PR 1)

| Area | Decision |
| --- | --- |
| Toolchain | Java 25, Spring Boot 4.2.0, Maven + wrapper (only-script), Flyway + Testcontainers 2.x at Boot-managed versions, Postgres 18 / RabbitMQ 4.x images pinned by digest, Spotless + palantir-java-format |
| Persistence | `JdbcClient` + plain SQL (README "JPA" → "Spring JDBC") |
| Structure | Light hexagonal: `domain` (pure Java: Money, balance rule), `application` (use case + ports), `adapters/{amqp,jdbc,outbox}`; ArchUnit enforces that domain imports no Spring or adapters |
| Idempotency (§5.4) | `INSERT … ON CONFLICT DO NOTHING RETURNING id`; no row → look up by `message_id` or `order_id`; same order, currency and DEBIT total → write nothing, commit, ack; anything else → permanent → DLQ. READ COMMITTED |
| Balance (§5.3.1) | Deferred constraint triggers on **both** `entries` and `transactions`: ≥1 entry, Σdebit = Σcredit, every entry's account currency = transaction currency. `BEFORE INSERT` on `entries`: parent `created_xact = pg_current_xact_id()` (64-bit) and `created_at = now()`, both set by a trigger on `transactions`, so a committed transaction can't gain entries. Plus a code-side check. Triggers raise SQLSTATE 23514 |
| Immutability (§5.3.3) | Grants (primary) **plus** BEFORE UPDATE/DELETE/TRUNCATE triggers on `currencies`, `transactions` and `entries` that always raise; on `accounts`, DELETE/TRUNCATE and currency changes raise. `accounts` has `UNIQUE(name, currency)` |
| Roles | `ledger_owner` (schema owner, migrations only); `ledger_app` (SELECT currencies/accounts; SELECT+INSERT transactions/entries, except `entries.created_at`; SELECT+INSERT+UPDATE(published_at) outbox); `ledger_readonly` (SELECT). Roles from `services/ledger/db/init-roles.sh`; GRANTs in Flyway with fixed role names |
| Migrations | Separate one-shot step, never at app startup (`spring.flyway.enabled=false`). Local: Flyway CLI image as compose service `ledger-migrate`, same version as Boot's Flyway. k8s Job later |
| Accounts (§8) | Per-currency pair seeded by migration with fixed UUIDs: debit `payments-clearing`, credit `sales-revenue`; `accounts.currency` column; start with EUR; currency without accounts → permanent → DLQ |
| Retries (§8) | In-process exponential backoff: 1 attempt + 5 retries (0.5/1/2/4/8 s), then DLQ. Permanent (straight to DLQ): malformed JSON, missing/invalid fields, unknown type/version, amount ≤ 0, unsupported currency, conflicting duplicate, code-side balance failure. Everything else is transient |
| Ack | Container AUTO ack; listener commits via TransactionTemplate before returning; no `@Transactional` on the listener, no channel transactions; prefetch ~10, concurrency 2–4 |
| DLQ | RepublishMessageRecoverer with confirms + `mandatory` → `ledger.dlx` with `x-exception-message` / capped stack-trace headers; the original is acked only once the copy is confirmed and routed, else requeued |
| Topology | Per-producer durable topic exchanges `orders.events` / `ledger.events`, routing key = event type; ledger owns quorum queue `ledger.order-placed` (`x-delivery-limit: 10`, at-least-once dead-lettering, `x-overflow: reject-publish`) → fanout DLX `ledger.dlx` → `ledger.order-placed.dlq`; declared via Declarables; a consumer also declares the exchange it binds to, with identical args |
| Envelope (§4) | `messageId`: producers emit UUIDv7, consumers accept any non-blank string ≤128 chars; `type` = event name; `version` integer from 1; `occurredAt` ISO-8601 UTC; AMQP `message_id`/`type`/`content_type` mirror it; max 64 KiB; ledger.recorded messageId fixed on the outbox row |
| Outbox relay | In-process poller, SKIP LOCKED, confirms + mandatory, published rows kept (no DELETE grant) |
| Admin API (§5.6) | Deferred until after the gateway; the ledger will validate the JWT itself (resource server, admin claim server-side, no trusted gateway headers) and use keyset pagination, max 100 |
| Tests / sandbox | Surefire unit tests sandboxed; Failsafe `*IT` via an approval prompt (Docker socket stays out of the sandbox) |
| CI | 2a: build + test + Spotless. 2d: Semgrep (p/java, p/secrets, p/github-actions, SARIF; findings block) + Dependabot maven. PR 3: Dependency-Check (nightly, and on PRs that change libraries). No `paths:` filters on required workflows: a `changes` job gates jobs with `if:` |

## PR 1 — exact scope (docs only)

- `docs/SPECS.md`: §4 envelope rules + new §4.3 topology; §5.2 add `accounts.currency`, `outbox` table; §5.3 triggers on both tables, currency-match check, append-only triggers, roles and grants; §5.4 ON CONFLICT + conflict rule; §5.5 retry policy, ack mode, DLQ republish with reason, 64 KiB cap; §5.6 deferral + auth/pagination rules; §5.7 extended test list; §8 move both answered questions into a "Decisions" list with one-line rationale each.
- `README.md`: "JPA" → "Spring JDBC" in the Spring rationale.
- `CLAUDE.md`: idempotency bullet wording (ON CONFLICT), roles/migrate-step bullet.

## PR 2 — exact scope (skeleton, four PRs)

### 2a — builds, runs, tested in CI (written by hand by the author)

- `services/ledger/`: `pom.xml` (Boot 4.2.0 parent, Java 25; JDBC, Flyway + `flyway-database-postgresql`, Actuator, web starter, Postgres driver; test: Boot test, Testcontainers Postgres; Spotless + palantir; Surefire unit / Failsafe `*IT`); `mvnw` + `.mvn/wrapper`.
- Code: `LedgerApplication`; `application.yaml` (datasource from env, Flyway disabled, only the health endpoint exposed).
- Migration V1: schema (`currencies` seeded with EUR, accounts with currency, transactions, entries) with CHECKs (`amount > 0`, `type`), currency FKs to `currencies` on `accounts` and `transactions`, and UNIQUEs (`message_id`, `order_id`, `(name, currency)` on `accounts`).
- Local dev: root `compose.yaml` (`ledger-postgres` postgres:18 pinned, `127.0.0.1:5433`, healthcheck; `ledger-migrate` Flyway CLI pinned); root `.env.example`. Until 2c there is a single DB user: no role split yet.
- Tests: the app boots against a migrated DB and `/actuator/health` is UP; ITs for the V1 constraints: amount ≤ 0 rejected, duplicate `message_id` / `order_id` rejected, unknown currency rejected.
- CI: `.github/workflows/ledger.yml` (changes job → `./mvnw -B verify`, setup-java Temurin 25 with Maven cache, actions SHA-pinned, `contents: read`).
- `CLAUDE.md`: Status + commands (`./mvnw test`, `./mvnw verify` needs Docker/prompt, `docker compose up ledger-postgres ledger-migrate`, `./mvnw spring-boot:run`). README "Running it" for the ledger.
- After merge: user marks `ledger` as a required check in the ruleset.

### 2b — balance triggers and seeded accounts

- **By hand (the author):** `domain` code (Money: long minor units + currency; EntryType; balanced-transaction builder rejecting unbalanced/empty/non-positive) and its unit tests.
- **By Claude:** migrations for the balance + currency-match deferred constraint triggers on `entries` and `transactions`, the `created_xact` column on `transactions` with its trigger and the `BEFORE INSERT` trigger on `entries` that checks it, an index on `entries.transaction_id` (Postgres doesn't index foreign keys, and the balance trigger sums entries per transaction on every commit), and the seeded EUR account pair; ArchUnit added to the pom (pinned) with a test that `domain` imports no Spring or adapters; ITs: unbalanced rejected at commit; empty transaction rejected; entry whose transaction was inserted by another DB transaction rejected at insert; balanced pair added to a committed txn rejected; currency mismatch rejected.

### 2c — roles, grants and append-only triggers

- `services/ledger/db/init-roles.sh`, so CI's ledger filter covers it (creates `ledger_owner` / `ledger_app` / `ledger_readonly` from env, sets `idle_in_transaction_session_timeout = 30s` for `ledger_app`, blocks temporary tables and large objects; reused by the ITs); `.env.example` gains their passwords; compose runs `ledger-migrate` as owner.
- Migrations: V4 append-only triggers (BEFORE UPDATE/DELETE/TRUNCATE on `currencies`, `transactions` and `entries`; DELETE/TRUNCATE/currency change on `accounts`); V5 grants, with the role names written directly.
- `application.yaml`: the app always connects as `ledger_app`; its password comes from `services/ledger/.env`.
- Tests (ITs as `ledger_app` unless noted): UPDATE/DELETE/TRUNCATE on all four ledger tables and INSERT on currencies and accounts denied (42501); exactly the grants in SPECS §5.3; neither superuser nor owner; owner UPDATE/DELETE/TRUNCATE on currencies, entries and transactions blocked by the append-only triggers; owner can't delete an account or change its currency; readonly can SELECT, can't INSERT; app boots as `ledger_app` and health is UP.
- `CLAUDE.md`: note which role each command uses.

### 2d — Semgrep and Dependabot for Maven

- `.github/workflows/semgrep.yml` (image pinned by digest, `--metrics=off`, p/java + p/secrets + p/github-actions). Any finding fails the check. A separate job uploads the SARIF report; only that job has `security-events: write`.
- `.github/dependabot.yml` adds maven for `/services/ledger` with a 7-day cooldown and a `build(deps)` prefix.
- `.github/workflows/pr-title.yml`: no length limit for Dependabot's titles, because Maven names alone can pass 72 characters.
- After merge: user marks `semgrep` as a required check in the ruleset.

## Verification

- `./mvnw test` passes sandboxed; `./mvnw verify` passes (Testcontainers, approved prompt); `./mvnw spotless:check` clean.
- `docker compose up -d ledger-postgres ledger-migrate` exits 0; `psql` as `ledger_app`: `UPDATE entries …` → permission denied; `INSERT` of an unbalanced pair → error at COMMIT.
- App runs against compose DB as `ledger_app`; `curl 127.0.0.1:8080/actuator/health` → UP.
- Before opening each PR: `reviewer` and `security-reviewer` agents on the diff; CI green (ledger, semgrep, gitleaks, pr-title).
