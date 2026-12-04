package com.prakash.inventory;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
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

    private void handle(HttpExchange ex) throws IOException {
        ex.getRequestBody().readAllBytes();
        if (ex.getRequestURI().getPath().endsWith("/refund")) {
            refunds.incrementAndGet();
            respond(ex, 200, "{\"status\":\"REFUNDED\"}");
            return;
        }
        charges.incrementAndGet();
        switch (mode) {
            case SUCCEED -> respond(ex, 200, "{\"status\":\"SUCCEEDED\"}");
            case DECLINE -> respond(ex, 402, "{\"status\":\"DECLINED\"}");
            case HANG -> {
                sleep(3000); // longer than the app's payment timeout (1s in tests)
                respond(ex, 200, "{\"status\":\"SUCCEEDED\"}");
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
