# ReserveHub

Two Spring Boot replicas accept competing bookings for shared workspaces. Users can book a single room or hold one place in a group session. PostgreSQL decides who gets the last place. Redis serves repeat reads and can be disconnected during checkout.

```mermaid
flowchart LR
 Browser --> A[API on 18300]
 Browser --> B[API on 18301]
 A --> PostgreSQL[(Locked resource and slot)]
 B --> PostgreSQL
 A --> Cache[(Redis)]
 B --> Cache
 PostgreSQL --> History[Reservation history and audit]
```

## Engineering choices

Spring Security validates signed, expiring JWTs. Accounts use BCrypt and Spring Data JPA. The Java 17 service uses explicit JDBC inside Spring transactions for conditional capacity updates. A partial unique index protects capacity-one slots and a counter check protects larger slots. Idempotency keys belong to an authenticated account. Redis entries include a database revision so a late cache fill cannot restore an old value to the current key.

Under src/main/java/com/reservehub, Security.java handles authentication, Catalog.java manages sessions, Bookings.java handles reservation and expiry transactions, ReadCache.java implements post-commit invalidation, and RateLimit.java enforces request limits. Flyway owns the schema under src/main/resources/db/migration. The static dashboard ships with both replicas. See the [transaction, caching, rate limiting and deployment guide](docs/operations.md).

## Rate limiting

Requests to `/api/v1/auth/**` are limited per client IP (default 10 requests per 60 seconds). Authenticated requests to `/api/v1/reservations/**` and `/api/v1/resources/**` are limited per authenticated user ID from the validated JWT (default 120 requests per 60 seconds). An allowed request continues to booking code without changing reservation semantics. A limited request receives HTTP 429 with a JSON body and a `Retry-After` header in seconds. Allowed responses include `X-RateLimit-Limit` and `X-RateLimit-Remaining`.

Limits and windows are configurable with `RATE_LIMIT_AUTH_REQUESTS`, `RATE_LIMIT_AUTH_WINDOW_SECONDS`, `RATE_LIMIT_USER_REQUESTS`, `RATE_LIMIT_USER_WINDOW_SECONDS` and `RATE_LIMIT_ENABLED`. Counters are kept in Redis with an atomic Lua increment and expiry, so both replicas share one fixed window. If Redis fails, each replica falls back to a bounded local window (`RATE_LIMIT_LOCAL_MAX_KEYS`, default 10000). Expired entries are removed and the entry closest to expiry is evicted when the bound is reached. Limiter failures never block booking correctness; the database still owns capacity. Counters `reservation.rate_limit.requests`, `reservation.rate_limit.rejected` and `reservation.rate_limit.failures` are exposed through Actuator metrics with bounded scope tags.

`X-Forwarded-For` is ignored by default. Set `RATE_LIMIT_TRUSTED_PROXIES` to a comma-separated list of exact addresses or IPv4 CIDR ranges to trust that header only when the direct peer is in the list. The Compose benchmark sets high limits so the 100-client capacity tests are not limited; CI recreates the replicas with small limits and short windows to run the dedicated two-replica limiter check.

## Run the isolated demo

From the repository root with Python 3.10 and Docker Compose v2 installed, run the following in PowerShell or Bash. On Windows with the Python launcher substitute `py -3.10` for `python`. Start with a fresh project database. The setup script generates random local credentials once and refuses to replace an existing file.

```sh
python scripts/setup.py
docker compose up --build --wait
```

For the automated demonstration and benchmark use a disposable local stack. These scripts interrupt services and write synthetic records. On Linux with Chrome, from a fresh Python environment run

```sh
python -m pip install -r requirements.lock
python -m benchmarks.run
docker compose down
```

The shutdown command keeps the database volume. Never commit the generated environment or share its contents. The runner writes synthetic screenshots and JSON to ignored `evidence/`. See [operations and design](docs/operations.md), [measured results](benchmarks/results.json) and [verification](docs/verification.md).

## Book and inspect

1. Open [Swagger](http://127.0.0.1:18300/swagger-ui/index.html) and log in as admin with the password generated in .env. Authorize with the returned access token.
2. Create a resource and future UTC slot using the admin endpoints. Register a new user in the [dashboard](http://127.0.0.1:18300). Reserve, confirm a hold or cancel and inspect history.
3. Query [replica two](http://127.0.0.1:18301) with the same bearer token. Run `./mvnw clean spotless:check verify` or `mvnw.cmd clean spotless:check verify` with Docker for JUnit 5, Mockito and Testcontainers. Use `-Dtest=AccessTest` for unit-only checks.

![Booking view](docs/screenshots/booking.png)
![Cancellation history](docs/screenshots/history.png)
![Two-replica concurrency checks](docs/screenshots/concurrency.png)

## Deployment limits

This demo uses Spring Boot 4.1.4, PostgreSQL 17 and Redis 7.4. Rotating the signing key invalidates all access tokens. Keep the compose network private. Resource-level serialization simplifies capacity edits but can limit throughput across unrelated slots in the same room. Rate limiting uses Redis for shared windows and bounded per-replica fallback during outages. Future work includes per-slot policy versions and independently managed signing keys. Review the [security findings](docs/verification.md) before exposing any service.

## Measured results

The JUnit suite has nineteen tests (authorization, PostgreSQL capacity constraints, Redis cache behavior and request rate limiting) and one Compose acceptance suite, plus a two-replica rate-limit verification script. In 100 simultaneous requests, capacity one yielded one booking and 99 conflicts. Capacity ten yielded ten bookings and 90 conflicts. With Redis stopped the capacity-one result repeated. SQL found zero mismatches. At eight clients the two 36-request booking runs measured 205.57 and 220.37 operations/s. See the report for sample sizes and limitations.

## Corrective release

The coordinated Boot 4.1.4 migration uses Spring Framework 7.0.12, Jackson 3, explicit Flyway auto-configuration, springdoc 3.1.1 and Testcontainers 2. The [Spring XSLT advisory](https://spring.io/security/cve-2026-47884/) and [SSE fragment advisory](https://spring.io/security/cve-2026-47890/) cover 6.2.19 and 7.0.x through 7.0.8. Earlier dependency reports describe the previous build. Each Linux verification workflow deploys an ephemeral Compose environment, checks readiness, runs the Python acceptance workloads and tears it down. Download evidence for the current SBOM, dependency scan, application image scan and measurements. The checked-in benchmarks/results.json remains historical. Scans are informational. No external production deployment is performed.
