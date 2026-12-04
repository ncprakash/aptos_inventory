package com.prakash.inventory.allocation;

/** One decision of the allocator: take qty of skuId from nodeId. */
public record PlannedLine(String skuId, String nodeId, int qty) {}
