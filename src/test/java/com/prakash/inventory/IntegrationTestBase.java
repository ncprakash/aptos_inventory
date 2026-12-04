package com.prakash.inventory;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;

/**
 * Shared setup for all integration tests:
 *  - the REAL app on a random port, talking to a REAL Postgres (Testcontainers)
 *  - a fake payment provider we control per test
 *  - helpers to create a fresh SKU per test, so tests never see each other's stock
 *
 * Every test class extends this with the same settings, so Spring starts the app ONCE and reuses it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.expiry.poll-ms=300",      // expiry worker runs often, so tests don't wait long
                "app.payment.timeout-ms=1000", // the HANG payment (3s) becomes UNKNOWN after 1s
                "app.recovery.poll-ms=300",    // recovery worker runs often
                "app.recovery.grace-seconds=2",// > payment timeout, so it never grabs a live checkout
                "app.recovery.backoff-seconds=1"
        })
@Import(TestcontainersConfiguration.class)
public abstract class IntegrationTestBase {

    protected static final FakePaymentServer PAYMENTS = FakePaymentServer.start();

    // Customer in Bengaluru (next to WH-BLR)
    protected static final double SHIP_LAT = 12.97, SHIP_LON = 77.59;

    @DynamicPropertySource
    static void paymentUrl(DynamicPropertyRegistry registry) {
        registry.add("app.payment.base-url", PAYMENTS::baseUrl);
    }

    @LocalServerPort
    int port;

    @Autowired
    protected JdbcTemplate jdbc;

    protected final ObjectMapper json = new ObjectMapper();
    protected RestClient http;

    public record Resp(int status, JsonNode body) {
        public String field(String name) {
            return body.path(name).asString();
        }
    }

    @BeforeEach
    void setUpClient() {
        http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (req, res) -> { }) // never throw on 4xx/5xx: we assert codes
                .build();
        PAYMENTS.reset();
    }

    // ------------------------------------------------------------ test data

    /** Creates a brand-new SKU with stock at one node; returns its id. */
    protected String newSku(String nodeId, int onHand, int safetyStock) {
        String sku = "T-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO skus (id, name, price_cents) VALUES (?, ?, 1000)", sku, "test " + sku);
        addStock(sku, nodeId, onHand, safetyStock);
        return sku;
    }

    protected void addStock(String sku, String nodeId, int onHand, int safetyStock) {
        jdbc.update("INSERT INTO inventory (sku_id, node_id, on_hand, safety_stock) VALUES (?, ?, ?, ?)",
                sku, nodeId, onHand, safetyStock);
    }

    protected int reserved(String sku, String node) {
        return jdbc.queryForObject("SELECT reserved FROM inventory WHERE sku_id = ? AND node_id = ?",
                Integer.class, sku, node);
    }

    protected int onHand(String sku, String node) {
        return jdbc.queryForObject("SELECT on_hand FROM inventory WHERE sku_id = ? AND node_id = ?",
                Integer.class, sku, node);
    }

    protected String reservationStatus(String reservationId) {
        return jdbc.queryForObject("SELECT status FROM reservations WHERE id = ?::uuid",
                String.class, reservationId);
    }

    /** "Fast-forward time" for one hold, instead of really waiting 5 minutes. */
    protected void makeHoldExpired(String reservationId) {
        jdbc.update("UPDATE reservations SET expires_at = now() - interval '1 second' WHERE id = ?::uuid",
                reservationId);
    }

    protected String checkoutStatus(String checkoutId) {
        return jdbc.queryForObject("SELECT status FROM checkouts WHERE id = ?::uuid", String.class, checkoutId);
    }

    protected int ordersFor(String checkoutId) {
        return jdbc.queryForObject("SELECT count(*) FROM orders WHERE checkout_id = ?::uuid",
                Integer.class, checkoutId);
    }

    // ------------------------------------------------------------ HTTP

    protected Resp post(String path, String idempotencyKey, Object body) {
        RestClient.RequestBodySpec req = http.post().uri(path).contentType(MediaType.APPLICATION_JSON);
        if (idempotencyKey != null) {
            req = req.header("Idempotency-Key", idempotencyKey);
        }
        return req.body(body).exchange((rq, rs) -> {
            String text = new String(rs.getBody().readAllBytes());
            return new Resp(rs.getStatusCode().value(), text.isBlank() ? json.nullNode() : json.readTree(text));
        });
    }

    protected Resp reserve(String key, String sku, int qty) {
        return post("/reservations", key, Map.of(
                "shipLat", SHIP_LAT, "shipLon", SHIP_LON,
                "lines", List.of(Map.of("skuId", sku, "qty", qty))));
    }

    protected Resp checkout(String key, String reservationId) {
        return post("/checkout", key, Map.of("reservationId", reservationId));
    }

    protected static String key() {
        return UUID.randomUUID().toString();
    }

    // ------------------------------------------------------------ concurrency + waiting

    /** Runs `threads` copies of `task` released at the SAME instant (a starting gun). */
    protected static <T> List<T> runConcurrently(int threads, Callable<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<T>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return task.call();
                }));
            }
            ready.await();
            go.countDown(); // fire!
            List<T> results = new java.util.ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    /** Polls until the condition is true or the timeout passes. */
    protected static void await(Duration timeout, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Condition not met within " + timeout);
    }
}
