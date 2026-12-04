package com.prakash.inventory;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Level 1: reserve with expiry, zero oversell, safety stock. */
class ReservationIntegrationTest extends IntegrationTestBase {

    @Test
    void holdReducesAvailableThenExpiresWithoutAnyApiCall() throws Exception {
        String sku = newSku("WH-BLR", 10, 0);

        Resp r = reserve(key(), sku, 3);

        assertThat(r.status()).isEqualTo(201);
        assertThat(r.field("status")).isEqualTo("ACTIVE");
        assertThat(reserved(sku, "WH-BLR")).isEqualTo(3); // available 7, reserved 3

        String id = r.field("reservationId");
        makeHoldExpired(id); // pretend 5 minutes have passed

        // No API call: the background worker alone must give the stock back.
        await(Duration.ofSeconds(10), () -> reserved(sku, "WH-BLR") == 0);
        assertThat(onHand(sku, "WH-BLR")).isEqualTo(10);
        assertThat(reservationStatus(id)).isEqualTo("EXPIRED");
    }

    @Test
    void lastUnitRaceHasExactlyOneWinner() throws Exception {
        String sku = newSku("WH-BLR", 1, 0);

        List<Resp> results = runConcurrently(2, () -> reserve(key(), sku, 1));

        assertThat(results).extracting(Resp::status).containsExactlyInAnyOrder(201, 409);
        Resp loser = results.stream().filter(x -> x.status() == 409).findFirst().orElseThrow();
        assertThat(loser.field("error")).isEqualTo("OUT_OF_STOCK");
        assertThat(reserved(sku, "WH-BLR")).isEqualTo(1);
    }

    @Test
    void fiftyBuyersForTenUnitsNeverOversell() throws Exception {
        String sku = newSku("WH-BLR", 10, 0);

        List<Resp> results = runConcurrently(50, () -> reserve(key(), sku, 1));

        assertThat(results.stream().filter(x -> x.status() == 201)).hasSize(10);
        assertThat(results.stream().filter(x -> x.status() == 409)).hasSize(40);
        assertThat(reserved(sku, "WH-BLR")).isEqualTo(10);
    }

    @Test
    void splitAcrossNodesIsAllOrNothing() throws Exception {
        String sku = newSku("WH-BLR", 2, 0);
        addStock(sku, "WH-DEL", 2, 0);

        // 5 wanted, only 4 exist in total -> nothing may be held anywhere
        assertThat(reserve(key(), sku, 5).status()).isEqualTo(409);
        assertThat(reserved(sku, "WH-BLR")).isZero();
        assertThat(reserved(sku, "WH-DEL")).isZero();

        // 3 wanted -> 2 from the nearest (BLR) + 1 from DEL
        Resp ok = reserve(key(), sku, 3);
        assertThat(ok.status()).isEqualTo(201);
        assertThat(reserved(sku, "WH-BLR")).isEqualTo(2);
        assertThat(reserved(sku, "WH-DEL")).isEqualTo(1);
    }

    @Test
    void safetyStockIsNeverSold() {
        // Like S7: 3 on hand, safety stock 2 -> only 1 sellable
        String sku = newSku("ST-CHN", 3, 2);

        assertThat(reserve(key(), sku, 2).status()).isEqualTo(409);
        assertThat(reserve(key(), sku, 1).status()).isEqualTo(201);
        assertThat(reserve(key(), sku, 1).status()).isEqualTo(409);
    }

    @Test
    void invalidRequestIs400() {
        String sku = newSku("WH-BLR", 5, 0);
        assertThat(reserve(key(), sku, 0).status()).isEqualTo(400);
        assertThat(reserve(key(), sku, -1).status()).isEqualTo(400);
    }
}
