package com.prakash.inventory.api;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Read-only view of stock, so a human (or a test) can watch
 * available / reserved move as holds are created, expire or are sold.
 */
@RestController
public class InventoryController {

    public record StockRow(String skuId, String nodeId, int onHand, int reserved,
                           int safetyStock, int available) {}

    private final JdbcTemplate jdbc;

    public InventoryController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/inventory")
    public List<StockRow> list(@RequestParam(required = false) String skuId) {
        String sql = """
                SELECT sku_id, node_id, on_hand, reserved, safety_stock,
                       on_hand - reserved - safety_stock AS available
                FROM inventory
                WHERE (?::text IS NULL OR sku_id = ?)
                ORDER BY sku_id, node_id
                """;
        return jdbc.query(sql, (rs, i) -> new StockRow(
                rs.getString("sku_id"), rs.getString("node_id"),
                rs.getInt("on_hand"), rs.getInt("reserved"),
                rs.getInt("safety_stock"), rs.getInt("available")), skuId, skuId);
    }
}
