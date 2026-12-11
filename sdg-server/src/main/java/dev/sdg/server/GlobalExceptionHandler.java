package dev.sdg.server;

import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.server.storage.OptimisticLockException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.NoSuchElementException;

/**
 * Centralized REST exception handler that ensures clean, structured JSON error responses while
 * redacting any JDBC credentials/secrets and suppressing internal JVM stack traces from HTTP clients.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    public record ErrorResponse(
            Instant timestamp,
            int status,
            String error,
            String message,
            Integer currentVersion,
            Integer expectedVersion
    ) {
        public ErrorResponse(Instant timestamp, int status, String error, String message) {
            this(timestamp, status, error, message, null, null);
        }
    }

    @ExceptionHandler(OptimisticLockException.class)
    public ResponseEntity<ErrorResponse> handleConflict(OptimisticLockException ex) {
        log.warn("Optimistic lock conflict: {}", ex.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new ErrorResponse(
                        Instant.now(), 409, "Conflict", ex.getMessage(),
                        ex.currentVersion(), ex.expectedVersion()
                ));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ErrorResponse> handleResponseStatus(ResponseStatusException ex) {
        int code = ex.getStatusCode().value();
        String safeMsg = JdbcSecurityValidator.sanitizeErrorMessage(
                ex.getReason() != null ? ex.getReason() : ex.getMessage());
        return ResponseEntity.status(ex.getStatusCode())
                .body(new ErrorResponse(Instant.now(), code, ex.getStatusCode().toString(), safeMsg));
    }

    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<ErrorResponse> handleSecurity(SecurityException ex) {
        String safeMsg = JdbcSecurityValidator.sanitizeErrorMessage(ex.getMessage());
        log.warn("Security guardrail rejected request: {}", safeMsg);
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(new ErrorResponse(Instant.now(), 403, "Forbidden", safeMsg));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ErrorResponse> handleBadRequest(IllegalArgumentException ex) {
        String safeMsg = JdbcSecurityValidator.sanitizeErrorMessage(ex.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new ErrorResponse(Instant.now(), 400, "Bad Request", safeMsg));
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<ErrorResponse> handleNotFound(NoSuchElementException ex) {
        String safeMsg = JdbcSecurityValidator.sanitizeErrorMessage(ex.getMessage());
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new ErrorResponse(Instant.now(), 404, "Not Found", safeMsg));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleGeneric(Exception ex) {
        String safeMsg = JdbcSecurityValidator.sanitizeErrorMessage(ex.getMessage());
        log.error("Unhandled server error: {}", safeMsg);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new ErrorResponse(Instant.now(), 500, "Internal Server Error", safeMsg));
    }
}
