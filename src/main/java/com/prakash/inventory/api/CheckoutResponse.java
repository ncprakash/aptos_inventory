package com.prakash.inventory.api;

import java.util.List;
import java.util.UUID;

/**
 * Result of a checkout. status is the order state:
 * CONFIRMED (201), PAYMENT_DECLINED (402), PAYMENT_UNKNOWN / PAYMENT_PENDING (202), FAILED (409).
 * orderId and shipments are only filled when CONFIRMED.
 */
public record CheckoutResponse(
        UUID checkoutId,
        UUID reservationId,
        String status,
        long amountCents,
        UUID orderId,
        List<Shipment> shipments,
        String message
) {
    /** One parcel: everything that ships from one node. */
    public record Shipment(String nodeId, List<Line> lines) {}

    public record Line(String skuId, int qty) {}
}
