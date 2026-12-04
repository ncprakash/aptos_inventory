package com.prakash.inventory.api;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * JSON returned by POST /reservations (201 Created).
 * Tells the client the hold id, when it expires, and where each item is held.
 */
public record ReserveResponse(
        UUID reservationId,
        String status,
        OffsetDateTime expiresAt,
        List<Line> lines
) {
    public record Line(String skuId, String nodeId, int qty) {}
}
