package com.prakash.inventory;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Level 1: Idempotency-Key on every write. */
class IdempotencyIntegrationTest extends IntegrationTestBase {

    @Test
    void replayReturnsTheOriginalResponseAndHoldsOnlyOnce() {
        String sku = newSku("WH-BLR", 10, 0);
        String k = key();

        Resp first = reserve(k, sku, 2);
        Resp second = reserve(k, sku, 2);

        assertThat(second.status()).isEqualTo(first.status()).isEqualTo(201);
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(reserved(sku, "WH-BLR")).isEqualTo(2);
    }

    @Test
    void parallelRetriesWithSameKeyCreateOneReservation() throws Exception {
        String sku = newSku("WH-BLR", 10, 0);
        String k = key();

        List<Resp> results = runConcurrently(20, () -> reserve(k, sku, 2));

        // In-flight duplicates WAIT for the first one, then get its answer.
        assertThat(results).extracting(Resp::status).containsOnly(201);
        assertThat(results).extracting(r -> r.field("reservationId")).containsOnly(results.get(0).field("reservationId"));
        assertThat(reserved(sku, "WH-BLR")).isEqualTo(2);
    }

    @Test
    void businessErrorsAreReplayedToo() {
        String sku = newSku("WH-BLR", 1, 0);
        String k = key();

        assertThat(reserve(k, sku, 5).status()).isEqualTo(409);
        jdbc.update("UPDATE inventory SET on_hand = 100 WHERE sku_id = ?", sku);
        // Same key -> same answer, even though stock now exists
        assertThat(reserve(k, sku, 5).status()).isEqualTo(409);
    }

    @Test
    void sameKeyWithDifferentBodyIsRejected() {
        String sku = newSku("WH-BLR", 10, 0);
        String k = key();

        assertThat(reserve(k, sku, 1).status()).isEqualTo(201);
        Resp reused = reserve(k, sku, 2);

        assertThat(reused.status()).isEqualTo(422);
        assertThat(reused.field("error")).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(reserved(sku, "WH-BLR")).isEqualTo(1);
    }

    @Test
    void missingKeyIs400() {
        String sku = newSku("WH-BLR", 10, 0);
        assertThat(reserve(null, sku, 1).status()).isEqualTo(400);
        assertThat(reserved(sku, "WH-BLR")).isZero();
    }
}
