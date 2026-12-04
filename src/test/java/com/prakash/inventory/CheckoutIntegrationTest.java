package com.prakash.inventory;

import com.prakash.inventory.FakePaymentServer.Mode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Level 1: checkout saga with undo on decline (+ unknown kept safe, + idempotent checkout). */
class CheckoutIntegrationTest extends IntegrationTestBase {

    @Test
    void successfulPaymentCreatesOrderAndSellsStock() {
        String sku = newSku("WH-BLR", 10, 0);
        String reservationId = reserve(key(), sku, 3).field("reservationId");

        Resp r = checkout(key(), reservationId);

        assertThat(r.status()).isEqualTo(201);
        assertThat(r.field("status")).isEqualTo("CONFIRMED");
        assertThat(r.field("orderId")).isNotBlank();
        assertThat(r.body().get("shipments")).hasSize(1);
        assertThat(r.body().get("shipments").get(0).get("nodeId").asString()).isEqualTo("WH-BLR");
        // stock really left the building: on_hand 10 -> 7, nothing held any more
        assertThat(onHand(sku, "WH-BLR")).isEqualTo(7);
        assertThat(reserved(sku, "WH-BLR")).isZero();
        assertThat(reservationStatus(reservationId)).isEqualTo("CONSUMED");
    }

    @Test
    void splitReservationBecomesOneShipmentPerNode() {
        String sku = newSku("WH-BLR", 2, 0);
        addStock(sku, "WH-DEL", 3, 0); // no single node has 4 -> must split 2 (BLR) + 2 (DEL)
        String reservationId = reserve(key(), sku, 4).field("reservationId");

        Resp r = checkout(key(), reservationId);

        assertThat(r.status()).isEqualTo(201);
        assertThat(r.body().get("shipments")).hasSize(2);
        assertThat(onHand(sku, "WH-BLR")).isZero();
        assertThat(onHand(sku, "WH-DEL")).isEqualTo(1);
    }

    @Test
    void declinedPaymentReleasesTheHoldAndCreatesNoOrder() {
        PAYMENTS.mode(Mode.DECLINE);
        String sku = newSku("WH-BLR", 10, 0);
        String reservationId = reserve(key(), sku, 3).field("reservationId");
        assertThat(reserved(sku, "WH-BLR")).isEqualTo(3);

        Resp r = checkout(key(), reservationId);

        assertThat(r.status()).isEqualTo(402);
        assertThat(r.field("status")).isEqualTo("PAYMENT_DECLINED");
        assertThat(reserved(sku, "WH-BLR")).isZero();   // undo: stock is sellable again
        assertThat(onHand(sku, "WH-BLR")).isEqualTo(10);
        assertThat(ordersFor(r.field("checkoutId"))).isZero();
        assertThat(reservationStatus(reservationId)).isEqualTo("RELEASED");
    }

    @Test
    void unknownPaymentKeepsTheHoldEvenAfterItsExpiryTime() throws Exception {
        PAYMENTS.mode(Mode.HANG);
        PAYMENTS.lookupsDown(true); // provider can't tell us yet, so the answer stays UNKNOWN
        String sku = newSku("WH-BLR", 10, 0);
        String reservationId = reserve(key(), sku, 2).field("reservationId");

        Resp r = checkout(key(), reservationId);

        assertThat(r.status()).isEqualTo(202);
        assertThat(r.field("status")).isEqualTo("PAYMENT_UNKNOWN");

        // Even if the hold's clock runs out, the expiry worker must NOT release it:
        // the customer may have been charged.
        makeHoldExpired(reservationId);
        Thread.sleep(3000); // ~10 expiry worker runs, and the recovery worker tries too
        assertThat(reserved(sku, "WH-BLR")).isEqualTo(2);
        assertThat(reservationStatus(reservationId)).isEqualTo("CHECKING_OUT");
        assertThat(checkoutStatus(r.field("checkoutId"))).isEqualTo("PAYMENT_UNKNOWN");
        assertThat(ordersFor(r.field("checkoutId"))).isZero();
    }

    @Test
    void retriedCheckoutWithSameKeyChargesOnceAndReturnsSameOrder() throws Exception {
        String sku = newSku("WH-BLR", 10, 0);
        String reservationId = reserve(key(), sku, 1).field("reservationId");
        String k = "k-77-" + key();
        int chargesBefore = PAYMENTS.charges.get();

        // The k-77 case: retries arrive while the first call is still running
        List<Resp> results = runConcurrently(10, () -> checkout(k, reservationId));

        assertThat(results).extracting(Resp::status).containsOnly(201);
        assertThat(results).extracting(x -> x.field("orderId")).containsOnly(results.get(0).field("orderId"));
        assertThat(PAYMENTS.charges.get() - chargesBefore).isEqualTo(1);
        assertThat(ordersFor(results.get(0).field("checkoutId"))).isEqualTo(1);
        assertThat(onHand(sku, "WH-BLR")).isEqualTo(9);
    }

    @Test
    void expiredReservationCannotBeCheckedOut() {
        String sku = newSku("WH-BLR", 10, 0);
        String reservationId = reserve(key(), sku, 1).field("reservationId");
        makeHoldExpired(reservationId);
        int chargesBefore = PAYMENTS.charges.get();

        Resp r = checkout(key(), reservationId);

        assertThat(r.status()).isEqualTo(409);
        assertThat(PAYMENTS.charges.get()).isEqualTo(chargesBefore); // never charged
        // Either we saw it first (EXPIRED check) or the worker already released it (NOT_ACTIVE)
        assertThat(r.field("error")).isIn("RESERVATION_EXPIRED", "RESERVATION_NOT_ACTIVE");
    }

    @Test
    void unknownReservationIs404() {
        Resp r = checkout(key(), "00000000-0000-0000-0000-000000000000");
        assertThat(r.status()).isEqualTo(404);
    }
}
