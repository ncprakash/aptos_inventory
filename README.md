# Omnichannel inventory: reservation & allocation (P1)

A stock reservation and checkout service for warehouses and stores. It holds stock with an expiry,
never oversells (even with two replicas), checks out with a saga that undoes itself on payment failure,
makes every write idempotent, ships from the fewest nodes, and recovers after a replica is killed.
Levels 1 and 2 are done. Level 3 is not.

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

**3. Run the automated tests** (45 JUnit tests on a real Postgres, about 1 minute; only Docker needs to be running):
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

**Stop:** `docker compose down` (add `-v` to wipe the database).

## Known limits

- **Level 3 is not done.** No hot-SKU handling: all buyers of one SKU at one node wait on one row lock.
  No "why this node" API.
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

1. **Level 3: hot SKUs.** Split a hot SKU's stock into several buckets (rows) so buyers don't all
   wait on one lock, and measure the throughput gain with the harness.
2. **"Why this node" API.** Return the reason for each allocation: which nodes were considered,
   their distance and stock, and why the chosen set needs the fewest shipments.
3. **Re-plan on conflict.** When a reserve hits a stale plan, plan again and retry once instead of returning 409.
4. **Operations.** A job that deletes old idempotency keys, an alert for long PAYMENT_UNKNOWN holds,
   and metrics (latency, 409 rate, recovery count).
5. **Make the payment side real.** Store mock payments in a database and use the provider's own
   idempotency key, so a restart can't lose a charge.
6. **Run the harness in CI** so every change is checked against the Definition of Done.
