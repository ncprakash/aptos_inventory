package com.prakash.inventory.idempotency;

/** The first call with this key is still running after we waited: 409, retry later. */
public class RequestInProgressException extends RuntimeException {
    public RequestInProgressException(String message) {
        super(message);
    }
}
