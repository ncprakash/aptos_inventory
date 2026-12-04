package com.prakash.inventory;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** POST /allocations/preview: both plans for one cart, and nothing is reserved. */
class AllocationPreviewIntegrationTest extends IntegrationTestBase {

    @Test
    void showsGreedyAndOursWithoutReservingAnything() {
        // Customer in Mumbai. Shoe: Mumbai store (nearest) and Bengaluru. Bottle: Bengaluru only.
        String shoe = newSku("ST-MUM", 5, 0);
        addStock(shoe, "WH-BLR", 5, 0);
        String bottle = newSku("WH-BLR", 5, 0);

        Resp r = post("/allocations/preview", null, Map.of(
                "shipLat", 19.08, "shipLon", 72.88,
                "lines", List.of(Map.of("skuId", shoe, "qty", 1), Map.of("skuId", bottle, "qty", 1))));

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().at("/greedy/shipments").asInt()).isEqualTo(2);  // shoe MUM + bottle BLR
        assertThat(r.body().at("/optimal/shipments").asInt()).isEqualTo(1); // both from BLR
        assertThat(r.body().at("/optimal/lines/0/nodeId").asString()).isEqualTo("WH-BLR");
        assertThat(reserved(shoe, "ST-MUM") + reserved(shoe, "WH-BLR") + reserved(bottle, "WH-BLR")).isZero();
    }

    @Test
    void notEnoughStockIs409() {
        String sku = newSku("WH-BLR", 1, 0);
        Resp r = post("/allocations/preview", null, Map.of(
                "shipLat", SHIP_LAT, "shipLon", SHIP_LON, "lines", List.of(Map.of("skuId", sku, "qty", 2))));
        assertThat(r.status()).isEqualTo(409);
    }
}
