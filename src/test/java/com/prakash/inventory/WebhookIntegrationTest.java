package com.prakash.inventory;

import com.prakash.inventory.FakePaymentServer.Mode;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The payment webhook: the provider TELLS us what happened to a timed-out payment.
 *
 * In every test the provider's lookup API is DOWN, so the recovery worker cannot
 * resolve anything: if the checkout gets resolved, the webhook did it.
 * (A lost webhook is covered by RecoveryIntegrationTest: the worker resolves it.)
 */
class WebhookIntegrationTest extends IntegrationTestBase {

    @Test
    void webhookChargedConfirmsAnUnknownPayment() {
        String checkoutId = unknownCheckout(newSku("WH-BLR", 10, 0));

        Resp r = webhook("dev-webhook-secret", checkoutId, "SUCCEEDED");

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().path("handled").asBoolean()).isTrue();
        assertThat(checkoutStatus(checkoutId)).isEqualTo("CONFIRMED"); // at once, no waiting for the worker
        assertThat(ordersFor(checkoutId)).isEqualTo(1);
    }

    @Test
    void webhookDeclinedReleasesTheStock() {
        String sku = newSku("WH-BLR", 10, 0);
        String checkoutId = unknownCheckout(sku);

        webhook("dev-webhook-secret", checkoutId, "DECLINED");

        assertThat(checkoutStatus(checkoutId)).isEqualTo("PAYMENT_DECLINED");
        assertThat(reserved(sku, "WH-BLR")).isZero();
        assertThat(ordersFor(checkoutId)).isZero();
    }

    @Test
    void duplicateWebhookCreatesOneOrder() {
        String checkoutId = unknownCheckout(newSku("WH-BLR", 10, 0));

        webhook("dev-webhook-secret", checkoutId, "SUCCEEDED");
        Resp again = webhook("dev-webhook-secret", checkoutId, "SUCCEEDED");

        assertThat(again.body().path("handled").asBoolean()).isFalse(); // already resolved: ignored
        assertThat(ordersFor(checkoutId)).isEqualTo(1);
    }

    @Test
    void webhookWithWrongSecretIsRejected() {
        String checkoutId = unknownCheckout(newSku("WH-BLR", 10, 0));

        Resp r = webhook("guessed-secret", checkoutId, "SUCCEEDED");

        assertThat(r.status()).isEqualTo(401);
        assertThat(checkoutStatus(checkoutId)).isEqualTo("PAYMENT_UNKNOWN"); // a fake "paid" changed nothing
        assertThat(ordersFor(checkoutId)).isZero();
    }

    /** A checkout whose payment timed out (PAYMENT_UNKNOWN), with the provider's lookup API down. */
    private String unknownCheckout(String sku) {
        PAYMENTS.mode(Mode.HANG);
        PAYMENTS.lookupsDown(true);
        String reservationId = reserve(key(), sku, 2).field("reservationId");
        Resp r = checkout(key(), reservationId);
        assertThat(r.field("status")).isEqualTo("PAYMENT_UNKNOWN");
        return r.field("checkoutId");
    }

    private Resp webhook(String secret, String checkoutId, String status) {
        return http.post().uri("/payments/webhook")
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Webhook-Secret", secret)
                .body(Map.of("paymentId", checkoutId, "status", status))
                .exchange((rq, rs) -> new Resp(rs.getStatusCode().value(), json.readTree(rs.getBody().readAllBytes())));
    }
}
