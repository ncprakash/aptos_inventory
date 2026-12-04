package com.prakash.inventory;

import com.prakash.inventory.FakePaymentServer.Mode;
import com.prakash.inventory.checkout.SagaRecoveryService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Level 2: "correct handling of payment UNKNOWN" and "recovers after kill -9 with no leaked reservations".
 *
 * A crash is simulated by writing the state a dead replica would leave behind
 * (a checkout stuck at some step, nobody working on it), then checking that the
 * recovery worker - with no API call - finishes or undoes it.
 */
class RecoveryIntegrationTest extends IntegrationTestBase {

    private static final Duration WAIT = Duration.ofSeconds(20);

    @Autowired
    SagaRecoveryService recovery;

    // ------------------------------------------------------------ payment UNKNOWN

    @Test
    void unknownPaymentThatWasChargedBecomesConfirmed() throws Exception {
        PAYMENTS.mode(Mode.HANG);
        PAYMENTS.hangCharges(true); // the card WAS charged, we just never heard back
        String sku = newSku("WH-BLR", 10, 0);
        String reservationId = reserve(key(), sku, 2).field("reservationId");

        Resp r = checkout(key(), reservationId);
        assertThat(r.field("status")).isEqualTo("PAYMENT_UNKNOWN");
        String checkoutId = r.field("checkoutId");

        await(WAIT, () -> checkoutStatus(checkoutId).equals("CONFIRMED"));
        assertThat(ordersFor(checkoutId)).isEqualTo(1);
        assertThat(onHand(sku, "WH-BLR")).isEqualTo(8);
        assertThat(reserved(sku, "WH-BLR")).isZero();
        // and the API shows it too
        assertThat(http.get().uri("/checkout/" + checkoutId).retrieve().body(String.class)).contains("CONFIRMED");
    }

    @Test
    void unknownPaymentThatWasNotChargedReleasesTheStock() throws Exception {
        PAYMENTS.mode(Mode.HANG);
        PAYMENTS.hangCharges(false); // the card was NOT charged
        String sku = newSku("WH-BLR", 10, 0);
        String reservationId = reserve(key(), sku, 2).field("reservationId");

        String checkoutId = checkout(key(), reservationId).field("checkoutId");

        await(WAIT, () -> checkoutStatus(checkoutId).equals("FAILED"));
        assertThat(reserved(sku, "WH-BLR")).isZero();      // stock is sellable again
        assertThat(onHand(sku, "WH-BLR")).isEqualTo(10);   // nothing was sold
        assertThat(ordersFor(checkoutId)).isZero();
        assertThat(reservationStatus(reservationId)).isEqualTo("RELEASED");
    }

    @Test
    void providerDownKeepsTheHoldThenResolvesWhenItIsBack() throws Exception {
        PAYMENTS.mode(Mode.HANG);
        PAYMENTS.lookupsDown(true);
        String sku = newSku("WH-BLR", 10, 0);
        String reservationId = reserve(key(), sku, 2).field("reservationId");
        String checkoutId = checkout(key(), reservationId).field("checkoutId");

        // The worker keeps asking and keeps getting no answer: it must NOT guess.
        await(WAIT, () -> attempts(checkoutId) >= 2);
        assertThat(checkoutStatus(checkoutId)).isEqualTo("PAYMENT_UNKNOWN");
        assertThat(reserved(sku, "WH-BLR")).isEqualTo(2);

        PAYMENTS.lookupsDown(false); // provider is back

        await(WAIT, () -> checkoutStatus(checkoutId).equals("CONFIRMED"));
        assertThat(onHand(sku, "WH-BLR")).isEqualTo(8);
    }

    // ------------------------------------------------------------ crash (kill -9) at each step

    @Test
    void crashBeforePaymentReachedProviderReleasesTheHold() throws Exception {
        String sku = newSku("WH-BLR", 10, 0);
        Stuck stuck = simulateCrash(sku, 3, "PAYMENT_PENDING"); // provider never saw this payment

        await(WAIT, () -> checkoutStatus(stuck.checkoutId).equals("FAILED"));
        assertThat(reserved(sku, "WH-BLR")).isZero(); // no leaked hold
        assertThat(onHand(sku, "WH-BLR")).isEqualTo(10);
    }

    @Test
    void crashDuringPaymentCallAfterTheCardWasChargedConfirmsTheOrder() throws Exception {
        String sku = newSku("WH-BLR", 10, 0);
        Stuck stuck = simulateCrash(sku, 3, "PAYMENT_PENDING");
        PAYMENTS.record(stuck.checkoutId, "SUCCEEDED"); // provider took the money just before we died

        await(WAIT, () -> checkoutStatus(stuck.checkoutId).equals("CONFIRMED"));
        assertThat(ordersFor(stuck.checkoutId)).isEqualTo(1);
        assertThat(onHand(sku, "WH-BLR")).isEqualTo(7);
        assertThat(reserved(sku, "WH-BLR")).isZero();
    }

    @Test
    void crashAfterPaymentBeforeTheOrderFinishesTheOrder() throws Exception {
        String sku = newSku("WH-BLR", 10, 0);
        Stuck stuck = simulateCrash(sku, 3, "PAID");

        await(WAIT, () -> checkoutStatus(stuck.checkoutId).equals("CONFIRMED"));
        assertThat(ordersFor(stuck.checkoutId)).isEqualTo(1);
        assertThat(onHand(sku, "WH-BLR")).isEqualTo(7);
        assertThat(reserved(sku, "WH-BLR")).isZero();
        assertThat(reservationStatus(stuck.reservationId)).isEqualTo("CONSUMED");
    }

    @Test
    void manyWorkersAtOnceFinishEachCheckoutExactlyOnce() throws Exception {
        String sku = newSku("WH-BLR", 100, 0);
        List<Stuck> stuck = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            stuck.add(simulateCrash(sku, 1, "PAID"));
        }

        // 4 extra "replicas" racing the background worker for the same stuck checkouts
        runConcurrently(4, () -> recovery.recoverBatch(50));

        await(WAIT, () -> stuck.stream().allMatch(s -> checkoutStatus(s.checkoutId).equals("CONFIRMED")));
        for (Stuck s : stuck) {
            assertThat(ordersFor(s.checkoutId)).isEqualTo(1);
        }
        assertThat(onHand(sku, "WH-BLR")).isEqualTo(80); // sold exactly 20, not more
        assertThat(reserved(sku, "WH-BLR")).isZero();
    }

    // ------------------------------------------------------------ helpers

    private record Stuck(String reservationId, String checkoutId) {}

    /**
     * Leaves the database exactly as a replica killed at `status` would:
     * the hold is CHECKING_OUT, the checkout is stuck, and its grace period is over.
     */
    private Stuck simulateCrash(String sku, int qty, String status) {
        String reservationId = reserve(key(), sku, qty).field("reservationId");
        jdbc.update("UPDATE reservations SET status = 'CHECKING_OUT' WHERE id = ?::uuid", reservationId);
        String checkoutId = jdbc.queryForObject("""
                INSERT INTO checkouts (reservation_id, status, amount_cents, next_check_at)
                VALUES (?::uuid, ?, ?, now() - interval '1 second')
                RETURNING id::text
                """, String.class, reservationId, status, qty * 1000L);
        return new Stuck(reservationId, checkoutId);
    }

    private int attempts(String checkoutId) {
        return jdbc.queryForObject("SELECT attempts FROM checkouts WHERE id = ?::uuid", Integer.class, checkoutId);
    }
}
