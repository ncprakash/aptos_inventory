import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Level 3 benchmark: a flash sale on ONE hot SKU at ONE node.
 *
 *   java -cp harness/out HotSkuBench [--buyers 2000] [--units 500] [--skus 1] [--buckets 1] [--base http://localhost:8080]
 *
 * --skus 1 (default) puts all stock on ONE row: the hot case. --skus 500 spreads the same stock over
 * 500 rows: the control case with no lock contention. The difference is the cost of the hot row.
 * --buckets 8 splits the hot SKU's stock into 8 rows (Level 3) and shows how much of that cost it wins back.
 *
 * All buyers start at the same instant and each tries to reserve 1 unit. Every winner must lock the
 * SAME inventory row, so this measures the cost of that one hot row. It reports:
 *   - correctness: exactly `units` winners (no oversell, no undersell)
 *   - selling phase: how long until the last unit is sold, and the winners' wait (p50 / p95)
 *   - sold-out phase: the losers' wait (should be short: they are rejected from a lock-free read)
 */
class HotSkuBench {

    record Result(int status, long startMs, long endMs) {
        long waitMs() { return endMs - startMs; }
    }

    public static void main(String[] args) throws Exception {
        List<String> opts = List.of(args);
        int buyers = intOpt(opts, "--buyers", 2000), units = intOpt(opts, "--units", 500);
        int skus = intOpt(opts, "--skus", 1); // control run: spread the same load over many rows
        int buckets = intOpt(opts, "--buckets", 1); // Level 3: split each SKU's stock over N rows
        if (opts.contains("--base")) Api.base = opts.get(opts.indexOf("--base") + 1);

        String run = "HOT-" + System.currentTimeMillis();
        StringBuilder sql = new StringBuilder("BEGIN;");
        for (int k = 0; k < skus; k++) {
            sql.append(" INSERT INTO skus (id, name, price_cents) VALUES ('%s-%d', 'hot sku', 1000);".formatted(run, k));
            int perSku = units / skus;
            for (int b = 0; b < buckets; b++) { // bucket 0 takes the remainder
                int share = perSku / buckets + (b == 0 ? perSku % buckets : 0);
                sql.append(" INSERT INTO inventory (sku_id, node_id, bucket, on_hand, safety_stock) VALUES ('%s-%d', 'WH-BLR', %d, %d, 0);"
                        .formatted(run, k, b, share));
            }
        }
        Db.sql(sql.append(" COMMIT;").toString());
        System.out.printf("%s: %d units, %d SKU(s) x %d bucket(s) at WH-BLR, %d buyers at the same instant (via %s)%n",
                run, units, skus, buckets, buyers, Api.base);

        List<Result> results = Collections.synchronizedList(new ArrayList<>());
        int[] retries = {0};
        CountDownLatch go = new CountDownLatch(1);
        long t0;
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < buyers; i++) {
                String key = run + "-key-" + i;
                String cart = "{\"shipLat\":12.97,\"shipLon\":77.59,\"lines\":[{\"skuId\":\"%s-%d\",\"qty\":1}]}"
                        .formatted(run, i % skus);
                pool.submit(() -> {
                    go.await();
                    long start = System.currentTimeMillis();
                    Api.Resp r = Api.postWithRetry("/reservations", key, cart, retries);
                    results.add(new Result(r.status(), start, System.currentTimeMillis()));
                    return null;
                });
            }
            t0 = System.currentTimeMillis();
            go.countDown();
        }

        List<Result> won = results.stream().filter(r -> r.status() == 201).toList();
        List<Result> lost = results.stream().filter(r -> r.status() == 409).toList();
        long other = results.size() - won.size() - lost.size();
        long lastSale = won.stream().mapToLong(Result::endMs).max().orElse(t0) - t0;
        long allDone = results.stream().mapToLong(Result::endMs).max().orElse(t0) - t0;
        int reserved = Db.num("SELECT sum(reserved) FROM inventory WHERE sku_id LIKE '%s-%%'".formatted(run));

        System.out.printf("%nCorrectness: %d winners (expected %d), reserved in DB = %d, other answers = %d -> %s%n",
                won.size(), units, reserved, other,
                won.size() == units && reserved == units && other == 0 ? "PASS" : "FAIL");
        System.out.printf("Selling phase : last unit sold after %,d ms -> %.0f sales/s%n",
                lastSale, won.size() * 1000.0 / Math.max(1, lastSale));
        System.out.printf("  winners wait: p50 %,d ms, p95 %,d ms, max %,d ms%n",
                pct(won, 50), pct(won, 95), pct(won, 100));
        System.out.printf("Sold-out phase: losers wait p50 %,d ms, p95 %,d ms, max %,d ms%n",
                pct(lost, 50), pct(lost, 95), pct(lost, 100));
        System.out.printf("All %d answered after %,d ms; client retries: %d%n", results.size(), allDone, retries[0]);
    }

    private static long pct(List<Result> rs, int p) {
        if (rs.isEmpty()) return 0;
        List<Long> w = rs.stream().map(Result::waitMs).sorted().toList();
        return w.get(Math.min(w.size() - 1, (int) Math.ceil(p / 100.0 * w.size()) - 1));
    }

    private static int intOpt(List<String> opts, String name, int dflt) {
        return opts.contains(name) ? Integer.parseInt(opts.get(opts.indexOf(name) + 1)) : dflt;
    }
}
