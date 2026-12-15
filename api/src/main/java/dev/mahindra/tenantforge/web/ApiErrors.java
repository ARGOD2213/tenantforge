package dev.mahindra.tenantforge.web;

import java.util.Map;
import java.util.StringJoiner;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

/** Consistent {@code {"error", "detail"}} bodies for API errors. */
@RestControllerAdvice
class ApiErrors {

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> status(ResponseStatusException e) {
        HttpStatus status = HttpStatus.valueOf(e.getStatusCode().value());
        return ResponseEntity.status(status).body(Map.of(
                "error", status.name().toLowerCase(),
                "detail", reasonOrDefault(e, status)));
    }

    private static String reasonOrDefault(ResponseStatusException e, HttpStatus status) {
        if (e.getReason() == null) {
            return status.getReasonPhrase();
        }
        return e.getReason();
    }

    /**
     * Postgres unreachable, or the transaction could not even start: a temporary condition, so the client is told to
     * retry (503 + Retry-After) instead of getting a 500 that looks like a bug.
     */
    @ExceptionHandler({DataAccessResourceFailureException.class, TransientDataAccessException.class,
            CannotCreateTransactionException.class})
    ResponseEntity<Map<String, String>> storeUnavailable(RuntimeException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", "2")
                .body(Map.of("error", "store_unavailable", "detail", "A backing store is unreachable, try again shortly"));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<Map<String, String>> invalid(MethodArgumentNotValidException e) {
        StringJoiner problems = new StringJoiner("; ");
        for (FieldError error : e.getBindingResult().getFieldErrors()) {
            problems.add(error.getField() + " " + error.getDefaultMessage());
        }
        String detail = problems.length() == 0 ? "Invalid request" : problems.toString();
        return ResponseEntity.badRequest().body(Map.of("error", "validation_failed", "detail", detail));
    }
}
