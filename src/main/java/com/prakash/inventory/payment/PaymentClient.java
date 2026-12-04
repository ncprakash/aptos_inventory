package com.prakash.inventory.payment;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

/**
 * Talks to the payment provider (our mock-payment app).
 *
 * The important rule: a timeout or network error is NOT a failure. The provider
 * may have charged the card anyway, so we report UNKNOWN and never guess.
 */
@Component
public class PaymentClient {

    private static final Logger log = LoggerFactory.getLogger(PaymentClient.class);

    public enum ChargeResult { SUCCEEDED, DECLINED, UNKNOWN }

    private final RestClient http;

    public PaymentClient(@Value("${app.payment.base-url}") String baseUrl,
                         @Value("${app.payment.timeout-ms:3000}") long timeoutMs) {
        HttpClient jdkClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(jdkClient);
        factory.setReadTimeout(Duration.ofMillis(timeoutMs)); // give up waiting after this long
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    /**
     * Charge the card. paymentId = our checkout id, so if we ever retry,
     * the provider recognises it and does not charge twice.
     */
    public ChargeResult charge(String paymentId, long amountCents) {
        try {
            int status = http.post()
                    .uri("/payments")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("paymentId", paymentId, "amountCents", amountCents))
                    .exchange((request, response) -> response.getStatusCode().value());
            return switch (status) {
                case 200 -> ChargeResult.SUCCEEDED;
                case 402 -> ChargeResult.DECLINED;
                default -> ChargeResult.UNKNOWN; // 5xx, 504...: we cannot know what happened
            };
        } catch (RestClientException e) {
            // Timeout, connection refused, connection reset: the outcome is unknown.
            log.warn("Payment {} outcome unknown: {}", paymentId, e.getMessage());
            return ChargeResult.UNKNOWN;
        }
    }

    /** Give the money back (used when a checkout fails AFTER a successful charge). */
    public void refund(String paymentId) {
        http.post().uri("/payments/{id}/refund", paymentId).retrieve().toBodilessEntity();
    }
}
