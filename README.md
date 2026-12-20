# OrderForge

A polyglot, event-driven order processing platform built to production standards, without the production bill. Three services in three languages, each chosen for what its problem actually needs, wired together with RabbitMQ, deployed on a local Kubernetes cluster, provisioned with Terraform, and shipped through a CI pipeline with real security gates.

> **Status: early, built in the open.** This README describes the target design. Nothing below claims to run until it's checked off in [Status](#status).

---

## Architecture

```mermaid
flowchart TB
    client([client])

    subgraph kind["kind (Kubernetes)"]
        gateway["gateway (Go)<br/>JWT · rate limiting"]
        orders["orders-service (NestJS/TS)"]
        ordersdb[("Postgres")]
        rabbit{{"RabbitMQ"}}
        ledger["ledger-service (Spring Boot)"]
        ledgerdb[("Postgres")]

        gateway -- REST --> orders
        orders --- ordersdb
        orders -- "outbox: order.* events" --> rabbit
        rabbit --> ledger
        ledger --- ledgerdb
    end

    client -- HTTPS --> gateway

    terraform["Terraform"] --> localstack["LocalStack<br/>S3: invoices · Secrets Manager: service creds"]
    gha["GitHub Actions"] --> gates["lint · test · secrets · SAST · SCA ·<br/>image scan · SBOM · sign · DAST"]
```

### Request flow

1. Client authenticates; the **gateway** validates the JWT and rate-limits per IP and per subject.
2. `POST /checkout` → **orders-service** prices the cart, persists the order as `PENDING`, and writes an `order.placed` event to a **transactional outbox** in the same DB transaction (no dual-write).
3. An outbox relay publishes the event to RabbitMQ (at-least-once).
4. **ledger-service** consumes it and writes a double-entry pair idempotently (deduplicated on `messageId`); debits = credits is enforced in code *and* by a DB constraint. It emits `ledger.recorded`.
5. orders-service marks the order `CONFIRMED` and stores a generated invoice in S3.
6. If the ledger fails: retries with backoff → dead-letter queue. The order stays `PENDING` and is surfaced by a reconciliation endpoint.

## Services

| Service | Stack | Responsibility | Storage |
| --- | --- | --- | --- |
| `gateway` | Go | Edge: JWT validation, rate limiting, request ID propagation, reverse proxy | stateless |
| `orders-service` | NestJS / TypeScript | Core domain: carts, checkout, order lifecycle; publishes events via outbox | PostgreSQL |
| `ledger-service` | Java / Spring Boot | Financial record: consumes order events, double-entry ledger, idempotent writes | PostgreSQL |

## Why these technologies

**Why three languages at all?** Real platforms are polyglot. The point is not "hello world in three syntaxes", it's that each service uses what its problem calls for, and the trade-offs are written down.

- **Go for the gateway.** Edge components want a small footprint, a single static binary, and first-class concurrency. It's also where the cloud-native ecosystem lives (Kubernetes, Terraform, Trivy). Goroutine-per-request forces real shared-state concurrency (token cache, rate-limit buckets) that Node's event loop never exposes.
- **NestJS/TypeScript for the core domain.** My strongest stack, so this is where the code should look senior: hexagonal structure, exhaustive typing, transactional outbox, a meaningful test pyramid. The business-critical service is the wrong place to learn a language.
- **Spring Boot for the ledger.** Financial record-keeping is the textbook Spring use case: mature transaction management and the JVM ecosystem that dominates banking. Scoped to exactly one bounded context on purpose: wide enough to be real (consumers, idempotency, Spring JDBC, migrations), narrow enough to stay honest about depth.
- **RabbitMQ over Kafka.** The pattern is event distribution with per-message acks and dead-lettering, not log replay or stream processing. RabbitMQ models that directly and runs light on a laptop cluster. Kafka would be resume-driven overkill at this scale.
- **PostgreSQL, one instance per service.** Database-per-service keeps ownership boundaries honest; both domains are relational and transactional.
- **kind over a cloud cluster.** A real multi-node cluster, reproducible by anyone with Docker, at zero cost. Manifests, NetworkPolicies, probes and limits are the same as on EKS; only the provider changes.
- **Terraform + LocalStack.** IaC against AWS APIs (S3, Secrets Manager) without an AWS bill. The `.tf` files are written for real AWS; LocalStack is just the endpoint. It emulates the APIs, not AWS's full behaviour (IAM enforcement in particular), so this demonstrates IaC, not production AWS operations.
- **GitHub Actions.** Free, native to where the code lives; the gates below are tool-agnostic and port to GitLab CI or Jenkins.

## Security pipeline

Target gate sequence; a failing gate blocks merge.

| Stage | Tool | What it catches |
| --- | --- | --- |
| Secrets scan | gitleaks | Credentials committed by accident |
| SAST | Semgrep (per-language rulesets, GitHub workflows) | Injection patterns, insecure crypto, authz mistakes in source |
| Dependency audit | npm audit / govulncheck / OWASP Dependency-Check | Known-vulnerable dependencies |
| Container scan | Trivy | CVEs in base images and OS packages; Dockerfile misconfigurations |
| SBOM | Syft | CycloneDX inventory of everything shipped, per image |
| Image signing | Cosign + Kyverno | Supply-chain integrity; the cluster admits signed images only |
| DAST | OWASP ZAP baseline | Passive runtime checks against the running stack: missing security headers, cookie flags, information leakage |
| K8s config audit | Kubescape | Privileged containers, missing limits, lax NetworkPolicies |

Runtime hardening: non-root distroless/alpine images, read-only root filesystems, default-deny NetworkPolicies between namespaces, and in-cluster secrets injected from (Local)AWS Secrets Manager rather than baked into images. Local development uses git-ignored `.env` files.

Threat model: a STRIDE pass in `docs/threat-model.md`, updated as the system grows, with each accepted risk and its rationale.

## Git hooks

Managed by [lefthook](https://lefthook.dev) (`lefthook.yml`):

- **pre-commit:** gitleaks scans staged changes; a detected secret blocks the commit.
- **commit-msg:** commitlint enforces [Conventional Commits](https://www.conventionalcommits.org) (`commitlint.config.mjs`), run via `npx` so no `package.json` is needed. Requires Node.

Install the tools once per machine:

```sh
# Fedora (neither is packaged in the Fedora repos)
go env -w GOBIN=$HOME/.local/bin   # already on PATH
go install github.com/zricethezav/gitleaks/v8@v8.30.1
GOTOOLCHAIN=go1.27.0 go install github.com/evilmartians/lefthook/v2@v2.2.1   # needs Go >= 1.27

# Windows
scoop install gitleaks lefthook
```

Then, once per clone:

```sh
lefthook install
```

## Running it

Only the ledger exists so far. It starts, connects to Postgres and reports its health; it doesn't process orders yet.

**Prerequisites:** Java 25 and Docker. Maven comes with the project (`./mvnw`).

**Run the tests** (they start their own throwaway Postgres in Docker):

```sh
cd services/ledger
./mvnw verify
```

**Run the ledger locally:**

```sh
cp .env.example .env                                  # then change the passwords
cp services/ledger/.env.example services/ledger/.env  # then set the same LEDGER_APP_PASSWORD
docker compose up -d ledger-postgres ledger-migrate   # start Postgres, create its users, apply migrations
(cd services/ledger && set -a && source .env && set +a && ./mvnw spring-boot:run)
curl 127.0.0.1:8080/actuator/health                   # {"status":"UP",...}
```

There are two files so the service never gets the password of the database owner. The database has three users: `ledger_owner` runs the migrations, `ledger_app` runs the service, and `ledger_readonly` is for debugging. They are created on the first start only. If you change a password in `.env` later, if the first start failed, or if your local database is older than these users, start over with an empty database (below).

Migrations run as their own step (`ledger-migrate`), never when the app starts. To start over with an empty database, run `docker compose down -v`; this deletes the local data.

## Repository layout

```text
services/
  gateway/          Go
  orders/           NestJS
  ledger/           Spring Boot
docs/
  SPECS.md          functional + technical specification
  threat-model.md   STRIDE pass
deploy/
  k8s/              manifests (kind)
  terraform/        LocalStack / AWS
.github/workflows/  CI pipeline
```

## Status

- [ ] Ledger: Spring Boot consumer, double-entry model, idempotency, integration tests
- [ ] Gateway: JWT validation, reverse proxy, rate limiting, request IDs
- [ ] Orders: domain, HTTP layer, transactional outbox + relay
- [ ] RabbitMQ integration with DLX and replay
- [ ] CI: lint, test, gitleaks, Semgrep, SCA, Trivy, SBOM
- [ ] kind deployment, NetworkPolicies, observability
- [ ] Terraform/LocalStack, invoices → S3
- [ ] Cosign + admission policy, ZAP, Kubescape, threat model

## What this project is not

Not a SaaS, not hosted, not feature-complete commerce. It is a demonstration of *how* production software gets built, secured and shipped: the launch machinery, with a small but real domain inside it.

---

**Author:** Vlad-Alexandru Pîrvan, backend engineer (Node/TypeScript) · MSc IT&C Security
