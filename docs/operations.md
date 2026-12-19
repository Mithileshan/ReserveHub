# Operating ReserveHub

## Bring up two instances

Use the README startup commands. Both applications share the same PostgreSQL 17 and Redis 7.4 services on a private Compose network. Only ports 18300 and 18301 are published, on loopback. The first startup inserts the admin account with a BCrypt hash of ADMIN_PASSWORD. Changing the environment afterwards does not rotate an existing password. Preserve the volume and environment together. Flyway applies db/migration through a shared schema history table at startup.

The API accepts JSON. Open /swagger-ui/index.html on either port and POST /api/v1/auth/login with name admin and the locally generated password. Authorize with the returned bearer token. Sign-in state on the dashboard is kept in memory. Sign out by reloading. Tokens expire after TOKEN_SECONDS (1800 by default). Only the server assigns roles. Public registration accepts a username of 3–64 ASCII letters, digits, periods, underscores or hyphens and a password of at least 12 characters and at most 72 UTF-8 bytes. Keep the signing secret outside version control. Rotation must be coordinated across replicas and invalidates existing tokens.

## API walkthrough

All paths below are under /api/v1. Send the Authorization header on protected operations.

| Method and path | Action |
|---|---|
| POST /auth/register and /auth/login | Send name and password. Registration always creates a user. |
| POST /admin/resources | Send {"name":"Studio","capacity":10}. Keep the returned resource ID. |
| PATCH /admin/resources/{id} | Change name, active or capacity. Disable only when there are no active future bookings. |
| POST /admin/resources/{id}/slots | Send starts and ends as ISO 8601 UTC instants in the future. Overlapping intervals are rejected. Adjacent slots are allowed. |
| GET /resources and /resources/{id} | Active catalog and metadata. |
| GET /resources/{id}/availability | Optional from and until filter start times. Use fresh=true to bypass Redis. |
| POST /reservations | Supply Idempotency-Key and {"slot":"slot UUID","hold":false}. A hold counts toward capacity immediately. |
| GET /reservations and /reservations/{id} | Current user's bookings and detail with history. |
| POST /reservations/{id}/confirm or /cancel | Confirm a live hold or cancel before the cutoff. Repeating the current state does not repeat a release. |
| GET /admin/statistics | Counts by state plus resources, slot counts and reserved units. |

Create a future slot in Swagger, register a user on the dashboard, select the resource, reserve or hold and inspect history after cancelling. For errors, 400 indicates invalid input, 401 requires a valid JWT, 403 indicates ownership or role failure, 404 indicates missing data and 409 indicates a conflict. Check X-Correlation-ID against structured logs. The client must reuse its original key after an ambiguous timeout.

## Transaction and storage

```mermaid
sequenceDiagram
 participant A as Replica A
 participant DB as PostgreSQL
 participant B as Replica B
 participant R as Redis
 A->>DB: Lock request key, resource and slot
 B->>DB: Wait for resource row
 A->>DB: Increment if below capacity and insert reservation
 A->>DB: Save key, history and revision then commit
 A->>R: Delete previous revision keys
 DB-->>B: Return current locked row
 B->>DB: Increment affects zero if full
 DB-->>B: Roll back and return conflict
```

Every writer locks the resource before the slot. Transitions then lock and re-read the reservation. A transaction-scoped advisory lock serializes retries for the same account and key. PostgreSQL uniqueness on request_keys provides a persistent second check. An insert failure rolls back the counter, audit and history together. SQL constraints bound reserved between zero and capacity. Composite foreign keys propagate the resource capacity to slots and reservations. A partial unique index limits an active capacity-one slot to one row, and another prevents a user from consuming two places in one slot. Direct SQL writers must follow the same transaction protocol. Use a restricted application role outside the demo.

```mermaid
stateDiagram-v2
 [*] --> HELD
 [*] --> CONFIRMED
 HELD --> CONFIRMED
 HELD --> EXPIRED
 HELD --> CANCELLED
 CONFIRMED --> CANCELLED
```

Confirmation retains the existing unit. Only cancellation and expiry decrement it. Both replicas can discover the same expired hold. The second sees the terminal state after locking and makes no changes. Expiry runs every second in batches of 100. Availability can temporarily understate free units during cleanup. HOLD_SECONDS defaults to 15 in Compose. LEAD_SECONDS is the cutoff before the slot for booking, confirmation and cancellation, default zero. Store timestamptz, send UTC and display UTC. A concurrency or constraint failure returns 409. A fresh retry should preserve the request key.

## Rate limiting

Requests to /api/v1/auth/** are limited per client IP; /api/v1/reservations/** and /api/v1/resources/** are limited per authenticated user subject. Defaults are 10 requests per 60 seconds for authentication and 120 requests per 60 seconds for user operations. Override them with RATE_LIMIT_AUTH_REQUESTS, RATE_LIMIT_AUTH_WINDOW_SECONDS, RATE_LIMIT_USER_REQUESTS, RATE_LIMIT_USER_WINDOW_SECONDS and RATE_LIMIT_ENABLED. A rejected request returns HTTP 429 with Retry-After and {"error":"rate_limited","scope":...,"retryAfter":...}. Allowed requests carry X-RateLimit-Limit and X-RateLimit-Remaining.

Redis stores each fixed-window counter under reservehub:rate:{scope}:{identity}. An atomic Lua script increments the counter and sets expiry on the first request of a window, so two replicas enforce one shared limit. If Redis is unavailable, the replica increments a bounded in-process window (RATE_LIMIT_LOCAL_MAX_KEYS, default 10000; expired entries are removed and the entry closest to expiry is evicted at the bound) and counts reservation.rate_limit.failures. Auth identities use the direct peer address. X-Forwarded-For is ignored unless RATE_LIMIT_TRUSTED_PROXIES lists that peer as an exact address or IPv4 CIDR range; then the rightmost untrusted forwarded address is used. The limiter runs before controllers and never changes database locking or capacity checks. Admin and actuator paths are not limited. Compose uses high limits for the benchmark; the CI rate-limit check recreates both replicas with small limits and short windows.

## Caching and incident response

Redis stores JSON for metadata and availability, with a CACHE_SECONDS default of 30. Every read first checks the active flag and current revision in PostgreSQL. Each write increments that revision before commit. A post-commit callback deletes the old keys. A concurrent reader that repopulates an old revision writes an unreachable key, which expires. A read overlapping a commit may return its prior snapshot. A cached time-relative list may include a recently started slot until TTL expiry. The SQL booking check always revalidates time, capacity and status.

- Compare X-Cache values hit, miss, bypass and offline. Use GET /actuator/metrics/reservation.cache with an admin token. Cache misses fall back to PostgreSQL. On outage check docker compose ps and restart cache. Never infer booking authority from a Redis key.
- GET /actuator/health/readiness on both replicas. Redis is excluded from readiness because it is optional. A database outage blocks bookings. Restore PostgreSQL from a consistent backup before allowing traffic. Compare active rows with reserved counters using the reconciliation query in benchmarks/run.py. Preserve audit, history and request_keys during restore.
- A resource-wide lock serializes different slots in one room. Prefer investigating lock waits and long transactions before increasing the connection pool. Historical counts can conservatively block shrinking a resource. Use a new resource when capacity policy changes.
- Before external exposure add TLS, restricted DB credentials, tune rate limits for expected traffic, configure trusted proxies explicitly, rotate keys, protect documentation, review the dependency scan and implement retention for old records. No public load endpoint is installed. Use docker compose down for shutdown without removing data. Verify migration compatibility before an image rollback.
