package com.prakash.inventory.common;

/**
 * A business error that has a clear HTTP answer, e.g. 409 OUT_OF_STOCK.
 * One handler turns every ApiException into {"error": code, "message": ...}.
 * Being a RuntimeException, it also rolls back any @Transactional work.
 */
public class ApiException extends RuntimeException {

    private final int status;
    private final String code;

    public ApiException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }
}
