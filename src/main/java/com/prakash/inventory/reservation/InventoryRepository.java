package com.prakash.inventory.reservation;

import com.prakash.inventory.allocation.NodeStock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.Collections;
import java.util.List;

/**
 * All SQL that changes stock levels lives here.
 *
 * The key idea: every change is ONE conditional UPDATE. Postgres checks the
 * condition and changes the row in a single atomic step while holding the
 * row lock, so two requests can never both pass the check for the last unit.
 * No global lock: only the one (sku, node) row is locked, for milliseconds.
 * A hot SKU can keep its stock at a node in several rows ("buckets", V7) so that
 * buyers lock different rows; every bucket obeys the same rules.
 */
@Repository
public class InventoryRepository {

    private final JdbcTemplate jdbc;

    public InventoryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Try to hold qty units of skuId at nodeId, in ONE of its buckets.
     * A normal SKU has one bucket (0), so this is the same single conditional UPDATE as always.
     * A hot SKU has several: SKIP LOCKED steers each buyer to a bucket nobody else is locking,
     * so up to N buyers proceed in parallel instead of queueing on one row.
     *
     * @return the bucket that was reserved from, or -1 if no bucket has qty units available
     */
    public int tryReserve(String skuId, String nodeId, int qty) {
        for (int attempt = 0; attempt < 10; attempt++) {
            // 1. Prefer a bucket with stock that no one is locking right now (never waits).
            Integer bucket = reserveIn(SKIP_LOCKED_PICK, skuId, nodeId, qty);
            if (bucket != null) {
                return bucket;
            }
            // 2. Every bucket with stock is busy (or there is none). Lock-free check first:
            //    if nothing is left, give up at once (fail fast, no lock queue).
            if (!hasBucketWith(skuId, nodeId, qty)) {
                return -1;
            }
            // 3. Stock exists but is locked: wait for one bucket like a normal row would.
            bucket = reserveIn(WAITING_PICK, skuId, nodeId, qty);
            if (bucket != null) {
                return bucket;
            }
            // The bucket we waited for was emptied by the buyer before us: try again.
        }
        return -1;
    }

    /** Picks one random bucket with enough stock that is NOT locked by anyone (skips busy rows). */
    private static final String SKIP_LOCKED_PICK = """
            SELECT bucket FROM inventory
             WHERE sku_id = ? AND node_id = ? AND on_hand - reserved - safety_stock >= ?
             ORDER BY random() LIMIT 1
             FOR UPDATE SKIP LOCKED""";

    /** Picks one random bucket with enough stock; the UPDATE then waits for its lock. */
    private static final String WAITING_PICK = """
            SELECT bucket FROM inventory
             WHERE sku_id = ? AND node_id = ? AND on_hand - reserved - safety_stock >= ?
             ORDER BY random() LIMIT 1""";

    /**
     * The conditional UPDATE on the picked bucket. The condition is checked again under the
     * row lock, so even if the pick was stale, a bucket can never go below its safety stock.
     */
    private Integer reserveIn(String pick, String skuId, String nodeId, int qty) {
        // The pick is an uncorrelated scalar subquery: Postgres runs it exactly ONCE (an "InitPlan").
        // (As a joined subquery, random() could be re-evaluated per row and match several buckets.)
        List<Integer> done = jdbc.queryForList("""
                UPDATE inventory
                   SET reserved = reserved + ?
                 WHERE sku_id = ? AND node_id = ?
                   AND bucket = (%s)
                   AND on_hand - reserved - safety_stock >= ?
                RETURNING bucket
                """.formatted(pick), Integer.class, qty, skuId, nodeId, skuId, nodeId, qty, qty);
        return done.isEmpty() ? null : done.get(0);
    }

    private boolean hasBucketWith(String skuId, String nodeId, int qty) {
        return !jdbc.queryForList("""
                SELECT 1 FROM inventory
                 WHERE sku_id = ? AND node_id = ? AND on_hand - reserved - safety_stock >= ?
                 LIMIT 1""", Integer.class, skuId, nodeId, qty).isEmpty();
    }

    /**
     * Give held units back (hold expired, cancelled, or payment declined).
     * The reserved >= qty guard means a bug can never push reserved below 0.
     */
    public void release(String skuId, String nodeId, int bucket, int qty) {
        int rowsChanged = jdbc.update("""
                UPDATE inventory
                   SET reserved = reserved - ?
                 WHERE sku_id   = ?
                   AND node_id  = ?
                   AND bucket   = ?
                   AND reserved >= ?
                """, qty, skuId, nodeId, bucket, qty);
        if (rowsChanged != 1) {
            throw new IllegalStateException(
                    "Release failed for " + skuId + "@" + nodeId + " qty=" + qty
                    + ": row missing or less reserved than expected");
        }
    }

    /**
     * The sale is final (order confirmed): the held units leave the building.
     * on_hand and reserved both drop by qty, so "available" does not change,
     * and the CHECK constraint still holds.
     */
    public void commitSale(String skuId, String nodeId, int bucket, int qty) {
        int rowsChanged = jdbc.update("""
                UPDATE inventory
                   SET on_hand  = on_hand  - ?,
                       reserved = reserved - ?
                 WHERE sku_id   = ?
                   AND node_id  = ?
                   AND bucket   = ?
                   AND reserved >= ?
                """, qty, qty, skuId, nodeId, bucket, qty);
        if (rowsChanged != 1) {
            throw new IllegalStateException("Commit sale failed for " + skuId + "@" + nodeId + " qty=" + qty);
        }
    }

    /**
     * Read-only snapshot for the allocator: where each SKU can be sold online
     * right now, with node coordinates. No locks are taken here.
     */
    public List<NodeStock> findSellableStock(Collection<String> skuIds) {
        String placeholders = String.join(",", Collections.nCopies(skuIds.size(), "?"));
        return jdbc.query("""
                SELECT i.sku_id, i.node_id, n.lat, n.lon,
                       SUM(i.on_hand - i.reserved - i.safety_stock) AS available
                  FROM inventory i
                  JOIN nodes n ON n.id = i.node_id
                 WHERE i.sku_id IN (%s)
                 GROUP BY i.sku_id, i.node_id, n.lat, n.lon
                HAVING SUM(i.on_hand - i.reserved - i.safety_stock) > 0
                """.formatted(placeholders),
                (rs, rowNum) -> new NodeStock(
                        rs.getString("sku_id"),
                        rs.getString("node_id"),
                        rs.getDouble("lat"),
                        rs.getDouble("lon"),
                        rs.getInt("available")),
                skuIds.toArray());
    }
}
