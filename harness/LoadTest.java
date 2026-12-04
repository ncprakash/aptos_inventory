import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** DoD: "5,000 concurrent checkouts across 50 SKUs" (+ "the panel kills one replica mid-run"). */
class LoadTest {

    /** One request as the client finally saw it: kept so the replay check can send it again. */
    record Exchange(String path, String key, String body, Api.Resp answer) {}

    static class Result {
        final ConcurrentLinkedQueue<Exchange> exchanges = new ConcurrentLinkedQueue<>();
        final Map<String, Integer> outcomes = new ConcurrentHashMap<>();
        final int[] retries = {0};
        long endedAt, killedAt;
    }

    static Result run(String run, boolean kill) {
        System.out.printf("%n[load] %d customers start at the same instant: reserve, then checkout%n", DodHarness.CUSTOMERS);
        Result res = new Result();
        Random r = new Random(44);
        CountDownLatch go = new CountDownLatch(1);
        long start = System.currentTimeMillis();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < DodHarness.CUSTOMERS; i++) {
                // 75% buy one SKU, 25% two; 10% take 2 units of each
                String cart = Catalog.randomCart(r, run, r.nextDouble() < 0.75 ? 1 : 2, r.nextDouble() < 0.9 ? 1 : 2);
                String key = run + "-" + i;
                pool.submit(() -> {
                    go.await(); // everyone waits for the same starting gun
                    customer(key, cart, res);
                    return null;
                });
            }
            if (kill) {
                pool.submit(() -> {
                    Api.sleep(1500);
                    System.out.println("  >>> kill -9 app1 (1.5 s into the load)");
                    res.killedAt = System.currentTimeMillis();
                    Db.compose("kill", "-s", "SIGKILL", "app1");
                });
            }
            go.countDown();
        } // waits for every customer to finish
        res.endedAt = System.currentTimeMillis();
        System.out.printf("  finished in %.1f s, %d retries with the same key%n", (res.endedAt - start) / 1000.0, res.retries[0]);
        new TreeMap<>(res.outcomes).forEach((k, v) -> System.out.printf("  %5d x %s%n", v, k));
        return res;
    }

    private static void customer(String key, String cart, Result res) {
        Api.Resp reserve = call("/reservations", key + "-r", cart, res);
        if (reserve.status() != 201) return;
        call("/checkout", key + "-c", "{\"reservationId\":\"" + Api.field(reserve.body(), "reservationId") + "\"}", res);
    }

    private static Api.Resp call(String path, String key, String body, Result res) {
        Api.Resp a = Api.postWithRetry(path, key, body, res.retries);
        res.exchanges.add(new Exchange(path, key, body, a));
        String status = Api.field(a.body(), "status"); // checkout/reserve state, e.g. CONFIRMED
        String label = a.status() + " " + (status.isEmpty() ? Api.field(a.body(), "error") : status);
        res.outcomes.merge(path + " " + label, 1, Integer::sum);
        return a;
    }
}
