# Omnichannel inventory: reservation & allocation (P1)

A stock reservation and checkout service for an omnichannel retailer (warehouses + stores).
It holds stock with an expiry, never oversells (even with two replicas behind a load balancer),
checks out with a saga that undoes itself on payment failure, makes every write idempotent,
picks the ship-from nodes so an order needs the fewest shipments, and recovers on its own
after a replica is killed with `kill -9`.

**Status:** Level 1 and Level 2 are done and tested. The Definition-of-Done harness passes every line,
including the replica kill (section 4). Level 3 is not done (see *Known limits*).

---

## 1. Run it

You need **Docker Desktop**. To run the tests you also need **JDK 21+**. The Maven wrapper is included.

```bash
docker compose up --build        # first build takes a few minutes (downloads Maven deps)
```

| Service    | What it is                                  | Reachable at              |
|------------|---------------------------------------------|---------------------------|
| `nginx`    | load balancer, round-robin over app1 + app2 | **http://localhost:8080** |
| `app1/app2`| two identical Spring Boot replicas          | only through nginx        |
| `postgres` | PostgreSQL 16, the single source of truth   | localhost:5432 (inventory/inventory) |
| `payment`  | mock card processor (separate app)          | internal only             |

Ready check: `curl http://localhost:8080/actuator/health` returns `{"status":"UP"}`.
Every response carries an `X-Replica: app1|app2` header, so you can see both replicas serving.

Reset to the seed data: `docker compose down -v && docker compose up --build`.

Ports 8080 and 5432 must be free. Stop any local Postgres, and the app if it is running from the IDE.

### Seed data (Flyway `V4__seed.sql`)
| SKU        | Stock (on_hand / safety stock)                  |
|------------|-------------------------------------------------|
| SKU-SHOE   | WH-BLR 100/0, ST-MUM 5/1                        |
| SKU-SOCK   | WH-DEL 200/0, ST-KOL 10/2                       |
| SKU-BOTTLE | ST-CHN 20/2, WH-BLR 50/0                        |
| SKU-HOT    | WH-BLR 10/0                                     |

Nodes: WH-BLR (Bengaluru), WH-DEL (Delhi), ST-MUM (Mumbai), ST-CHN (Chennai), ST-KOL (Kolkata).

---

## 2. Use it

`requests.http` has every call ready to click in IntelliJ. The same calls with curl:

```bash
# Reserve: hold 2 socks for 5 minutes. Idempotency-Key is required on every POST.
curl -i -X POST localhost:8080/reservations \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: demo-1' \
  -d '{"shipLat":28.6,"shipLon":77.2,"lines":[{"skuId":"SKU-SOCK","qty":2}]}'

# Checkout that reservation (charges the mock payment)
curl -i -X POST localhost:8080/checkout \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: demo-co-1' \
  -d '{"reservationId":"<id from above>"}'

curl localhost:8080/checkout/<checkoutId>        # current state of a checkout
curl 'localhost:8080/inventory?skuId=SKU-SOCK'   # on_hand / reserved / safety / available
```

### API
| Method & path              | Success                     | Errors |
|----------------------------|-----------------------------|--------|
| `POST /reservations`       | 201 `ACTIVE` + lines (sku, node, qty) + `expiresAt` | 409 `OUT_OF_STOCK`, 400 `VALIDATION_FAILED` / `MISSING_HEADER` |
| `POST /checkout`           | 201 `CONFIRMED` + orderId + shipments | 402 `PAYMENT_DECLINED`, 202 `PAYMENT_UNKNOWN`, 409 `RESERVATION_EXPIRED` / `RESERVATION_NOT_ACTIVE`, 404 `RESERVATION_NOT_FOUND` |
| `GET /checkout/{id}`       | 200 current state           | 404 |
| `GET /inventory[?skuId=]`  | 200 stock rows              | |
| `POST /allocations/preview`| 200 our plan + greedy's plan for the same cart (shipments, km, lines); reserves nothing | 409 `OUT_OF_STOCK` |
| Any POST, reused key       | original response replayed  | 422 `IDEMPOTENCY_KEY_REUSED` (same key, different body), 409 `REQUEST_IN_PROGRESS` (first call still running after 10s) |

Checkout states: `PAYMENT_PENDING → PAID → CONFIRMED`; `PAYMENT_DECLINED` (stock released);
`PAYMENT_UNKNOWN` (stock kept until reconciled); `FAILED` (never charged or refunded, stock released).

---

## 3. Tests

```bash
./mvnw test          # Windows: .\mvnw test     (Docker must be running: Testcontainers)
```
40 tests, about 1 minute. They run against a **real PostgreSQL** in a container, not mocks.

| Test class | What it proves |
|---|---|
| `ReservationIntegrationTest` | hold reduces available and **expires with no API call**; **last-unit race: exactly one 201**; 50 buyers vs 10 units: exactly 10 win; split orders are all-or-nothing; safety stock is never sold |
| `IdempotencyIntegrationTest` | replay returns the identical response; **20 parallel retries of one key create one reservation**; errors are replayed too; same key + different body gives 422; missing key gives 400 |
| `CheckoutIntegrationTest` | success sells stock and creates an order + shipments per node; **decline releases the hold, no order**; unknown keeps the hold past its expiry; **10 parallel retries of one checkout key give one charge, one order** |
| `RecoveryIntegrationTest` | unknown payment then charged becomes CONFIRMED; unknown then not charged releases the stock; provider down: hold kept, no guessing, then resolves; **crash at each saga step recovers with no leaked hold**; 4 workers racing finish each checkout exactly once |
| `AllocatorTest` | worked examples (W2 beats W1+S7); **1,000 random orders: never worse than greedy, always equal to a brute-force optimum, strictly better on 413**; a 200-node order stays under 500 ms |
| `GreedyAllocatorTest` | the Level-1 baseline allocator |
| `AllocationPreviewIntegrationTest` | the preview API returns both plans (2 shipments vs 1) and reserves nothing |

### kill -9 check on the real stack
```bash
docker compose up -d --build
bash scripts/kill9-check.sh      # Windows: run in Git Bash
```
The script runs 20 checkouts and `kill -9`s app1 while payments are in flight. app2 then recovers
what app1 left behind (about 35 s), and the script checks the database invariants: no unfinished
checkouts, no stuck holds, `reserved` equals the sum of live holds on every row, units sold equals
units shipped. It ends with `ALL CHECKS PASSED`.

---

## 4. Definition of Done harness

`harness/` replays the panel's Definition of Done against the **running** stack and prints PASS/FAIL
per line. It is plain Java with no dependencies (JDK 22+ runs it straight from source):

```bash
docker compose up -d --build          # wait until both app1 and app2 log "Started InventoryApplication"
java harness/DodHarness.java          # normal run, about 3 minutes
java harness/DodHarness.java --kill   # same, plus kill -9 of app1 1.5 s into the load
```
On JDK 21: `javac -d harness/out harness/*.java` then `java -cp harness/out DodHarness [--kill]`.

| File | Job |
|---|---|
| `DodHarness.java` | runs the phases in order, prints the PASS/FAIL summary |
| `Catalog.java` | creates the run's 50 SKUs / ~1,200 units, builds random carts |
| `AllocationCheck.java` | greedy baseline vs our split-shipment rate |
| `LoadTest.java` | 5,000 customers at once (+ the kill) |
| `Checks.java` | settle, replay 500 keys, reserved → 0, stock invariants |
| `Api.java` / `Db.java` | HTTP calls with same-key retries / SQL through `docker compose exec postgres psql` |
Run it from the project folder: it uses `docker compose exec postgres psql` to create its data and to
check the database. Each run makes its own 50 SKUs (ids `H<timestamp>-S01..S50`), so runs never
interfere with each other or with the seed data. With `--kill` it restarts app1 at the end.

What it does, in order:

| Phase | What happens | DoD line it checks |
|---|---|---|
| setup | 50 SKUs, 125 stock rows (2–3 nodes each, safety stock at stores), ~1,200 sellable units | |
| allocation | 1,000 random carts of 2–4 SKUs through `POST /allocations/preview`; prints the **greedy baseline** split-shipment rate and ours | split-shipment rate strictly below greedy |
| load | **5,000 customers start at the same instant** through Nginx: reserve (1–2 SKUs), then checkout. Clients retry network errors / 502 / `REQUEST_IN_PROGRESS` with the **same** Idempotency-Key | 5,000 concurrent checkouts |
| kill (`--kill`) | `docker compose kill -s SIGKILL app1` while the load runs | panel kills a replica mid-run |
| settle | waits for PAYMENT_UNKNOWN and crashed sagas to be resolved by the recovery worker | |
| replay | 500 random keys (reserve + checkout) sent again at once; responses must be byte-identical; orders, reservations and checkouts must not change | replay 500 keys |
| drain | waits until reserved = 0, at most 6 minutes after the kill (or the load) | reserved 0 within 6 min |
| invariants | per SKU × node from the DB: sold (counted from shipments) + reserved + available = initial; on_hand − reserved ≥ safety stock; no shipment from a node without a stock row or beyond its sellable stock | invariant, safety stock, no allocation without stock |

Option `--base http://host:port` points it elsewhere (default `http://localhost:8080`). The exit code is 0 only if every check passes.

### Results (4-CPU machine, both runs: ALL CHECKS PASSED)

| | normal run | `--kill` run |
|---|---|---|
| split-shipment rate, greedy baseline → ours | 81.2% → **43.8%** (never worse on any cart) | same |
| load: 5,000 customers | 18 s; 1,028 holds | 35 s; kill at 1.5 s; 2,635 client retries with the same key |
| replay of 500 keys | 500/500 identical, orders 863 → 863 | 500/500 identical, orders 930 → 930 |
| reserved back to 0 | 32 s after the load | **73 s after the kill** (limit 6 min) |
| sold + reserved + available = initial | 129/129 rows | 129/129 rows |
| below safety stock / shipped without stock | 0 / 0 | 0 / 0 |

### How each line is guaranteed

| Requirement | How |
|---|---|
| sold + reserved + available = initial | Every stock change is one SQL `UPDATE` that moves `on_hand` and `reserved` together: reserve (`reserved += q`), release (`reserved -= q`), sell (`on_hand -= q, reserved -= q`). |
| No node below safety stock / no allocation without stock | Reserve is a conditional `UPDATE … WHERE on_hand - reserved - safety_stock >= q`, plus a DB `CHECK (reserved <= on_hand - safety_stock)`. |
| Zero oversell with two replicas | Correctness lives in PostgreSQL, not JVM memory. Rows are locked in (sku, node) order (no deadlocks), all-or-nothing per reservation. |
| Replay of idempotency keys | `idempotency_keys` stores status + body; a replay returns it byte-for-byte; concurrent retries wait for the first. |
| Kill a replica: reserved back to 0 | `SagaRecoveryWorker` on the survivor finishes or undoes stuck checkouts (30 s grace); `ExpiryWorker` releases holds after 5 min. Both use `FOR UPDATE SKIP LOCKED`. |
| Split-shipment rate below greedy | `Allocator` searches for the fewest nodes that can ship the whole order, then the shortest distance; greedy is its ceiling. |

### Tuning for a 5,000-request burst
The first harness runs failed on plumbing, not on business logic, so these settings matter:
- **Nginx:** `worker_connections 10240` (the default 512 rejects a burst), `listen 80 backlog=8192` plus
  `net.core.somaxconn` in compose, `max_fails=3 fail_timeout=5s` (one slow connect no longer takes a
  healthy replica out of rotation), `proxy_connect_timeout 5s`, upstream keep-alive of 30 s.
- **Tomcat:** `accept-count=2000` (default 100), keep-alive 75 s and unlimited requests per connection
  (longer than Nginx's 30 s, so the app never closes a connection Nginx is about to reuse).
- **Hikari:** 20 DB connections per replica. **Mock payment:** virtual threads, so slow charges never run out of threads.

## 5. Configuration (`application.properties`, override with env vars)

| Property | Default | Meaning |
|---|---|---|
| `app.reservation.hold-seconds` | 300 | how long a hold lives |
| `app.expiry.poll-ms` | 2000 | expiry worker interval |
| `app.payment.base-url` / `timeout-ms` | localhost:8090 / 3000 | payment provider; after the timeout the result is UNKNOWN |
| `app.recovery.poll-ms` | 2000 | recovery worker interval |
| `app.recovery.grace-seconds` | 30 | a live request owns its checkout this long (must be > payment timeout) |
| `app.recovery.backoff-seconds` | 5 | retry delay when the provider can't answer (doubles, max 5 min) |
| `spring.datasource.hikari.maximum-pool-size` | 20 | DB connections per replica |
| `server.tomcat.accept-count` / `keep-alive-timeout` | 2000 / 75s | burst handling behind Nginx |
| mock `mock.decline-rate` / `timeout-rate` / `delay-ms` | 0.15 / 0.05 / 0 (500 in compose) | mock payment behaviour |

---

## 6. Project layout
```
src/main/java/com/prakash/inventory/
  api/          REST controllers + request/response records
  reservation/  reserve: ReservationService, InventoryRepository (the conditional UPDATEs)
  allocation/   Allocator (fewest shipments), GreedyAllocator (baseline), Geo (haversine)
  checkout/     CheckoutService (saga), SagaRecoveryService, Order/Checkout repositories
  idempotency/  IdempotencyService + repository
  payment/      PaymentClient (charge, lookup, refund)
  workers/      ExpiryWorker, SagaRecoveryWorker (@Scheduled, run on every replica)
  common/       errors, X-Replica header
src/main/resources/db/migration/   Flyway V1..V6 (schema + seed)
mock-payment/   separate Spring Boot app: the fake card processor
nginx/          load balancer config
scripts/        kill9-check.sh (20 checkouts + kill -9, quick)
harness/        Definition-of-Done harness (DodHarness.java + 6 small helpers)
```

---

## 7. Known limits

- **Level 3 not done.** There is no hot-SKU handling: every buyer of one SKU at one node queues
  on the same row lock, which caps throughput for a flash-sale SKU. There is no "why this node"
  explanation API.
- **Latency under the 5,000 burst is seconds, not milliseconds** (p50 ~8 s, p95 ~14 s per customer
  for reserve + checkout on a 4-CPU machine): requests queue for 200 Tomcat threads and 20 DB
  connections per replica. Nothing is lost or oversold; it is just slow.
- **Stale-plan 409s:** the allocator plans from a snapshot. If another buyer takes those units first,
  the reserve answers 409 even if another node still has stock. That is never an oversell, but it can
  leave a little stock unsold under contention (both harness runs sold about 1,100 of 1,212 units). A
  re-plan-and-retry inside the reserve would fix it.
- **Docker port forwarding can be the bottleneck.** 5,000 connections pass through Docker's
  port forwarder to `localhost:8080`. If it drops connections on your machine, point the harness
  straight at Nginx's container IP: `--base http://<ip>`, where `<ip>` comes from
  `docker inspect -f "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}" <nginx container>`
  (Linux only; on Docker Desktop keep `localhost`).
- **One PostgreSQL, no replica or failover.** It is a single point of failure.
- **Mock payment keeps state in memory.** If the mock restarts, the reconciler sees "never charged"
  and releases the stock. A real provider persists payments.
- **PAYMENT_UNKNOWN holds stock until the provider answers.** If the provider is down for a long
  time, that stock stays held (on purpose: we never guess). It should raise an alert. That is not built.
- **A replay returns the original response.** A checkout first answered `202 PAYMENT_UNKNOWN`
  replays as 202 even after it is reconciled. Clients should poll `GET /checkout/{id}`.
- **Idempotency keys are never deleted.** A TTL cleanup job is not built.
- **Allocation happens at reserve time.** Checkout does not re-optimise. Distance is straight-line
  (haversine), not real shipping cost. The search is exact up to 50,000 steps per order, then falls
  back to the best found or greedy. Carts with more than 63 distinct SKUs use greedy.
- **Expiry is up to ~2 s late** (worker interval). Recovery after a crash takes ~30 s (grace period).
- No authentication, rate limiting, prices with tax or currency, or order cancellation.
