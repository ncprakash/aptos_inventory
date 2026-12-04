package com.prakash.inventory.allocation;

/**
 * A snapshot of how much of one SKU one node can sell online right now.
 * available = on_hand - reserved - safety_stock (computed in SQL).
 */
public record NodeStock(String skuId, String nodeId, double lat, double lon, int available) {}
