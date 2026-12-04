package com.prakash.inventory.idempotency;

/** Same Idempotency-Key sent with a different body or endpoint: a client bug (422). */
public class IdempotencyKeyReusedException extends RuntimeException {
    public IdempotencyKeyReusedException(String message) {
        super(message);
    }
}
