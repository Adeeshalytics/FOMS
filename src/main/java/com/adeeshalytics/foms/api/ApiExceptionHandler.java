package com.adeeshalytics.foms.api;

import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.*;
import com.adeeshalytics.foms.service.ResourceNotFoundException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@RestControllerAdvice
class ApiExceptionHandler {
    /** Unique constraints a client can hit by losing a race. Messages match the checks that catch the same conflict without a race. */
    private static final Map<String, String> CONFLICTS = Map.of(
            "uk_orders_client_order", "client order ID was previously used with different details",
            "instruments_symbol_key", "instrument symbol already exists");

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ApiError> validation(MethodArgumentNotValidException exception) {
        var fields = new LinkedHashMap<String, String>();
        exception.getBindingResult().getFieldErrors().forEach(error -> fields.put(error.getField(), error.getDefaultMessage()));
        return response(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Request validation failed", fields);
    }
    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<ApiError> badRequest(IllegalArgumentException exception) { return response(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", exception.getMessage(), Map.of()); }
    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<ApiError> conflict(IllegalStateException exception) { return response(HttpStatus.CONFLICT, "INVALID_STATE", exception.getMessage(), Map.of()); }
    @ExceptionHandler(ResourceNotFoundException.class)
    ResponseEntity<ApiError> notFound(ResourceNotFoundException exception) { return response(HttpStatus.NOT_FOUND, "NOT_FOUND", exception.getMessage(), Map.of()); }
    /** Any other integrity error is a bug, so it is rethrown and stays a logged 500. */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<ApiError> integrity(DataIntegrityViolationException exception) {
        String message = exception.getCause() instanceof ConstraintViolationException violation && violation.getConstraintName() != null
                ? CONFLICTS.get(violation.getConstraintName()) : null;
        if (message == null) throw exception;
        return response(HttpStatus.CONFLICT, "INVALID_STATE", message, Map.of());
    }
    @ExceptionHandler(OptimisticLockingFailureException.class)
    ResponseEntity<ApiError> concurrentModification(OptimisticLockingFailureException exception) {
        return response(HttpStatus.CONFLICT, "CONCURRENT_MODIFICATION", "the resource was changed by another request; reload it and try again", Map.of());
    }
    /** Lock timeout or deadlock: the transaction rolled back, so the same request can safely be sent again. */
    @ExceptionHandler(PessimisticLockingFailureException.class)
    ResponseEntity<ApiError> busy(PessimisticLockingFailureException exception) {
        var busy = response(HttpStatus.SERVICE_UNAVAILABLE, "BUSY", "the instrument is busy; try again", Map.of());
        return ResponseEntity.status(busy.getStatusCode()).header(HttpHeaders.RETRY_AFTER, "1").body(busy.getBody());
    }
    private ResponseEntity<ApiError> response(HttpStatus status, String code, String message, java.util.Map<String, String> fields) {
        return ResponseEntity.status(status).body(new ApiError(Instant.now(), status.value(), code, message, fields));
    }
}
