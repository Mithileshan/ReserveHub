# Verification and benchmark report

[Hosted workflow](https://github.com/Mithileshan/ReserveHub/actions/runs/50443232780) on 2026-12-19T04:29:05.810254+00:00 at `4da6208babcf9ef529d00d8d2dccff6e956295f3`. Linux-7.0.0-1024-azure-x86_64-with-glibc2.43, AMD EPYC 9V74 80-Core Processor, 4 logical CPUs, MemTotal:       16366604 kB. Python driver 3.10.22.

Three unit tests (including signed token expiry) and two PostgreSQL Testcontainers tests passed. One end-to-end suite registered 100 synthetic users and alternated requests across two JVMs. It verified role and ownership rejection, retry keys, rollback after a conflicting insert, hold confirmation and expiry, cache hit and invalidation, Redis interruption and restoration, and persistence after restarting replica two. See [Swagger](screenshots/swagger.png) and [history](screenshots/history.png).

One synchronized 100-thread wave per contention scenario. The 32 cancellation calls all targeted one reservation. Only one cancellation history entry was added and capacity returned exactly once. SQL compared active rows with reserved counters after each wave and across all slots after the restart. There were zero violations. Latency for the synchronized waves includes barrier wait. The service configuration used 15-second holds, 30-second cache TTL and 16 database connections per replica.

After authentication and functional warmup, each booking series targeted 36 places with 36 accounts. Each read series warmed the endpoint once then made 60 requests. Two repetitions at each level. Fresh bypassed Redis and cached used the shared revision key. All 360 measured cached reads hit. The small one-slot result did not yield a consistent cache speedup.

| Scenario | Requests | Clients | Operations/s | p50 ms | p95 ms | OK | Rejected | Errors |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| cancel one booking | 32 | 32 | 141.6 | 128.51 | 164.45 | 32 | 0 | 0 |
| capacity 1 | 100 | 100 | 173.92 | 426.93 | 556.38 | 1 | 99 | 0 |
| capacity 10 | 100 | 100 | 208.17 | 323.31 | 457.92 | 10 | 90 | 0 |
| booking | 36 | 1 | 78.25 | 10.5 | 15.03 | 36 | 0 | 0 |
| fresh | 60 | 1 | 166.99 | 5.4 | 8.46 | 60 | 0 | 0 |
| cached | 60 | 1 | 197.38 | 4.92 | 6.41 | 60 | 0 | 0 |
| booking | 36 | 1 | 96.07 | 8.48 | 11.91 | 36 | 0 | 0 |
| fresh | 60 | 1 | 234.86 | 4.04 | 5.7 | 60 | 0 | 0 |
| cached | 60 | 1 | 220.6 | 4.1 | 6.68 | 60 | 0 | 0 |
| booking | 36 | 8 | 205.57 | 36.5 | 57.32 | 36 | 0 | 0 |
| fresh | 60 | 8 | 503.72 | 13.67 | 25.36 | 60 | 0 | 0 |
| cached | 60 | 8 | 461.81 | 14.66 | 24.42 | 60 | 0 | 0 |
| booking | 36 | 8 | 220.37 | 31.87 | 44.92 | 36 | 0 | 0 |
| fresh | 60 | 8 | 406.53 | 16.08 | 33.11 | 60 | 0 | 0 |
| cached | 60 | 8 | 403.53 | 17.02 | 26.58 | 60 | 0 | 0 |
| booking | 36 | 24 | 166.4 | 99.58 | 155.08 | 36 | 0 | 0 |
| fresh | 60 | 24 | 392.08 | 25.58 | 56.82 | 60 | 0 | 0 |
| cached | 60 | 24 | 369.76 | 31.21 | 52.05 | 60 | 0 | 0 |
| booking | 36 | 24 | 209.81 | 70.68 | 119.24 | 36 | 0 | 0 |
| fresh | 60 | 24 | 431.46 | 24.65 | 60.15 | 60 | 0 | 0 |
| cached | 60 | 24 | 525.3 | 22 | 42.23 | 60 | 0 | 0 |
| capacity 1 without Redis | 100 | 100 | 248.9 | 239.24 | 310.68 | 1 | 99 | 0 |

Each row is a separate closed-loop run on a shared CI machine. Latency includes the driver and loopback HTTP. These small samples cannot predict production traffic. See [machine-readable results](../benchmarks/results.json) and [reproduction instructions](../README.md#run-the-isolated-demo).

Runtime openjdk 17.0.21.1 2026-11-17
OpenJDK Runtime Environment Temurin-17.0.21.1+2 (build 17.0.21.1+2)
OpenJDK 64-Bit Server VM Temurin-17.0.21.1+2 (build 17.0.21.1+2, mixed mode, sharing)

## Dependency review

The first CycloneDX and Trivy scan listed two Netty findings and two Spring Web MVC findings. The subsequent build selects Netty 4.1.142.Final. Spring Web MVC 6.2.19 remains flagged for CVE-2026-47884 and CVE-2026-47890. Review the Trivy report in the workflow evidence before any external use. A coordinated major framework upgrade requires separate compatibility testing. CI reports findings without blocking the verification job. No exploitability assessment was performed.

Earlier Spring 6.2.19 observations are historical. Boot 4.1.4 moves MVC to 7.0.12. JUnit now races two independent PostgreSQL transactions at capacity one, and CacheTest verifies cache miss and hit, fresh bypass, post-commit invalidation of the old revision keys, no invalidation on rollback, Redis failure fallback and invalidation failure counting. Python exercises the API across both replicas including synchronized cancellation, cache loss and final SQL reconciliation. Compare fresh and cached timings per series without assuming a speedup.
