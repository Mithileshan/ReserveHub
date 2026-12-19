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

Under src/main/java/com/reservehub, Security.java handles authentication, Catalog.java manages sessions, Bookings.java handles reservation and expiry transactions, and ReadCache.java implements post-commit invalidation. Flyway owns the schema under src/main/resources/db/migration. The static dashboard ships with both replicas. See the [transaction, caching and deployment guide](docs/operations.md).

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

This demo uses Spring Boot 3.5.16, PostgreSQL 17 and Redis 7.4. Rotating the signing key invalidates all access tokens. Keep the compose network private. Resource-level serialization simplifies capacity edits but can limit throughput across unrelated slots in the same room. Future work includes rate limiting, per-slot policy versions and independently managed signing keys. Review the [security findings](docs/verification.md) before exposing any service.

## Measured results

Five JUnit tests and one Compose acceptance suite passed. In 100 simultaneous requests, capacity one yielded one booking and 99 conflicts. Capacity ten yielded ten bookings and 90 conflicts. With Redis stopped the capacity-one result repeated. SQL found zero mismatches. At eight clients the two 36-request booking runs measured 205.57 and 220.37 operations/s. See the report for sample sizes and limitations.
