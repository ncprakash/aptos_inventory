import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/** DoD: "split-shipment rate below the printed greedy baseline (Level 2: strictly below)". */
class AllocationCheck {

    static void run(String run) {
        System.out.printf("%n[allocation] %d random carts of 2-4 SKUs: greedy vs ours (preview, nothing reserved)%n",
                DodHarness.CARTS);
        Random r = new Random(43);
        AtomicInteger carts = new AtomicInteger(), greedySplit = new AtomicInteger(), oursSplit = new AtomicInteger(),
                oursWorse = new AtomicInteger(), errors = new AtomicInteger();
        Semaphore limit = new Semaphore(32); // a measurement, not a load test
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < DodHarness.CARTS; i++) {
                String cart = Catalog.randomCart(r, run, 2 + r.nextInt(3), 1);
                pool.submit(() -> {
                    limit.acquireUninterruptibly();
                    Api.Resp p = Api.post("/allocations/preview", null, cart);
                    limit.release();
                    if (p.status() == 409) return;            // not enough stock for that cart: not in the set
                    if (p.status() != 200) { errors.incrementAndGet(); return; }
                    var shipments = Api.fields(p.body(), "shipments"); // [ours, greedy]
                    int ours = Integer.parseInt(shipments.get(0)), greedy = Integer.parseInt(shipments.get(1));
                    carts.incrementAndGet();
                    if (ours > 1) oursSplit.incrementAndGet();
                    if (greedy > 1) greedySplit.incrementAndGet();
                    if (ours > greedy) oursWorse.incrementAndGet();
                });
            }
        }
        double greedy = 100.0 * greedySplit.get() / carts.get(), ours = 100.0 * oursSplit.get() / carts.get();
        System.out.printf("  GREEDY BASELINE split-shipment rate: %.1f%%%n  OURS            split-shipment rate: %.1f%%%n",
                greedy, ours);
        DodHarness.check("Split-shipment rate strictly below greedy", ours < greedy && oursWorse.get() == 0 && errors.get() == 0,
                "%.1f%% vs %.1f%% on %d carts, worse on %d".formatted(ours, greedy, carts.get(), oursWorse.get()));
    }
}
