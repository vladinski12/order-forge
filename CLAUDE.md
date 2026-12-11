# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Status

Pre-code. No service exists yet (`services/` is empty), so there are no build, test or run commands. Add them here as each service lands. Planned build order (README "Status"): ledger → gateway → orders → RabbitMQ DLX/replay → CI → kind → Terraform/LocalStack → supply-chain gates.

Tracked follow-ups: Claude Code format/lint/test hooks (#1) and read-only ledger DB access (#2). Pick these up when the ledger has build/test tooling and a running Postgres.

## Source of truth

- `docs/SPECS.md` is the working spec and wins over the README where they disagree (e.g. SPECS uses `POST /orders` returning `202`; the README's request flow says `POST /checkout`). Implement against SPECS; if something isn't specified, check §8 "Open questions" before picking an answer, and record the decision in SPECS.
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

- **Transactional outbox on both sides.** Domain write + outbox row in one DB transaction; a separate relay publishes after commit. Never publish to RabbitMQ directly from request/consumer code.
- **Consumers ack only after DB commit.** Transient errors retry (up to 5) then DLQ; malformed messages go straight to DLQ.
- **Idempotency via DB constraints, not locks.** Ledger dedups on `UNIQUE(message_id)` and `UNIQUE(order_id)`; a unique violation means "already processed" → roll back and ack.
- **Ledger invariants are enforced in the database:** balanced debits/credits via a deferred constraint trigger, `amount > 0`, currency on the transaction (not entries), no `UPDATE`/`DELETE` grants for the service user, no balance column. Each invariant gets its own test (SPECS §5.7).
- **Event envelope:** `messageId`, `type`, `version`, `occurredAt`, `payload`. Money is integer minor units + `currency`, never floats. Consumers ignore unknown fields; new fields are optional; breaking changes bump `version`.

## Conventions

- **Commits:** Conventional Commits enforced by commitlint (`commitlint.config.mjs`). Types: `feat fix test refactor docs chore ci build perf`. Preferred scopes: `ledger gateway orders deploy ci docs deps`. Header ≤ 72 chars.
- **Hooks:** lefthook (`lefthook install` once per clone). Pre-commit runs gitleaks on staged changes; commit-msg runs commitlint via `npx` (no root `package.json`).
- **Formatting:** `.editorconfig`. 2-space default; tabs for Go; 4 spaces for Java/Kotlin/Gradle.
- **Secrets:** local dev uses git-ignored `.env` files (commit only `.env.example`); in-cluster secrets come from (Local)AWS Secrets Manager, never baked into images.
