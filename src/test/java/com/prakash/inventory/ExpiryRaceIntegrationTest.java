package com.prakash.inventory;

import com.prakash.inventory.workers.ExpiryService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tries to break the design: the customer pays at the very last moment of the hold,
 * while the expiry worker is releasing that same hold.
 *
 * Only two outcomes are allowed:
 *   checkout wins -> 201, order created, stock sold, hold CONSUMED
 *   expiry wins   -> 409, NO checkout row (so the card was never charged), stock back, hold EXPIRED
 * Never: charged without stock, stock sold twice, or stock stuck in "reserved".
 */
class ExpiryRaceIntegrationTest extends IntegrationTestBase {

    private static final int ROUNDS = 40;

    @Autowired
    ExpiryService expiry;

    @Test
    void checkoutAndExpiryAtTheSameInstantNeverChargeWithoutStock() throws Exception {
        Map<String, Integer> outcomes = new TreeMap<>();

        for (int round = 0; round < ROUNDS; round++) {
            String sku = newSku("WH-BLR", 10, 0);
            String reservationId = reserve(key(), sku, 2).field("reservationId");
            // The hold expires 0..39 ms from now (a different moment each round), and both racers
            // start at once. Early rounds: the hold is already gone. Late rounds: the customer is in
            // time. In between: the two really collide on the same row.
            jdbc.update("UPDATE reservations SET expires_at = now() + make_interval(secs => ?) WHERE id = ?::uuid",
                    round * 0.001, reservationId);

            // Two racers released at the same instant: the customer's checkout and the expiry worker.
            AtomicInteger racer = new AtomicInteger();
            List<Resp> responses = new CopyOnWriteArrayList<>();
            runConcurrently(2, () -> {
                if (racer.getAndIncrement() == 0) {
                    responses.add(checkout(key(), reservationId));
                } else {
                    expiry.expireBatch(100);
                }
                return null;
            });
            Resp r = responses.get(0);
            // If the worker ran a moment too early, the next worker run (every 2 s in real life) cleans up.
            expiry.expireBatch(100);

            String hold = reservationStatus(reservationId);
            int checkoutRows = jdbc.queryForObject(
                    "SELECT count(*) FROM checkouts WHERE reservation_id = ?::uuid", Integer.class, reservationId);

            if (r.status() == 201) {
                // checkout won: paid, sold, and the worker left the hold alone
                assertThat(r.field("status")).isEqualTo("CONFIRMED");
                assertThat(hold).isEqualTo("CONSUMED");
                assertThat(ordersFor(r.field("checkoutId"))).isEqualTo(1);
                assertThat(onHand(sku, "WH-BLR")).isEqualTo(8);
            } else {
                // expiry won: rejected BEFORE any payment, stock is back
                assertThat(r.status()).isEqualTo(409);
                assertThat(r.field("error")).isIn("RESERVATION_EXPIRED", "RESERVATION_NOT_ACTIVE");
                assertThat(hold).isEqualTo("EXPIRED");
                assertThat(checkoutRows).as("no checkout row = the card was never charged").isZero();
                assertThat(onHand(sku, "WH-BLR")).isEqualTo(10);
            }
            // either way, nothing is left stuck in "reserved"
            assertThat(reserved(sku, "WH-BLR")).isZero();
            outcomes.merge(r.status() == 201 ? "checkout won" : "expiry won", 1, Integer::sum);
        }
        System.out.println("Expiry race outcomes over " + ROUNDS + " rounds: " + outcomes);
        // both outcomes must really have happened, or this test did not test the race
        assertThat(outcomes).containsKeys("checkout won", "expiry won");
    }
}
