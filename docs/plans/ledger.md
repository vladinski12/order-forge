# Ledger plan

Build the ledger (the Java service that records the money for each order) in small pull requests (PRs). Every PR must pass CI, the automatic checks GitHub runs on each PR.

## Order of work

1. **Write the decisions below into `docs/SPECS.md`.** Docs only. Why: the code then follows one agreed spec, and fixing the message format lets other services start (#7).
2. **Skeleton**, split into four PRs. Why: each one is small enough to review on its own.
   - **2a:** `pom.xml` (Maven's project file: libraries and build steps); the app starts and answers a health check (a URL that reports "I'm up"); Postgres in `compose.yaml` (Docker Compose: one file that starts local containers); the first migration (a versioned SQL script) that creates the tables, with tests for its rules (amount above zero, no repeated message or order ID); the CI workflow that builds and tests every PR. **Written by hand by the author, not by Claude, workflow included.** Why: it's the smallest version that builds, runs and gets checked on every PR, and it unblocks #1.
   - **2b:** balance triggers (database rules that run automatically: debits equal credits, at least one entry, one currency, no entries added to an already saved transaction), the seeded EUR accounts, and tests; the same balance rule in Java (`Money` plus the check), and ArchUnit (a test that keeps the money code apart from database code). **`Money`, the Java balance rule and their unit tests are written by hand by the author; Claude writes the triggers, their tests and ArchUnit.** Why: the core money rule gets its own PR and its own proof.
   - **2c:** roles and grants (the three database users and what each may do), the rules that block changes and deletes, and tests. Why: permissions are a security change, easier to review alone; this unblocks #2.
   - **2d:** Semgrep (a scanner for risky code patterns) on every PR, and Dependabot (a GitHub bot that opens PRs to update libraries) for the ledger's Maven libraries. Why: security problems in our code and in the libraries we use both get caught automatically.
3. **Dependency-Check** in CI (flags libraries with known security holes). Why: together with Semgrep (2d) it unblocks #6. You need to add an `NVD_API_KEY` secret on GitHub first.
4. **#1** (Claude Code auto-formats and runs tests after edits) and **#2** (read-only database user). Why: every later PR gets both from the start.
5. **Record each order exactly once**, even when its message arrives twice.
6. **Receive `order.placed`** from RabbitMQ (the message broker that carries events between services).
7. **Send `ledger.recorded` through an outbox**: the outgoing message is saved to a table in the same database save as the ledger data, and a background job sends it afterwards. Why: a crash can't lose it.

Later: the admin endpoint `GET /ledger/entries` (a URL the service answers). Why: its login check depends on the gateway, which doesn't exist yet.

## Decisions

- **Duplicates:** the insert skips any order or message ID already stored (Postgres, our database: `ON CONFLICT DO NOTHING`). Why: the database alone guarantees one record per order, with no locks.
- **Same order, different amount:** the message goes to the dead-letter queue (DLQ: a queue that holds messages we gave up on, for a person to check). Why: it means a bug in the orders service, so it must not disappear silently.
- **Debits must equal credits:** the database checks this as each save completes, and the code checks it too. Why: the database is the last line of defence, and the code gives clearer errors.
- **Ledger rows can never be changed or deleted:** the app's database user has no permission to, and a database rule blocks even the owner. Why: financial history must stay intact, even against a careless change to the database structure.
- **Three database users:** owner (changes the structure), app (runs the service), read-only (debugging). Structure changes run as a separate step, never inside the app. Why: a hacked app still can't remove the safety rules.
- **Confirm a message only after it's saved.** RabbitMQ re-sends anything we haven't confirmed (acked). Why: a crash before the save means the message is retried, not lost.
- **Retries:** a temporary error is retried 5 times over about 15 seconds, then the message goes to the DLQ with the reason attached. A malformed message goes there straight away. Why: this rides out short outages, and the DLQ shows why each message landed there.
- **Accounts:** each order debits `payments-clearing` (money the payment provider owes us) and credits `sales-revenue`, with one pair per currency, EUR first. Why: an account's balance never mixes currencies.
- **Message routing:** the service that sends an event owns where it's published; the service that receives it owns its queues. Why: clear ownership, same as one database per service.
- **Tools:** Java 25, Spring Boot 4.2 (Java web framework), Maven (build tool), plain SQL. Why: they're already installed, and plain SQL keeps the database rules visible.
- **Code layout:** the money rules live in plain Java, apart from the database and messaging code, and an automated test (ArchUnit) enforces the split. Why: the core rules can be tested quickly without a database.
- **Tests that need Docker** ask for your approval on every run. Why: Docker access amounts to full control of the machine, so the Claude Code sandbox keeps it closed.

## First PR (docs only)

- `docs/SPECS.md`: add the decisions above and close both open questions in §8.
- `README.md`: "JPA" → "Spring JDBC" (plain SQL instead of a library that maps tables to Java objects).
- `CLAUDE.md`: update the notes on duplicates and structure changes.
