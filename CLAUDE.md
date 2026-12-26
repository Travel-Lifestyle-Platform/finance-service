# CLAUDE.md

Purpose: the **Finance** Product — expenses (manual, from receipts, estimated from Shopping), fixed categories, ECB currency snapshot, budget and spending curve, optional encrypted income, recurring costs and a rough forecast.

Classification: Service/API (`REP-CLS-01`). Java 25 + Spring Boot (ADR-002).

Canonical commands: `./gradlew bootRun`, `./gradlew test`, `./gradlew build`; `docker build -t finance-service .`. Tests need Docker (Testcontainers: Postgres + RabbitMQ).

Governed by: `000_ENGINEERING_PLAYBOOK.md`, `020_REPOSITORY_STANDARD.md`; platform decisions in `engineering-ecosystem/docs/adr/` (ADR-005, ADR-009, ADR-010, ADR-012, ADR-013) and the project's ADR-020, ADR-023, ADR-024.

Constraints and hazards:

- Public repository — never commit secrets, internal hostnames, IPs or home-lab versions.
- Every query is scoped by `identity_id`, which comes only from identity-service `/me` (`People`), never from the request. A foreign id must look like a missing one (404).
- Income is AES-256-GCM ciphertext (`IncomeCipher`, ADR-024): never log it, never put it in an event or another person's answer; AAD = identity + field.
- Money is `numeric` / `BigDecimal`, never `double`. Expenses keep the original amount and currency plus the EUR amount and the rate of the day (snapshot, no rate history).
- Events (ADR-023): publish only through `Outbox` (same transaction as the change); consumers must stay idempotent (natural keys such as `purchase_id`, `source_ref`). Queues and DLQs are defined in platform-infrastructure, not here.
- The receipt photo never reaches this service (ADR-009, ADR-020): only confirmed lines.
- Rules (category keywords, parsing, curve, forecast) are pure and unit-tested; change thresholds only with the Human's approval (W-018).
