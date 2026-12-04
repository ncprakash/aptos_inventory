package com.prakash.inventory.api;

import com.prakash.inventory.checkout.CheckoutService;
import com.prakash.inventory.idempotency.IdempotencyService;
import com.prakash.inventory.idempotency.IdempotencyService.StoredResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/checkout")
public class CheckoutController {

    private final CheckoutService service;
    private final IdempotencyService idempotency;

    public CheckoutController(CheckoutService service, IdempotencyService idempotency) {
        this.service = service;
        this.idempotency = idempotency;
    }

    @PostMapping
    public ResponseEntity<String> checkout(
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 100) String idempotencyKey,
            @Valid @RequestBody CheckoutRequest request) {

        StoredResponse response = idempotency.execute(
                idempotencyKey,
                "POST /checkout",
                request,
                () -> service.checkout(request.reservationId()),
                false); // the saga commits step by step; never hold a DB tx during the payment call

        return ResponseEntity.status(response.status())
                .contentType(MediaType.APPLICATION_JSON)
                .body(response.body());
    }

    /** Poll a checkout, e.g. after a 202 PAYMENT_UNKNOWN. */
    @GetMapping("/{checkoutId}")
    public ResponseEntity<CheckoutResponse> get(@PathVariable UUID checkoutId) {
        return service.find(checkoutId)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }
}
