package com.prakash.inventory.checkout;

import com.prakash.inventory.api.CheckoutResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** SQL for orders, shipments and shipment_lines. */
@Repository
public class OrderRepository {

    private final JdbcTemplate jdbc;

    public OrderRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public UUID insertOrder(UUID checkoutId) {
        return jdbc.queryForObject("INSERT INTO orders (checkout_id) VALUES (?) RETURNING id",
                UUID.class, checkoutId);
    }

    public UUID insertShipment(UUID orderId, String nodeId) {
        return jdbc.queryForObject("INSERT INTO shipments (order_id, node_id) VALUES (?, ?) RETURNING id",
                UUID.class, orderId, nodeId);
    }

    public void insertShipmentLine(UUID shipmentId, String skuId, int qty) {
        jdbc.update("INSERT INTO shipment_lines (shipment_id, sku_id, qty) VALUES (?, ?, ?)",
                shipmentId, skuId, qty);
    }

    /** The order id of a checkout, if it has one. */
    public Optional<UUID> findOrderId(UUID checkoutId) {
        return jdbc.query("SELECT id FROM orders WHERE checkout_id = ?",
                (rs, n) -> rs.getObject("id", UUID.class), checkoutId).stream().findFirst();
    }

    /** Shipments of an order, each with its lines, sorted by node then sku. */
    public List<CheckoutResponse.Shipment> findShipments(UUID orderId) {
        Map<String, List<CheckoutResponse.Line>> byNode = new LinkedHashMap<>();
        jdbc.query("""
                SELECT s.node_id, l.sku_id, l.qty
                  FROM shipments s
                  JOIN shipment_lines l ON l.shipment_id = s.id
                 WHERE s.order_id = ?
                 ORDER BY s.node_id, l.sku_id
                """,
                rs -> {
                    byNode.computeIfAbsent(rs.getString("node_id"), k -> new ArrayList<>())
                          .add(new CheckoutResponse.Line(rs.getString("sku_id"), rs.getInt("qty")));
                },
                orderId);
        List<CheckoutResponse.Shipment> shipments = new ArrayList<>();
        byNode.forEach((node, lines) -> shipments.add(new CheckoutResponse.Shipment(node, lines)));
        return shipments;
    }
}
