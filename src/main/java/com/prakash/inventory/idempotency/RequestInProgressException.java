package com.prakash.inventory.idempotency;

import com.prakash.inventory.common.ApiException;

/** The first call with this key is still running after we waited: 409, retry later. */
public class RequestInProgressException extends ApiException {
    public RequestInProgressException(String message) {
        super(409, "REQUEST_IN_PROGRESS", message);
    }
}
