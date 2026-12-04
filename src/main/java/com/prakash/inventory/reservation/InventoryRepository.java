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
 */
@Repository
public class InventoryRepository {

    private final JdbcTemplate jdbc;

    public InventoryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Try to hold qty units of skuId at nodeId.
     *
     * @return true if reserved; false if not enough available stock
     *         (someone else got there first, or there never was enough).
     */
    public boolean tryReserve(String skuId, String nodeId, int qty) {
        int rowsChanged = jdbc.update("""
                UPDATE inventory
                   SET reserved = reserved + ?
                 WHERE sku_id  = ?
                   AND node_id = ?
                   AND on_hand - reserved - safety_stock >= ?
                """, qty, skuId, nodeId, qty);
        return rowsChanged == 1;
    }

    /**
     * Give held units back (hold expired, cancelled, or payment declined).
     * The reserved >= qty guard means a bug can never push reserved below 0.
     */
    public void release(String skuId, String nodeId, int qty) {
        int rowsChanged = jdbc.update("""
                UPDATE inventory
                   SET reserved = reserved - ?
                 WHERE sku_id   = ?
                   AND node_id  = ?
                   AND reserved >= ?
                """, qty, skuId, nodeId, qty);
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
    public void commitSale(String skuId, String nodeId, int qty) {
        int rowsChanged = jdbc.update("""
                UPDATE inventory
                   SET on_hand  = on_hand  - ?,
                       reserved = reserved - ?
                 WHERE sku_id   = ?
                   AND node_id  = ?
                   AND reserved >= ?
                """, qty, qty, skuId, nodeId, qty);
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
                       i.on_hand - i.reserved - i.safety_stock AS available
                  FROM inventory i
                  JOIN nodes n ON n.id = i.node_id
                 WHERE i.sku_id IN (%s)
                   AND i.on_hand - i.reserved - i.safety_stock > 0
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
