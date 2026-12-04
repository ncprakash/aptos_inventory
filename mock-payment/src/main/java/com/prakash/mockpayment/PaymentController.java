package com.prakash.mockpayment;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * A fake card processor that behaves like a real, unreliable one:
 *   80% succeed, 15% are declined, 5% TIME OUT with an unknown result
 *   (the card may or may not have been charged).
 *
 * POST /payments                 charge (idempotent on paymentId)
 * GET  /payments/{id}            "did you charge this?" (used to reconcile unknowns)
 * POST /payments/{id}/refund     give the money back (used when undoing a checkout)
 *
 * After a TIMEOUT it also sends a webhook (if mock.webhook-url is set) to tell the
 * inventory app what really happened, like Stripe/Razorpay do.
 *
 * State lives in memory: this is a single-instance mock, so a ConcurrentHashMap
 * is the right tool here (unlike the inventory app, which has two replicas).
 */
@RestController
@RequestMapping("/payments")
public class PaymentController {

    private static final Logger log = LoggerFactory.getLogger(PaymentController.class);

    public enum Status { SUCCEEDED, DECLINED, REFUNDED, NOT_CHARGED }

    /** What can happen to a charge. A test can force one with the X-Mock-Outcome header. */
    public enum Outcome { SUCCESS, DECLINE, TIMEOUT_CHARGED, TIMEOUT_NOT_CHARGED }

    public record ChargeRequest(String paymentId, long amountCents) {}

    public record Payment(String paymentId, Status status, long amountCents) {}

    private final Map<String, Payment> payments = new ConcurrentHashMap<>();
    private final Map<String, Outcome> outcomes = new ConcurrentHashMap<>();

    private final double declineRate;
    private final double timeoutRate;
    private final long hangMillis;
    private final long delayMillis;
    private final String webhookUrl;
    private final String webhookSecret;
    private final HttpClient webhookHttp = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public PaymentController(@Value("${mock.decline-rate}") double declineRate,
                             @Value("${mock.timeout-rate}") double timeoutRate,
                             @Value("${mock.hang-ms}") long hangMillis,
                             @Value("${mock.delay-ms:0}") long delayMillis,
                             @Value("${mock.webhook-url:}") String webhookUrl,
                             @Value("${mock.webhook-secret:}") String webhookSecret) {
        this.declineRate = declineRate;
        this.timeoutRate = timeoutRate;
        this.hangMillis = hangMillis;
        this.delayMillis = delayMillis;
        this.webhookUrl = webhookUrl;
        this.webhookSecret = webhookSecret;
    }

    @PostMapping
    public ResponseEntity<Payment> charge(@RequestBody ChargeRequest request,
                                          @RequestHeader(value = "X-Mock-Outcome", required = false) String forced)
            throws InterruptedException {
        if (request.paymentId() == null || request.paymentId().isBlank() || request.amountCents() <= 0) {
            return ResponseEntity.badRequest().build();
        }
        String id = request.paymentId();

        // Idempotency: a retry with the same paymentId never charges twice.
        Payment existing = payments.get(id);
        if (existing != null && existing.status() != Status.NOT_CHARGED) {
            log.info("charge {} replayed -> {}", id, existing.status());
            return respond(existing);
        }

        // Decide the outcome exactly once per paymentId, even if two requests race.
        Outcome outcome = outcomes.compute(id, (key, old) ->
                old != null && old != Outcome.TIMEOUT_NOT_CHARGED ? old
                        : forced != null ? Outcome.valueOf(forced) : roll());
        log.info("charge {} amount={} -> {}", id, request.amountCents(), outcome);
        Thread.sleep(delayMillis); // normal processing time of a real card network

        switch (outcome) {
            case SUCCESS -> {
                return respond(save(id, Status.SUCCEEDED, request.amountCents()));
            }
            case DECLINE -> {
                return respond(save(id, Status.DECLINED, request.amountCents()));
            }
            case TIMEOUT_CHARGED -> {
                save(id, Status.SUCCEEDED, request.amountCents()); // money taken...
                Thread.sleep(hangMillis);                          // ...but the caller never hears back
                sendWebhook(id, Status.SUCCEEDED);                 // later, tell them by webhook
                return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).build();
            }
            default -> { // TIMEOUT_NOT_CHARGED
                save(id, Status.NOT_CHARGED, request.amountCents()); // nothing taken
                Thread.sleep(hangMillis);                             // and the caller never hears back
                sendWebhook(id, Status.NOT_CHARGED);
                return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).build();
            }
        }
    }

    /** Reconcile: 200 with the status if we know this payment, 404 if it was never charged. */
    @GetMapping("/{paymentId}")
    public ResponseEntity<Payment> status(@PathVariable String paymentId) {
        Payment p = payments.get(paymentId);
        if (p == null || p.status() == Status.NOT_CHARGED) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(p);
    }

    /** Refund a successful charge. Safe to call twice. */
    @PostMapping("/{paymentId}/refund")
    public ResponseEntity<Payment> refund(@PathVariable String paymentId) {
        Payment p = payments.get(paymentId);
        if (p == null || p.status() == Status.NOT_CHARGED) {
            return ResponseEntity.notFound().build();
        }
        if (p.status() == Status.DECLINED) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(p); // nothing to refund
        }
        Payment refunded = save(paymentId, Status.REFUNDED, p.amountCents());
        log.info("refund {}", paymentId);
        return ResponseEntity.ok(refunded);
    }

    /**
     * Tell the inventory app the real result. Sent ONCE, no retries: if it is lost,
     * the app's recovery worker still finds the answer with GET /payments/{id}.
     */
    private void sendWebhook(String paymentId, Status status) {
        if (webhookUrl.isBlank()) {
            return;
        }
        String body = "{\"paymentId\":\"" + paymentId + "\",\"status\":\"" + status + "\"}";
        try {
            HttpResponse<Void> r = webhookHttp.send(HttpRequest.newBuilder(URI.create(webhookUrl))
                            .timeout(Duration.ofSeconds(5))
                            .header("Content-Type", "application/json")
                            .header("X-Webhook-Secret", webhookSecret)
                            .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.discarding());
            log.info("webhook {} {} -> HTTP {}", paymentId, status, r.statusCode());
        } catch (Exception e) {
            log.warn("webhook {} {} lost: {}", paymentId, status, e.toString());
        }
    }

    private Outcome roll() {
        double r = ThreadLocalRandom.current().nextDouble();
        if (r < declineRate) return Outcome.DECLINE;
        if (r < declineRate + timeoutRate) {
            // A timeout hides the real result: half the time the card WAS charged.
            return ThreadLocalRandom.current().nextBoolean()
                    ? Outcome.TIMEOUT_CHARGED : Outcome.TIMEOUT_NOT_CHARGED;
        }
        return Outcome.SUCCESS;
    }

    private Payment save(String id, Status status, long amountCents) {
        Payment p = new Payment(id, status, amountCents);
        payments.put(id, p);
        return p;
    }

    /** 200 for success/refund, 402 Payment Required for a decline. */
    private static ResponseEntity<Payment> respond(Payment p) {
        HttpStatus code = p.status() == Status.DECLINED ? HttpStatus.PAYMENT_REQUIRED : HttpStatus.OK;
        return ResponseEntity.status(code).body(p);
    }
}
