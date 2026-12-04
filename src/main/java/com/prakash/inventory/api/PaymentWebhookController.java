package com.prakash.inventory.api;

import com.prakash.inventory.checkout.SagaRecoveryService;
import com.prakash.inventory.common.ApiExceptionHandler;
import com.prakash.inventory.payment.PaymentClient.ProviderStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.UUID;

/**
 * POST /payments/webhook: the payment provider tells us the result of a payment.
 *
 * Fast path for PAYMENT_UNKNOWN checkouts: no need to wait for the recovery worker.
 * The worker still runs as the safety net, because a webhook can be lost.
 *
 * Security: the provider sends a shared secret in X-Webhook-Secret, so nobody else can
 * fake "SUCCEEDED". (A real provider signs the body with HMAC; a shared secret keeps it simple.)
 * No Idempotency-Key needed: a duplicate webhook finds the checkout already resolved and does nothing.
 */
@RestController
public class PaymentWebhookController {

    public record WebhookEvent(String paymentId, String status) {}

    private final SagaRecoveryService recovery;
    private final byte[] secret;

    public PaymentWebhookController(SagaRecoveryService recovery,
                                    @Value("${app.payment.webhook-secret}") String secret) {
        this.recovery = recovery;
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    @PostMapping("/payments/webhook")
    public ResponseEntity<?> receive(@RequestHeader(value = "X-Webhook-Secret", required = false) String given,
                                     @RequestBody WebhookEvent event) {
        // isEqual takes the same time whatever the input, so the secret can't be guessed by timing.
        if (given == null || !MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8), secret)) {
            return ResponseEntity.status(401).body(ApiExceptionHandler.body("UNAUTHORIZED", "bad webhook secret"));
        }
        ProviderStatus truth = switch (String.valueOf(event.status())) {
            case "SUCCEEDED" -> ProviderStatus.CHARGED;
            case "DECLINED" -> ProviderStatus.DECLINED;
            case "REFUNDED" -> ProviderStatus.REFUNDED;
            case "NOT_CHARGED" -> ProviderStatus.NOT_CHARGED;
            default -> null;
        };
        UUID checkoutId;
        try {
            checkoutId = UUID.fromString(String.valueOf(event.paymentId())); // paymentId = our checkout id
        } catch (IllegalArgumentException e) {
            truth = null;
            checkoutId = null;
        }
        if (truth == null) {
            return ResponseEntity.badRequest().body(ApiExceptionHandler.body("VALIDATION_FAILED", "bad webhook event"));
        }
        return ResponseEntity.ok(Map.of("handled", recovery.onWebhook(checkoutId, truth)));
    }
}
