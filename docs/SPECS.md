Write it yourself. The June `SPECS.md` was my design, not yours, and writing the spec is exactly the system-design practice you need. Use my old version as something to argue with, not to copy.

**Don't spec the whole platform up front.** That's weeks of planning before any code, and it's the comfortable kind of work you tend to drift to. Write a short system section, then a full section **only for the ledger**. Spec each other service when you get to it.

**Skeleton:**

1. **Scope.** One paragraph on what's in and what's deliberately out, such as no real payments, no frontend, no multi-tenancy.
2. **Domain flow.** The numbered checkout → outbox → ledger → confirmed flow, including the failure path. If you can't write the failure path, you don't understand the design yet.
3. **Event contract.** The envelope fields and why each exists (`messageId`, `type`, `version`, `occurredAt`, payload). The rules: money as integer minor units plus currency, unknown fields tolerated, and a breaking change means a new version.
4. **Ledger service, in full:**
   - **Data model.** Tables, columns, types, constraints. Commit to actual columns; this is the part you dodged in the mock interview.
   - **Invariants**, and where each is enforced: in code, in the DB, or both.
   - **Idempotency.** What the dedup key is, where it's stored, and what happens on a duplicate.
   - **Failure handling.** Retry policy, when a message goes to the dead-letter queue, how replay works.
   - **API.** The read endpoints and who can call them.
   - **Tests.** What proves the invariants hold.
5. **Non-functional requirements.** Pick 2–3 you'll actually verify, not a wishlist.
6. **Open questions.** Everything you haven't decided yet, written down rather than silently skipped.

**When it's done:** for section 4, someone else could implement the ledger without asking you a question. When you've drafted it, paste it here and I'll review it like a skeptical senior engineer would.
