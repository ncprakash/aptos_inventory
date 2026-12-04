package com.prakash.inventory;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A tiny payment provider that lives inside the test JVM, so each test decides
 * exactly what the payment answers (no randomness = no flaky tests).
 * Uses the JDK's built-in HTTP server, no extra dependency.
 */
public final class FakePaymentServer {

    public enum Mode { SUCCEED, DECLINE, HANG }

    private final HttpServer server;
    private volatile Mode mode = Mode.SUCCEED;
    /** In HANG mode: did the card get charged before the hang? (what reconciliation will find) */
    private volatile boolean hangCharges = true;
    /** Simulate the provider's status endpoint being down. */
    private volatile boolean lookupsDown = false;
    /** What the provider "knows": paymentId -> SUCCEEDED / DECLINED / REFUNDED. */
    private final Map<String, String> known = new ConcurrentHashMap<>();
    public final AtomicInteger charges = new AtomicInteger();
    public final AtomicInteger refunds = new AtomicInteger();

    private FakePaymentServer(HttpServer server) {
        this.server = server;
    }

    public static FakePaymentServer start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            FakePaymentServer fake = new FakePaymentServer(server);
            server.createContext("/payments", fake::handle);
            server.setExecutor(Executors.newCachedThreadPool());
            server.start();
            return fake;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public String baseUrl() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    public void mode(Mode mode) {
        this.mode = mode;
    }

    public void hangCharges(boolean charged) {
        this.hangCharges = charged;
    }

    public void lookupsDown(boolean down) {
        this.lookupsDown = down;
    }

    /** Pretend the provider already has this payment (e.g. we crashed right after it charged). */
    public void record(String paymentId, String status) {
        known.put(paymentId, status);
    }

    public void reset() {
        mode = Mode.SUCCEED;
        hangCharges = true;
        lookupsDown = false;
    }

    private void handle(HttpExchange ex) throws IOException {
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String path = ex.getRequestURI().getPath(); // /payments or /payments/{id} or /payments/{id}/refund

        if ("GET".equals(ex.getRequestMethod())) { // reconciliation: "did you charge this?"
            if (lookupsDown) {
                respond(ex, 503, "{}");
                return;
            }
            String id = path.substring("/payments/".length());
            String status = known.get(id);
            if (status == null) {
                respond(ex, 404, "{}");
            } else {
                respond(ex, 200, "{\"paymentId\":\"" + id + "\",\"status\":\"" + status + "\"}");
            }
            return;
        }
        if (path.endsWith("/refund")) {
            refunds.incrementAndGet();
            String id = path.substring("/payments/".length(), path.length() - "/refund".length());
            known.put(id, "REFUNDED");
            respond(ex, 200, "{\"status\":\"REFUNDED\"}");
            return;
        }

        charges.incrementAndGet();
        String paymentId = body.replaceAll(".*\"paymentId\"\\s*:\\s*\"([^\"]+)\".*", "$1");
        switch (mode) {
            case SUCCEED -> {
                known.put(paymentId, "SUCCEEDED");
                respond(ex, 200, "{\"status\":\"SUCCEEDED\"}");
            }
            case DECLINE -> {
                known.put(paymentId, "DECLINED");
                respond(ex, 402, "{\"status\":\"DECLINED\"}");
            }
            case HANG -> {
                if (hangCharges) {
                    known.put(paymentId, "SUCCEEDED"); // money taken, but the caller won't hear back
                }
                sleep(3000); // longer than the app's payment timeout (1s in tests)
                respond(ex, 504, "{}");
            }
        }
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        try {
            ex.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(bytes);
            }
        } catch (IOException clientGone) {
            // the app already gave up waiting (timeout test): nothing to do
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
