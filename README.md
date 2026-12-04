# Omnichannel inventory: reservation & allocation (P1)

A stock reservation and checkout service for warehouses and stores. It holds stock with an expiry,
never oversells (even with two replicas), checks out with a saga that undoes itself on payment failure,
makes every write idempotent, ships from the fewest nodes, and recovers after a replica is killed.
Levels 1 and 2 are done. Level 3: hot-SKU buckets (with a measured gain) and the "why this node" API are done.

## How to run it

You need Docker Desktop and JDK 21+. Run everything from this folder.

**1. Start the stack** (Postgres, mock payment, two app replicas, nginx):
```
docker compose up -d --build
```
The API is at http://localhost:8080. If port 8080 is busy, use another one:
`$env:HTTP_PORT=8081; docker compose up -d` (PowerShell) and use 8081 below.

**2. Try it:** open `requests.http` in IntelliJ and click the requests, or:
```
curl -i http://localhost:8080/actuator/health
```
The `X-Replica` header shows which replica (app1 or app2) answered.

**3. Run the automated tests** (50 JUnit tests on a real Postgres, about 1 minute; only Docker needs to be running):
```
.\mvnw test
```

**4. Run the Definition of Done harness** against the running stack (about 3 minutes):
```
javac -d harness/out harness/*.java
java -cp harness/out DodHarness                # add --base http://localhost:8081 if you changed the port
java -cp harness/out DodHarness --kill         # also kills app1 in the middle of the load
```
It fires 5,000 concurrent checkouts and prints PASS/FAIL for each line: stock invariant,
safety stock, replay of 500 idempotency keys, reserved = 0 within 6 minutes, and split-shipment
rate below greedy (ours ~44% vs greedy ~81%).

**What is in `harness/`** (kept separate from the application code, as required):

| Path | Role |
|---|---|
| `harness/Catalog.java` | data generator: 50 SKUs, ~1,200 units across nodes |
| `harness/LoadTest.java`, `AllocationCheck.java` | load script: 5,000 concurrent shoppers; 1,000 carts vs greedy |
| `harness/Checks.java` | invariant checker: replay, reserved = 0, stock balance, safety stock |
| `harness/HotSkuBench.java` | Level 3 load script: flash sale on one hot SKU, 1 row vs buckets vs control |
| `harness/mock-payment/` | mock external service: the payment provider (declines, timeouts, lookup, refund, webhook) |
| `harness/kill9-check.sh` | quick chaos check: kill -9 a replica mid-checkout, then check the database |

**"Why this node" (Level 3):** `GET /reservations/{id}/explanation` returns the rule, the chosen plan
next to greedy's plan, and one reason per candidate node (chosen, short of stock, cannot ship the cart
alone, or farther). It is built from the same stock snapshot the allocator used and saved with the hold.

**5. Hot-SKU benchmark (Level 3)**, about 10 s per run:
```
java -cp harness/out HotSkuBench                 # 2,000 buyers, 500 units of ONE SKU on ONE row
java -cp harness/out HotSkuBench --buckets 8     # same stock split over 8 rows (buckets)
java -cp harness/out HotSkuBench --skus 500      # control: same stock over 500 different rows
```

| 2,000 buyers, 500 units (median of 3 runs, 4-CPU sandbox) | 1 row | 8 buckets | control (500 rows) |
|---|---|---|---|
| Correct: exactly 500 sold, DB reserved = 500 | yes | yes | yes |
| Sales per second | ~233 | **~394** | ~534 |
| Winners' wait p50 / p95 | 902 / 1,713 ms | **343 / 657 ms** | 248 / 327 ms |

A hot SKU's stock at a node can live in several rows (V7 `bucket` column; normal SKUs keep one row).
Reserve picks a random bucket with stock that nobody is locking (`FOR UPDATE SKIP LOCKED`), falls back
to waiting only when every bucket with stock is busy, and the hold remembers its bucket so release and
sale go back to the same row. Buckets cut the winners' wait about 2.6 times and raise sales per second
about 1.7 times. Runs are noisy (warm-up, a shared machine), so the table shows medians.

**Stop:** `docker compose down` (add `-v` to wipe the database).

## Known limits

- **Hot SKUs must be split by hand.** An operator (or the data generator) creates the bucket rows; nothing
  detects a hot SKU automatically. A cart line takes its whole quantity from ONE bucket, so near sell-out a
  qty-2 line can fail while two buckets each hold 1 unit.
- **"Why this node" lists only nodes with sellable stock for the cart**, and explains the decision as it was
  made (saved at reserve time), not against today's stock.
- **Slow under a burst.** With 5,000 requests at once, each customer waits a few seconds. Nothing is lost or oversold.
- **Stale plans give 409.** The allocator plans from a snapshot. If someone takes those units first,
  the reserve fails even if another node still has stock.
- **One Postgres.** No replica or failover, so it is a single point of failure.
- **The mock payment keeps state in memory.** If it restarts, it forgets past charges.
- **PAYMENT_UNKNOWN keeps the stock held** until the provider answers. The provider tells us by webhook
  (fast path); if that webhook is lost, the recovery worker asks it (safety net). The webhook uses a shared
  secret, not an HMAC signature like real providers. There is no alert if a payment stays unknown for long.
- **A replay returns the first answer.** A checkout first answered 202 stays 202 on replay;
  poll `GET /checkout/{id}` for the current state.
- **Idempotency keys are never deleted.**
- Distance is a straight line, not real shipping cost. No login, rate limits, tax or cancellation.

## What I would do next with another week

1. **Hot SKUs, automatically.** Detect hot SKUs from lock waits and split or merge buckets on the fly;
   let one cart line take from several buckets.
2. **Richer explanations.** Show the runner-up node sets the search rejected and by how much.
3. **Re-plan on conflict.** When a reserve hits a stale plan, plan again and retry once instead of returning 409.
4. **Operations.** A job that deletes old idempotency keys, an alert for long PAYMENT_UNKNOWN holds,
   and metrics (latency, 409 rate, recovery count).
5. **Make the payment side real.** Store mock payments in a database and use the provider's own
   idempotency key, so a restart can't lose a charge.
6. **Run the harness in CI** so every change is checked against the Definition of Done.
