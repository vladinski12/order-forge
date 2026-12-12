# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Status

Pre-code. No service exists yet (`services/` is empty), so there are no build, test or run commands. Add them here as each service lands. Planned build order (README "Status"): ledger → gateway → orders → RabbitMQ DLX/replay → CI → kind → Terraform/LocalStack → supply-chain gates. Ledger PR plan: `docs/plans/ledger.md` (short) and `docs/plans/ledger-detail.md` (full scope).

Tracked follow-ups: Claude Code format/lint/test hooks (#1) and read-only ledger DB access (#2). Pick these up when the ledger has build/test tooling and a running Postgres.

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
- **Ledger invariants are enforced in the database:** balanced debits/credits via deferred constraint triggers on both `entries` and `transactions`; a committed transaction can't gain entries (`xmin` check); `amount > 0`; currency on the transaction (not entries) and matching each entry's account; on the ledger tables (`accounts`, `transactions`, `entries`) no `UPDATE`/`DELETE`/`TRUNCATE` grants for `ledger_app` plus append-only triggers; no balance column. `outbox` is not a ledger table. Each invariant gets its own test (SPECS §5.7).
- **Ledger DB roles:** `ledger_owner` runs migrations in a separate step (never at startup), `ledger_app` runs the service, `ledger_readonly` is for debugging (SPECS §5.3).
- **Event envelope:** `messageId`, `type`, `version`, `occurredAt`, `payload`. Money is integer minor units + `currency`, never floats. Consumers ignore unknown fields; new fields are optional; breaking changes bump `version`.

## Conventions

- **Commits:** Conventional Commits enforced by commitlint (`commitlint.config.mjs`). Types: `feat fix test refactor docs chore ci build perf`. Preferred scopes: `ledger gateway orders deploy ci docs deps`. Header ≤ 72 chars.
- **Hooks:** lefthook (`lefthook install` once per clone). Pre-commit runs gitleaks on staged changes; commit-msg runs commitlint via `npx` (no root `package.json`).
- **Formatting:** `.editorconfig`. 2-space default; tabs for Go; 4 spaces for Java/Kotlin/Gradle.
- **Secrets:** local dev uses git-ignored `.env` files (commit only `.env.example`); in-cluster secrets come from (Local)AWS Secrets Manager, never baked into images.
