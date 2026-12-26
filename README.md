# finance-service

## 1. Purpose and responsibility

The **Finance** Product: know roughly where your money goes, without connecting a bank.

- Expenses in one line ("crackers 1.40", "ramen 400 JPY"), nine fixed categories guessed from the words and remembered per text, plus "Fixed costs" for recurring costs only.
- Any ECB currency: the original amount and the EUR amount at that day's rate are both kept.
- One monthly budget, the spending curve against it, totals by category.
- Optional: income (encrypted, visible only to its owner), recurring costs that ask "Paid?" on their day, and a rough "left per month" forecast.
- Ticked Shopping items arrive as one estimated expense per shopping trip; a receipt confirmed on the phone replaces them and tells Shopping the real prices.

## 2. Repository classification

**Service/API** (`REP-CLS-01`).

## 3. Technology/runtime prerequisites

Java 25, Spring Boot 4.2, Gradle (wrapper included), PostgreSQL 18+ (`uuidv7()`), RabbitMQ 4. Docker for tests (Testcontainers) and the image.

## 4. Local setup

```
./gradlew build
```

## 5. How to run the primary workload

```
SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/finance \
SPRING_DATASOURCE_USERNAME=finance SPRING_DATASOURCE_PASSWORD=... \
SPRING_RABBITMQ_HOST=localhost SPRING_RABBITMQ_USERNAME=finance SPRING_RABBITMQ_PASSWORD=... \
SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI=http://auth.localhost/application/o/platform-web/ \
SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_JWK_SET_URI=http://auth.localhost/application/o/platform-web/jwks/ \
SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_AUDIENCES=platform-web \
IDENTITY_SERVICE_URL=http://localhost:8081 FINANCE_INCOME_KEYS="k1:$(openssl rand -base64 32)" \
./gradlew bootRun   # http://localhost:8080
```

## 6. Canonical commands

| Command | Status |
|---|---|
| `setup` | `./gradlew build -x test` |
| `run` | `./gradlew bootRun` |
| `lint` | N/A — compiler warnings only until a linter is chosen |
| `test` | `./gradlew test` (needs Docker) |
| `build` | `./gradlew bootJar` |
| `package` | `docker build -t finance-service .` |
| `validate` | `./gradlew build` |

## 7. Configuration contract

Environment only: `SPRING_DATASOURCE_*`, `SPRING_RABBITMQ_*`, `SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI`, `..._JWK_SET_URI`, `..._AUDIENCES`; `IDENTITY_SERVICE_URL` (default `http://identity-service`); `FINANCE_INCOME_KEYS` (`id:base64-of-32-bytes,…`, the last one encrypts; without it income cannot be saved); `ECB_RATES_URL` (default: the ECB daily XML). Months and due days are in `Europe/Sofia` (`finance.zone`). No secrets in the repository or the image.

## 8. Main system boundaries and owned interfaces

Every call needs an Authentik access token (validated here too); the caller's `identityId` comes from identity-service `/me`, cached 60 s.

| Endpoint | Answer |
|---|---|
| `GET /expenses?month=YYYY-MM` | the month's expenses with lines and `missing` (unknown amounts); due recurring costs appear first |
| `POST /expenses` `{text}` or `{note, amount, currency, category, spentAt}` | one expense; a category given here is remembered for the same text |
| `PATCH /expenses/{id}` | note, amount, currency, category, date, or `lines: [{position, amount}]` |
| `POST /expenses/{id}/confirm` `{amount?}` | "Paid?" yes / estimate is right |
| `DELETE /expenses/{id}` | deleted; for a recurring cost = skipped this month |
| `GET /categories/guess?text=` | the category the app would pick |
| `GET /month?month=` | budget, spent, estimated, by category, curve, missing, "Paid?" prompts, forecast (current month) |
| `PUT /budget` `{monthlyEur}` | one monthly budget |
| `GET /rates` | currencies and today's ECB rates |
| `GET`/`PUT /income` `{month: base\|YYYY-MM, amount}` | the owner's income (encrypted at rest) |
| `GET`/`POST /recurring`, `PUT`/`DELETE /recurring/{id}`, `PUT /recurring/{id}/month` | recurring costs, one month different or skipped |
| `GET /available` | only `{leftPerMonth, rough}` — what Travel may know (ADR-010) |
| `GET /receipts/matches?at=` | ticked products around a receipt's time |
| `POST /receipts` `{receiptId, store, purchasedAt, lines, total?}` | the confirmed receipt; replaces estimated trips within ±1 h |
| `GET /actuator/health/{liveness,readiness}` | probes, no token |

Events (ADR-023): consumes `shopping.purchase.recorded.v1` (queue `finance.purchase-recorded`) and `identity.deleted.v1` (`finance.identity-deleted`); publishes `finance.receipt.confirmed.v1` and `finance.nudge.ready.v1` ("Is … paid?" on the due day at 09:00, Mondays "N expenses have no amount yet") on exchange `finance` through the outbox.

Reached through `api-gateway` (`/api/finance/**`). Owns the `finance` database, schema `finance` (Flyway).

## 9. Relevant architecture / ADR documentation

ADR-020 (PWA, ECB, on-device OCR), ADR-023 (event backbone), ADR-024 (income encryption); [ADR-005](https://github.com/Travel-Lifestyle-Platform/engineering-ecosystem/blob/main/docs/adr/ADR-005-messaging-baseline.md), [ADR-009](https://github.com/Travel-Lifestyle-Platform/engineering-ecosystem/blob/main/docs/adr/ADR-009-ai-estimate-confirm-pattern.md), [ADR-010](https://github.com/Travel-Lifestyle-Platform/engineering-ecosystem/blob/main/docs/adr/ADR-010-behaviour-training-data-boundary.md).

## 10. Deployment or publication entry point

CI ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)) tests, builds, scans (Trivy) and pushes `ghcr.io/travel-lifestyle-platform/finance-service:<sha>` on `main`. The image carries a JDK 25 AOT cache. Clusters pull it via `platform-infrastructure` overlays.

## 11. Operational/runbook entry point

`platform-infrastructure/docs/runbooks/`. Readiness: `GET /actuator/health/readiness`. A message in `finance.*.dlq` means an event failed 5 times: read it, fix, move it back.

## 12. Known repository-specific standards and deviations

None. Not yet: per-category budget limits.
