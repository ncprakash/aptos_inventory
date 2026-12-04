import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** The DoD checks that run after the load. All numbers come straight from the database. */
class Checks {

    /** Wait until PAYMENT_UNKNOWN and crashed checkouts are resolved, so replay sees a quiet system. */
    static void waitForSagas(String run) {
        System.out.println("\n[settle] waiting for unfinished checkouts to be resolved by the recovery worker");
        for (int i = 0; i < 36; i++) { // at most 3 minutes
            int open = Db.num("""
                    SELECT count(DISTINCT c.id) FROM checkouts c JOIN reservation_lines l USING (reservation_id)
                     WHERE l.sku_id LIKE '%s-%%' AND c.status IN ('PAYMENT_PENDING','PAYMENT_UNKNOWN','PAID')""".formatted(run));
            System.out.println("  unfinished checkouts: " + open);
            if (open == 0) return;
            Api.sleep(5000);
        }
    }

    /** DoD: "replaying 500 random idempotency keys returns identical responses and creates no new orders". */
    static void replay(String run, LoadTest.Result load) {
        List<LoadTest.Exchange> answered = new ArrayList<>(load.exchanges.stream()
                .filter(e -> !Api.shouldRetry(e.answer())).toList()); // only answers the app stored
        Collections.shuffle(answered, new Random(45));
        List<LoadTest.Exchange> picked = answered.subList(0, DodHarness.REPLAYS);
        String counts = """
                SELECT (SELECT count(*) FROM orders o JOIN checkouts c ON c.id = o.checkout_id
                         WHERE EXISTS (SELECT 1 FROM reservation_lines l WHERE l.reservation_id = c.reservation_id AND l.sku_id LIKE '%1$s-%%'))
                    || ' orders, ' ||
                       (SELECT count(DISTINCT reservation_id) FROM reservation_lines WHERE sku_id LIKE '%1$s-%%')
                    || ' reservations'""".formatted(run);
        String before = Db.sql(counts).get(0);

        AtomicInteger identical = new AtomicInteger();
        List<String> diffs = Collections.synchronizedList(new ArrayList<>());
        // 50 at a time: a replay that never reaches the app (Docker Desktop port forwarding drops
        // bursts on Windows) is retried with the same key; that is a lost request, not a new answer.
        try (ExecutorService pool = Executors.newFixedThreadPool(50)) {
            for (LoadTest.Exchange e : picked) {
                pool.submit(() -> {
                    Api.Resp again = Api.postWithRetry(e.path(), e.key(), e.body(), new int[1]);
                    if (again.equals(e.answer())) identical.incrementAndGet();
                    else diffs.add(e.key() + "\n    first:  " + e.answer() + "\n    replay: " + again);
                });
            }
        }
        diffs.stream().limit(3).forEach(d -> System.out.println("  differs: " + d));
        String after = Db.sql(counts).get(0);
        System.out.printf("%n[replay] %d random keys sent again at once: %d identical; before %s, after %s%n",
                picked.size(), identical.get(), before, after);
        DodHarness.check("Replay 500 random keys: identical, no new orders",
                identical.get() == DodHarness.REPLAYS && before.equals(after),
                "%d/%d identical; %s".formatted(identical.get(), picked.size(), after));
    }

    /** DoD: "after 6 minutes, reserved stock is 0" (counted from the kill, or the end of the load). */
    static void waitForReservedZero(String run, LoadTest.Result load) {
        long from = load.killedAt > 0 ? load.killedAt : load.endedAt;
        System.out.println("\n[drain] waiting for reserved stock to reach 0 (at most 6 minutes)");
        int reserved;
        while (true) {
            reserved = Db.num("SELECT coalesce(sum(reserved), 0) FROM inventory WHERE sku_id LIKE '%s-%%'".formatted(run));
            System.out.printf("  %3d s: reserved = %d%n", (System.currentTimeMillis() - from) / 1000, reserved);
            if (reserved == 0 || System.currentTimeMillis() - from > 6 * 60_000) break;
            Api.sleep(10_000);
        }
        DodHarness.check("Reserved stock = 0 within 6 minutes" + (load.killedAt > 0 ? " of the kill" : ""),
                reserved == 0, "after %d s".formatted((System.currentTimeMillis() - from) / 1000));
    }

    /** DoD: the stock invariant, safety stock, and no allocation to a node without stock. */
    static void invariants(String run, Map<String, int[]> initial) {
        System.out.println("\n[invariants] every SKU x node, from the database");
        // sold = units in shipments, counted independently of on_hand
        List<String> rows = Db.sql("""
                SELECT i.sku_id || '|' || i.node_id, i.on_hand, i.reserved, i.safety_stock,
                       coalesce((SELECT sum(sl.qty) FROM shipment_lines sl JOIN shipments sh ON sh.id = sl.shipment_id
                                  WHERE sl.sku_id = i.sku_id AND sh.node_id = i.node_id), 0)
                  FROM inventory i WHERE i.sku_id LIKE '%s-%%'""".formatted(run));
        int unbalanced = 0, belowSafety = 0, oversold = 0, sold = 0;
        for (String row : rows) {
            String[] f = row.split("\\|");
            int[] init = initial.get(f[0] + "|" + f[1]);
            int onHand = Integer.parseInt(f[2]), reserved = Integer.parseInt(f[3]), safety = Integer.parseInt(f[4]);
            int rowSold = Integer.parseInt(f[5]), available = onHand - reserved;
            sold += rowSold;
            if (rowSold + reserved + available != init[0]) unbalanced++;
            if (available < safety) belowSafety++;
            if (rowSold > init[0] - init[1]) oversold++; // sold more than it had to sell
        }
        int noStockRow = Db.num("""
                SELECT count(*) FROM shipment_lines sl JOIN shipments sh ON sh.id = sl.shipment_id
                  LEFT JOIN inventory i ON i.sku_id = sl.sku_id AND i.node_id = sh.node_id
                 WHERE sl.sku_id LIKE '%s-%%' AND i.sku_id IS NULL""".formatted(run));
        System.out.printf("  %d rows, %d units sold%n", rows.size(), sold);
        DodHarness.check("sold + reserved + available = initial, every SKU x node", unbalanced == 0,
                "%d rows, %d wrong".formatted(rows.size(), unbalanced));
        DodHarness.check("No node below safety stock", belowSafety == 0, belowSafety + " rows below");
        DodHarness.check("No order allocated to a node without stock", oversold == 0 && noStockRow == 0,
                "%d rows oversold, %d shipments from a node with no stock row".formatted(oversold, noStockRow));
    }
}
