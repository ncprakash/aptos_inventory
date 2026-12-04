package com.prakash.inventory.api;

import jakarta.validation.constraints.NotNull;

import java.util.UUID;

/** JSON body of POST /checkout: which hold to turn into an order. */
public record CheckoutRequest(@NotNull UUID reservationId) {}
