# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Status

Ledger up to PR 2c: schema, balance rules, database roles; tested and scanned (Semgrep) in CI. No messaging or use case yet. Gateway and orders don't exist yet; add their commands here as each lands. Planned build order (README "Status"): ledger → gateway → orders → RabbitMQ DLX/replay → CI → kind → Terraform/LocalStack → supply-chain gates. Ledger PR plan: `docs/plans/ledger.md` (short) and `docs/plans/ledger-detail.md` (full scope).

Tracked follow-ups: Claude Code format/lint/test hooks (#1) and read-only ledger DB access (#2). Pick these up when the ledger has build/test tooling and a running Postgres.

## Commands

Ledger (run in `services/ledger`; the commands at the end run from the repo root):

```sh
./mvnw test                # unit tests only (config checks so far); no Docker
./mvnw verify              # unit + *IT tests (Testcontainers Postgres) + Spotless check
./mvnw spotless:apply      # format Java (palantir-java-format); `verify` fails on unformatted code
./mvnw verify -Dit.test=SchemaConstraintsIT   # one IT class

# Local database and app (repo root; needs .env and services/ledger/.env copied from their .env.example)
docker compose up -d ledger-postgres ledger-migrate   # Postgres 18 on 127.0.0.1:5433, then migrations as ledger_owner
(cd services/ledger && set -a && source .env && set +a && ./mvnw spring-boot:run)   # runs as ledger_app
curl 127.0.0.1:8080/actuator/health
```

Sandbox notes:
- Maven doesn't use the sandbox proxy: commands that download new artifacts (a new dependency or plugin) fail with "Temporary failure in name resolution". Run them unsandboxed once; after that, sandboxed runs use `~/.m2`.
- `./mvnw verify` and `docker compose` need the Docker socket, which the sandbox blocks: run them unsandboxed.
- The app never runs migrations (`spring.flyway.enabled=false`); tests enable Flyway for their throwaway database. Add a new migration as `services/ledger/src/main/resources/db/migration/V<n>__<name>.sql`; never edit an applied one.

## Source of truth

- `docs/SPECS.md` is the working spec and wins over the README where they disagree (e.g. SPECS uses `POST /orders` returning `202`; the README's request flow says `POST /checkout`). Implement against SPECS; if something isn't specified, check §8 ("Open questions" and "Decisions") before picking an answer, and record the decision in §8 "Decisions" with a one-line why.
- `README.md` describes the target design and technology rationale, not current state.

## Architecture (target)

Polyglot, event-driven order processing, one Postgres per service, no cross-service DB reads:

| Dir | Stack | Role |
| --- | --- | --- |
| `services/gateway` | Go | Stateless edge: JWT, rate limiting, request IDs, reverse proxy to orders |
| `services/orders` | NestJS/TS (hexagonal) | Owns order state; publishes `order.placed`, consumes `ledger.recorded` |
| `services/ledger` | Java/Spring Boot | Consumes `order.placed`, writes double-entry transaction, publishes `ledger.recorded` |

Planned elsewhere: `deploy/k8s` (kind), `deploy/terraform` (LocalStack; written for real AWS), `.github/workflows` (CI security gates), `docs/threat-model.md` (STRIDE).

Key patterns that span services (details in SPECS §3–5):

- **Transactional outbox on both sides.** Domain write + outbox row in one DB transaction; a separate relay publishes after commit. Never publish a domain event to RabbitMQ directly from request/consumer code. The one exception is the ledger consumer republishing a failed message to its DLQ, with the reason in headers; it acks the original only once the copy is confirmed and routed (SPECS §5.5).
- **Consumers ack only after DB commit.** Transient errors retry (up to 5) then DLQ; malformed messages go straight to DLQ.
- **Idempotency via DB constraints, not locks.** Ledger inserts with `ON CONFLICT DO NOTHING` against `UNIQUE(message_id)` and `UNIQUE(order_id)`; no row back → look up by either key and ack only if it's the same order, currency and amount; anything else → DLQ (SPECS §5.4). Consumer transactions run at `READ COMMITTED`.
- **Ledger invariants are enforced in the database:** balanced debits/credits via deferred constraint triggers on both `entries` and `transactions`; a committed transaction can't gain entries (`created_xact` and `created_at` check); `amount > 0`; currency on the transaction (not entries) and matching each entry's account; currency must exist in the `currencies` table (a foreign key, no format check); on the ledger tables (`currencies`, `accounts`, `transactions`, `entries`) no `UPDATE`/`DELETE`/`TRUNCATE` grants for `ledger_app` plus append-only triggers; no balance column. `outbox` is not a ledger table. Each invariant gets its own test (SPECS §5.7).
- **Ledger DB roles** (created by `services/ledger/db/init-roles.sh`, only on an empty data folder): `ledger_owner` runs migrations in a separate step (never at startup), `ledger_app` runs the service, `ledger_readonly` is for debugging (SPECS §5.3).
- **Event envelope:** `messageId`, `type`, `version`, `occurredAt`, `payload`. Money is integer minor units + `currency`, never floats. Consumers ignore unknown fields; new fields are optional; breaking changes bump `version`.

## Conventions

- **Commits:** Conventional Commits enforced by commitlint (`commitlint.config.mjs`). Types: `feat fix test refactor docs chore ci build perf`. Preferred scopes: `ledger gateway orders deploy ci docs deps`. Header ≤ 72 chars.
- **Hooks:** lefthook (`lefthook install` once per clone). Pre-commit runs gitleaks on staged changes; commit-msg runs commitlint via `npx` (no root `package.json`).
- **Semgrep:** any finding fails CI (`.github/workflows/semgrep.yml`). Fix it; if it's a false positive, add `nosemgrep: <rule-id>` with the reason in a comment. Only the folders in `.semgrepignore` (test code) are skipped. A PR can change that file, add `nosemgrep` or edit the workflow, so check for those before merging someone else's PR.
- **Dependency-Check:** a library with a known security hole of severity 7 or higher fails CI (`.github/workflows/dependency-check.yml`: nightly, and on PRs that change the ledger's libraries). Test libraries and Maven plugins aren't scanned. Update the library, or add an exception with a reason and an end date to `services/ledger/dependency-check-suppressions.xml`. Before merging someone else's PR, check its changes to `pom.xml`, `.mvn/` and that file: they can weaken the scan.
- **Formatting:** `.editorconfig`. 2-space default; tabs for Go; 4 spaces for Java/Kotlin/Gradle.
- **Secrets:** local dev uses git-ignored `.env` files (commit only `.env.example`); in-cluster secrets come from (Local)AWS Secrets Manager, never baked into images.
