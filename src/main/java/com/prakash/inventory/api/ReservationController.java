package com.prakash.inventory.api;

import com.prakash.inventory.idempotency.IdempotencyService;
import com.prakash.inventory.idempotency.IdempotencyService.ActionResult;
import com.prakash.inventory.idempotency.IdempotencyService.StoredResponse;
import com.prakash.inventory.reservation.ReservationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** HTTP in, HTTP out. Every write goes through IdempotencyService. */
@RestController
@RequestMapping("/reservations")
public class ReservationController {

    private final ReservationService service;
    private final IdempotencyService idempotency;

    public ReservationController(ReservationService service, IdempotencyService idempotency) {
        this.service = service;
        this.idempotency = idempotency;
    }

    @PostMapping
    public ResponseEntity<String> reserve(
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 100) String idempotencyKey,
            @Valid @RequestBody ReserveRequest request) {

        StoredResponse response = idempotency.execute(
                idempotencyKey,
                "POST /reservations",
                request,
                () -> new ActionResult(201, service.reserve(request)),
                true); // reserve + saved response in one transaction

        // Fresh or replayed, the client gets exactly the stored status + JSON.
        return ResponseEntity.status(response.status())
                .contentType(MediaType.APPLICATION_JSON)
                .body(response.body());
    }
}
