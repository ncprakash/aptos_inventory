package com.prakash.inventory.idempotency;

import com.prakash.inventory.common.ApiException;

/** Same Idempotency-Key sent with a different body or endpoint: a client bug (422). */
public class IdempotencyKeyReusedException extends ApiException {
    public IdempotencyKeyReusedException(String message) {
        super(422, "IDEMPOTENCY_KEY_REUSED", message);
    }
}
