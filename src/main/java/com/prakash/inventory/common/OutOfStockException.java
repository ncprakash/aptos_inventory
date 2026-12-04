package com.prakash.inventory.common;

/** A cart cannot be fully reserved: 409 OUT_OF_STOCK (the code the statement asks for). */
public class OutOfStockException extends ApiException {
    public OutOfStockException(String message) {
        super(409, "OUT_OF_STOCK", message);
    }
}
