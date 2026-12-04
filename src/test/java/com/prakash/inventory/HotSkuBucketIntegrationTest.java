package com.prakash.inventory;

import com.prakash.inventory.workers.ExpiryService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Level 3: a hot SKU whose stock at one node is split over several rows (buckets).
 * Buyers spread over the buckets, and every bucket keeps the same guarantees as a normal row.
 */
class HotSkuBucketIntegrationTest extends IntegrationTestBase {

    @Autowired
    ExpiryService expiry;

    @Test
    void manyBuyersSellExactlyTheStockAcrossAllBuckets() throws Exception {
        String sku = bucketedSku(8, 25); // 200 units in 8 rows

        List<Integer> codes = runConcurrently(300, () -> reserve(key(), sku, 1).status());

        assertThat(codes.stream().filter(c -> c == 201).count()).isEqualTo(200); // no oversell, no undersell
        assertThat(codes.stream().filter(c -> c == 409).count()).isEqualTo(100);
        // every bucket is used and sold out exactly: buyers really spread over the rows
        for (Map<String, Object> b : buckets(sku)) {
            assertThat(b.get("reserved")).isEqualTo(25);
        }
        assertEveryBucketMatchesItsHolds(sku);
    }

    @Test
    void releaseAndSaleGoBackToTheBucketTheHoldCameFrom() throws Exception {
        String sku = bucketedSku(4, 5); // 20 units in 4 rows
        String sold = reserve(key(), sku, 2).field("reservationId");
        String expired = reserve(key(), sku, 2).field("reservationId");
        reserve(key(), sku, 1); // stays held

        assertThat(checkout(key(), sold).status()).isEqualTo(201); // sale leaves its own bucket
        makeHoldExpired(expired);
        expiry.expireBatch(100);                                   // release goes back to its own bucket

        assertEveryBucketMatchesItsHolds(sku);
        int onHand = buckets(sku).stream().mapToInt(b -> (Integer) b.get("on_hand")).sum();
        assertThat(onHand).isEqualTo(18); // 2 units sold
        assertThat(totalReserved(sku)).isEqualTo(1);
    }

    @Test
    void aNormalSkuKeepsOneRow() {
        String sku = newSku("WH-BLR", 10, 0);
        reserve(key(), sku, 3);
        assertThat(buckets(sku)).hasSize(1);
        assertThat(reserved(sku, "WH-BLR")).isEqualTo(3);
    }

    // ------------------------------------------------------------ helpers

    private String bucketedSku(int buckets, int unitsPerBucket) {
        String sku = "HOT-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO skus (id, name, price_cents) VALUES (?, 'hot', 1000)", sku);
        for (int b = 0; b < buckets; b++) {
            jdbc.update("INSERT INTO inventory (sku_id, node_id, bucket, on_hand, safety_stock) VALUES (?, 'WH-BLR', ?, ?, 0)",
                    sku, b, unitsPerBucket);
        }
        return sku;
    }

    private List<Map<String, Object>> buckets(String sku) {
        return jdbc.queryForList("SELECT bucket, on_hand, reserved FROM inventory WHERE sku_id = ? ORDER BY bucket", sku);
    }

    private int totalReserved(String sku) {
        return jdbc.queryForObject("SELECT sum(reserved) FROM inventory WHERE sku_id = ?", Integer.class, sku);
    }

    /** In every bucket: reserved = the units of the live holds that took from THAT bucket. */
    private void assertEveryBucketMatchesItsHolds(String sku) {
        int mismatched = jdbc.queryForObject("""
                SELECT count(*) FROM inventory i
                 WHERE i.sku_id = ?
                   AND i.reserved <> (SELECT coalesce(sum(l.qty), 0)
                                        FROM reservation_lines l JOIN reservations r ON r.id = l.reservation_id
                                       WHERE l.sku_id = i.sku_id AND l.node_id = i.node_id AND l.bucket = i.bucket
                                         AND r.status IN ('ACTIVE', 'CHECKING_OUT'))""", Integer.class, sku);
        assertThat(mismatched).isZero();
    }
}
