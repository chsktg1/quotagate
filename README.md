# QuotaGate

A single-node, in-memory **tenant quota / rate-limit service** in pure Java 21
(JDK only, no Maven, no external dependencies), modelled on the kind of
component that sits in a cloud control plane — for example an OCI control
plane — in front of resource provisioning APIs. Before a tenant can create a
VM, a GPU, a database, etc., the provisioning path asks QuotaGate: *does this
tenant have quota for this resource right now?* QuotaGate answers allow/deny,
tracks usage, and supports reserving quota ahead of time with leases.

Built for the Oracle Core Infrastructure Engineer 2 job description themes:
Java backend services, REST APIs, distributed-systems quota semantics, Linux,
and unit/integration testing.

## How control-plane quota works here

**Token bucket per (tenant, resource).** Each pair gets its own bucket,
configured per tenant with:

- `ratePerSecond` — the sustained refill rate (tokens per second)
- `burst` — the bucket capacity: how many units can be consumed in a spike

A bucket starts full. `check(tenant, resource, units)` refills the bucket from
elapsed wall-clock time, then allows the call only if the *whole* request fits
in the available balance — partial consumption never happens. Refill is capped
at `burst`, so idle tenants cannot stockpile unlimited credit.

**Quota leases.** Provisioning is not instantaneous, so a caller can reserve
quota before it commits: `createLease(tenant, resource, units, durationMs)`
holds `units` against the bucket without consuming tokens. While a lease is
active, those units are unavailable to `check()` and to other leases — this is
what stops two concurrent provisioning workflows from both passing a quota
check against the same headroom (the classic check-then-act race). A lease ends
in one of two ways:

- **Early release:** `DELETE /v1/leases/{id}`
- **Auto-expiry:** after its duration, enforced two ways — lazily on the next
  access to that bucket, and by a background sweeper thread that purges expired
  leases every 50 ms.

A lease larger than the currently available quota is rejected outright
(`409 insufficient_quota`), never partially granted.

**Thread safety.** Buckets and leases live in `ConcurrentHashMap`s, and every
mutation of a bucket (refill + lease accounting + consume) happens under that
bucket's own monitor. Concurrent calls for the same bucket are serialised, so
the limit cannot be oversubscribed; calls for different buckets proceed in
parallel. The concurrency test proves the exact bound: 50 simultaneous unit
checks against a bucket of 10 produce exactly 10 allowed and 40 denied.

**Tenancy.** Tenants must be registered before use (in code via
`registerTenant(...)`, or over HTTP via `POST /v1/tenants`). Checks and leases
for an unregistered tenant are rejected — `UnknownTenantException` in the
service API, HTTP 404 over REST. This mirrors a control plane refusing requests
for a tenancy it does not know.

## REST API

| Method | Path | Body / notes | Responses |
|---|---|---|---|
| `GET` | `/health` | — | `200 {"status":"UP"}` |
| `POST` | `/v1/tenants` | `{"tenantId","ratePerSecond","burst"}` — register/configure a tenant | `201`, `400` |
| `POST` | `/v1/check` | `{"tenantId","resource","units"}` (`units` defaults to 1) | `200` allowed with `remaining`, `429` denied, `404` unknown tenant |
| `POST` | `/v1/leases` | `{"tenantId","resource","units","durationMs"}` (or `ttlSeconds`) | `201` with `leaseId` + `expiresAtMillis`, `409` insufficient quota, `404` unknown tenant |
| `DELETE` | `/v1/leases/{id}` | release a lease early | `200 {"released":true}`, `404` no such lease |
| `GET` | `/v1/tenants/{id}/usage` | per-resource `available` / `leased` / `burst` | `200`, `404` unknown tenant |

The server starts with two demo tenants pre-registered: `acme`
(5 tokens/sec, burst 20) and `demo` (2 tokens/sec, burst 10).

## Run it

Requires Java 21. No build tool, no dependencies.

```bash
./build.sh        # compiles, runs the full test harness, then an HTTP smoke test
```

Or by hand:

```bash
javac -d out src/QuotaGate.java
javac -cp out -d out test/TestQuotaGate.java
java -cp out quotagate.TestQuotaGate     # test harness
java -cp out quotagate.QuotaGate 8080    # server on port 8080 (default 8080)
```

Try it:

```bash
curl http://127.0.0.1:8080/health
curl -X POST http://127.0.0.1:8080/v1/check -H 'Content-Type: application/json' \
  -d '{"tenantId":"acme","resource":"compute","units":1}'
curl -X POST http://127.0.0.1:8080/v1/leases -H 'Content-Type: application/json' \
  -d '{"tenantId":"acme","resource":"compute","units":5,"durationMs":60000}'
curl http://127.0.0.1:8080/v1/tenants/acme/usage
```

## Layout

- `src/QuotaGate.java` — everything: token bucket, `QuotaService` (the
  testable core), hand-rolled flat-JSON helpers, and the
  `com.sun.net.httpserver` HTTP layer as a thin shell over the service.
- `test/TestQuotaGate.java` — hand-rolled `main`-method harness (no JUnit):
  assert helpers, PASS/FAIL per case, non-zero exit on any failure.
- `build.sh` — compile + test + a curl-driven HTTP smoke test against the real
  server.

## Test results (real, from `./build.sh` on OpenJDK 21.0.13)

Service test harness: **27 passed, 0 failed** (run twice, same result),
covering:

- burst allowed then denied (5 allowed, 6th denied, remaining 0)
- refill over time (denied when empty, allowed after a 120 ms window at 50 tokens/sec)
- lease reserve blocks check (8/10 leased: check of 3 denied, check of 2 allowed)
- lease expiry frees quota (150 ms lease; denied while active, allowed after 300 ms)
- 50 concurrent check calls: exactly 10 allowed, exactly 40 denied
- unknown tenant rejected for both check and lease
- deleting a lease frees quota immediately; double-delete returns false
- oversized lease rejected with the bucket left untouched
- tenant isolation and resource isolation

HTTP smoke (real server, driven by curl): **9 passed, 0 failed** — health,
tenant registration, check with `remaining`, lease creation, lease-blocked
check returning 429, usage showing `leased:1`, lease delete, check allowed
again, unknown tenant returning 404.

One environment note: the HTTP layer is smoke-tested with curl instead of a
JVM HTTP client because this sandbox intercepts outbound TCP sockets opened by
the JVM itself ("Other TCP connections is turned off"), while curl is
permitted. The handlers are a thin layer over the same `QuotaService` the
harness tests directly, and the smoke test exercises the exact server binary.

## Honest limits

- **Single-node, in-memory only.** All state lives in `ConcurrentHashMap`s in
  one JVM. A restart loses every bucket balance and lease. A real control
  plane would replicate quota state or shard tenants across nodes with a
  consensus/coordination story; QuotaGate has none of that.
- **No persistence.** Nothing is written to disk or a database, ever.
- **No auth.** Any caller can register tenants, check quota, and delete other
  tenants' leases by id. There is no authentication, authorization, TLS, or
  audit logging.
- **Wall-clock token bucket.** Refill and lease expiry use
  `System.currentTimeMillis()` (wall time), so clock adjustments (NTP steps,
  manual changes) can grant or withhold tokens unexpectedly. A monotonic clock
  would be the safer choice in production.
- **Lease accounting is a scan.** Active leased units for a bucket are computed
  by scanning the lease map on each check, which is fine at this scale and
  would need an index (per-bucket lease sets / running counters) at real
  control-plane volumes.
- **Hand-rolled JSON.** Request parsing handles flat objects with string and
  number values only — enough for this API, not a general JSON parser.
- **No distributed rate limiting, no quota hierarchies** (no region/AD/compartment
  rollups like OCI), no metrics endpoint, no backpressure or load shedding on
  the HTTP server beyond a fixed 16-thread pool.
