package com.prakash.inventory.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.util.List;

/**
 * JSON body of POST /reservations.
 * Example:
 * { "shipLat": 12.97, "shipLon": 77.59,
 *   "lines": [ {"skuId": "SKU-SHOE", "qty": 2} ] }
 *
 * Wrapper types (Double, Integer) on purpose: a missing field stays null,
 * so @NotNull can reject it. A primitive would silently become 0.
 */
public record ReserveRequest(

        @NotNull @DecimalMin("-90") @DecimalMax("90")
        Double shipLat,

        @NotNull @DecimalMin("-180") @DecimalMax("180")
        Double shipLon,

        @NotEmpty
        List<@Valid Line> lines
) {

    /** One cart line: which product and how many. */
    public record Line(

            @NotBlank
            String skuId,

            @NotNull @Positive
            Integer qty
    ) {}
}
