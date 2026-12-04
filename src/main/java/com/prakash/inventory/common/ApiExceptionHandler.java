package com.prakash.inventory.common;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;

import java.util.Map;

/**
 * Turns exceptions into clean JSON error responses, in ONE place,
 * so controllers and services never build error responses themselves.
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    /** All business errors: OUT_OF_STOCK, RESERVATION_NOT_ACTIVE, IDEMPOTENCY_KEY_REUSED, ... */
    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, String>> business(ApiException e) {
        return ResponseEntity.status(e.status()).body(body(e.code(), e.getMessage()));
    }

    /** @Valid failed on the body (e.g. qty = 0, missing shipLat): 400. */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> invalidBody(MethodArgumentNotValidException e) {
        String details = e.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + " " + f.getDefaultMessage())
                .reduce((a, b) -> a + "; " + b)
                .orElse("invalid request");
        return ResponseEntity.badRequest().body(body("VALIDATION_FAILED", details));
    }

    /** Body is not valid JSON, or has a wrong type (e.g. "abc" for a UUID): 400. */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, String>> unreadable(HttpMessageNotReadableException e) {
        return ResponseEntity.badRequest().body(body("VALIDATION_FAILED", "malformed JSON body"));
    }

    /** A constraint on a header/parameter failed (e.g. blank Idempotency-Key): 400. */
    @ExceptionHandler(HandlerMethodValidationException.class)
    public ResponseEntity<Map<String, String>> invalidParameter(HandlerMethodValidationException e) {
        return ResponseEntity.badRequest().body(body("VALIDATION_FAILED", "invalid header or parameter"));
    }

    /** Every write must carry an Idempotency-Key header. */
    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<Map<String, String>> missingHeader(MissingRequestHeaderException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(body("MISSING_HEADER", e.getHeaderName() + " header is required"));
    }

    public static Map<String, String> body(String code, String message) {
        return Map.of("error", code, "message", message == null ? "" : message);
    }
}
