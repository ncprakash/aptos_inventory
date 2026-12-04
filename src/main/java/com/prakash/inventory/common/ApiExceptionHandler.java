package com.prakash.inventory.common;

import com.prakash.inventory.idempotency.IdempotencyKeyReusedException;
import com.prakash.inventory.idempotency.RequestInProgressException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;

import java.util.Map;

/**
 * Turns exceptions into clean JSON error responses, in ONE place,
 * so controllers and services never deal with HTTP status codes for errors.
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    /** Not enough stock: 409 Conflict with the code the problem statement asks for. */
    @ExceptionHandler(OutOfStockException.class)
    public ResponseEntity<Map<String, String>> outOfStock(OutOfStockException e) {
        return error(HttpStatus.CONFLICT, "OUT_OF_STOCK", e.getMessage());
    }

    /** @Valid failed on the body (e.g. qty = 0, missing shipLat): 400. */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> invalidBody(MethodArgumentNotValidException e) {
        String details = e.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + " " + f.getDefaultMessage())
                .reduce((a, b) -> a + "; " + b)
                .orElse("invalid request");
        return error(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", details);
    }

    /** A constraint on a header/parameter failed (e.g. blank Idempotency-Key): 400. */
    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<Map<String, String>> invalidParameter(HandlerMethodValidationException e) {
        return error(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "invalid header or parameter");
    }

    /** Every write must carry an Idempotency-Key header. */
    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<Map<String, String>> missingHeader(MissingRequestHeaderException e) {
        return error(HttpStatus.BAD_REQUEST, "MISSING_HEADER", e.getHeaderName() + " header is required");
    }

    /** Same key, different request: the client made a mistake. */
    @ExceptionHandler(IdempotencyKeyReusedException.class)
    public ResponseEntity<Map<String, String>> keyReused(IdempotencyKeyReusedException e) {
        return error(HttpStatus.UNPROCESSABLE_CONTENT, "IDEMPOTENCY_KEY_REUSED", e.getMessage());
    }

    /** First call still running after we waited: ask the client to retry. */
    @ExceptionHandler(RequestInProgressException.class)
    public ResponseEntity<Map<String, String>> inProgress(RequestInProgressException e) {
        return error(HttpStatus.CONFLICT, "REQUEST_IN_PROGRESS", e.getMessage());
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(Map.of("error", code, "message", message));
    }
}
