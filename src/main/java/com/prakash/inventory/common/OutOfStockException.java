package com.prakash.inventory.common;

/**
 * Thrown when a cart cannot be fully reserved.
 * It is unchecked (RuntimeException), so inside a @Transactional method it
 * makes Spring ROLL BACK everything done so far in that transaction.
 */
public class OutOfStockException extends RuntimeException {
    public OutOfStockException(String message) {
        super(message);
    }
}
