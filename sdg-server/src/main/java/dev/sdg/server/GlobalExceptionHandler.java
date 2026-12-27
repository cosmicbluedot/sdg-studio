package dev.sdg.server;

import dev.sdg.core.safety.ProductionGuard;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.server.jobs.QuotaExceededException;
import dev.sdg.server.storage.OptimisticLockException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Single centralized REST exception handler returning RFC 9457 {@link ProblemDetail} payloads
 * ({@code application/problem+json}). Redacts JDBC credentials/secrets and suppresses raw JVM
 * stack traces while retaining {@code error} and {@code message} properties for backward compatibility.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(OptimisticLockException.class)
    public ResponseEntity<ProblemDetail> handleConflict(OptimisticLockException ex, HttpServletRequest request) {
        String safeMsg = JdbcSecurityValidator.sanitizeErrorMessage(ex.getMessage());
        log.warn("Optimistic lock conflict: {}", safeMsg);
        ProblemDetail pd = problem(HttpStatus.CONFLICT, "optimistic_lock_conflict", "Conflict", safeMsg, request);
        pd.setProperty("currentVersion", ex.currentVersion());
        pd.setProperty("expectedVersion", ex.expectedVersion());
        return respond(HttpStatus.CONFLICT, pd);
    }

    @ExceptionHandler(QuotaExceededException.class)
    public ResponseEntity<ProblemDetail> handleQuotaExceeded(QuotaExceededException ex, HttpServletRequest request) {
        String safeMsg = JdbcSecurityValidator.sanitizeErrorMessage(ex.getMessage());
        log.warn("Run concurrency quota exceeded: {}", safeMsg);
        ProblemDetail pd = problem(HttpStatus.TOO_MANY_REQUESTS, "quota_exceeded", "Too Many Requests", safeMsg, request);
        pd.setProperty("scope", ex.scope());
        pd.setProperty("active", ex.active());
        pd.setProperty("limit", ex.limit());
        if (ex.projectName() != null) {
            pd.setProperty("project", ex.projectName());
        }
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(ex.retryAfterSeconds()))
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(pd);
    }

    @ExceptionHandler(ProductionGuard.ProductionSafetyException.class)
    public ResponseEntity<ProblemDetail> handleProductionSafety(
            ProductionGuard.ProductionSafetyException ex,
            HttpServletRequest request
    ) {
        String safeMsg = JdbcSecurityValidator.sanitizeErrorMessage(ex.getMessage());
        log.warn("Production safety guard rejected request: {}", safeMsg);
        return respond(HttpStatus.FORBIDDEN,
                problem(HttpStatus.FORBIDDEN, "production_safety_blocked", "Forbidden", safeMsg, request));
    }

    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<ProblemDetail> handleSecurity(SecurityException ex, HttpServletRequest request) {
        String safeMsg = JdbcSecurityValidator.sanitizeErrorMessage(ex.getMessage());
        log.warn("Security guardrail rejected request: {}", safeMsg);
        return respond(HttpStatus.FORBIDDEN,
                problem(HttpStatus.FORBIDDEN, "forbidden", "Forbidden", safeMsg, request));
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ProblemDetail> handleAccessDenied(AccessDeniedException ex, HttpServletRequest request) {
        String safeMsg = JdbcSecurityValidator.sanitizeErrorMessage(
                ex.getMessage() != null ? ex.getMessage() : "Access denied");
        return respond(HttpStatus.FORBIDDEN,
                problem(HttpStatus.FORBIDDEN, "access_denied", "Forbidden", safeMsg, request));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> handleMethodArgumentNotValid(
            MethodArgumentNotValidException ex,
            HttpServletRequest request
    ) {
        List<Map<String, Object>> fieldErrors = ex.getBindingResult().getFieldErrors().stream()
                .map(fe -> fieldErrorEntry(fe.getField(), fe.getDefaultMessage(), fe.getRejectedValue()))
                .toList();
        String summary = fieldErrors.isEmpty()
                ? "Request validation failed"
                : fieldErrors.size() + " validation error(s): " + fieldErrors.getFirst().get("field")
                        + " " + fieldErrors.getFirst().get("message");
        HttpStatusCode status = HttpStatusCode.valueOf(422);
        ProblemDetail pd = problem(status, "validation_error", "Unprocessable Entity", summary, request);
        pd.setProperty("fieldErrors", fieldErrors);
        return respond(status, pd);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ProblemDetail> handleConstraintViolation(
            ConstraintViolationException ex,
            HttpServletRequest request
    ) {
        List<Map<String, Object>> fieldErrors = ex.getConstraintViolations().stream()
                .map(cv -> fieldErrorEntry(cv.getPropertyPath().toString(), cv.getMessage(), cv.getInvalidValue()))
                .toList();
        String summary = fieldErrors.isEmpty()
                ? "Constraint validation failed"
                : fieldErrors.size() + " validation error(s): " + fieldErrors.getFirst().get("field")
                        + " " + fieldErrors.getFirst().get("message");
        HttpStatusCode status = HttpStatusCode.valueOf(422);
        ProblemDetail pd = problem(status, "validation_error", "Unprocessable Entity", summary, request);
        pd.setProperty("fieldErrors", fieldErrors);
        return respond(status, pd);
    }

    private static Map<String, Object> fieldErrorEntry(String field, String message, Object rejected) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("field", field != null ? field : "");
        entry.put("message", message != null ? message : "is invalid");
        String lower = field != null ? field.toLowerCase(Locale.ROOT) : "";
        boolean sensitive = lower.contains("password") || lower.contains("secret") || lower.contains("token") || lower.contains("key");
        if (rejected == null) {
            entry.put("rejectedValue", null);
        } else if (sensitive) {
            entry.put("rejectedValue", "***");
        } else {
            String str = JdbcSecurityValidator.sanitizeErrorMessage(String.valueOf(rejected));
            entry.put("rejectedValue", str.length() > 160 ? str.substring(0, 160) + "..." : str);
        }
        return entry;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ProblemDetail> handleBadRequest(IllegalArgumentException ex, HttpServletRequest request) {
        String safeMsg = JdbcSecurityValidator.sanitizeErrorMessage(ex.getMessage());
        return respond(HttpStatus.BAD_REQUEST,
                problem(HttpStatus.BAD_REQUEST, "bad_request", "Bad Request", safeMsg, request));
    }

    @ExceptionHandler(UnsupportedOperationException.class)
    public ResponseEntity<ProblemDetail> handleUnsupported(UnsupportedOperationException ex, HttpServletRequest request) {
        String safeMsg = JdbcSecurityValidator.sanitizeErrorMessage(ex.getMessage());
        return respond(HttpStatus.BAD_REQUEST,
                problem(HttpStatus.BAD_REQUEST, "unsupported_operation", "Bad Request", safeMsg, request));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ProblemDetail> handleUnreadable(HttpMessageNotReadableException ex, HttpServletRequest request) {
        Throwable cause = ex.getMostSpecificCause();
        String raw = cause != null && cause.getMessage() != null ? cause.getMessage() : "Malformed JSON request body";
        String safeMsg = JdbcSecurityValidator.sanitizeErrorMessage(raw);
        return respond(HttpStatus.BAD_REQUEST,
                problem(HttpStatus.BAD_REQUEST, "invalid_request_body", "Bad Request", safeMsg, request));
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<ProblemDetail> handleNotFound(NoSuchElementException ex, HttpServletRequest request) {
        String safeMsg = JdbcSecurityValidator.sanitizeErrorMessage(
                ex.getMessage() != null ? ex.getMessage() : "Resource not found");
        return respond(HttpStatus.NOT_FOUND,
                problem(HttpStatus.NOT_FOUND, "not_found", "Not Found", safeMsg, request));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ProblemDetail> handleResponseStatus(ResponseStatusException ex, HttpServletRequest request) {
        HttpStatusCode status = ex.getStatusCode();
        String title = resolveTitle(status);
        String code = codeForStatus(status);
        String raw = ex.getReason() != null ? ex.getReason() : title;
        String safeMsg = JdbcSecurityValidator.sanitizeErrorMessage(raw);
        return respond(status, problem(status, code, title, safeMsg, request));
    }

    @ExceptionHandler(ErrorResponseException.class)
    public ResponseEntity<ProblemDetail> handleErrorResponse(ErrorResponseException ex, HttpServletRequest request) {
        HttpStatusCode status = ex.getStatusCode();
        String title = resolveTitle(status);
        String code = codeForStatus(status);
        ProblemDetail body = ex.getBody();
        String raw = (body != null && body.getDetail() != null) ? body.getDetail() : ex.getMessage();
        String safeMsg = JdbcSecurityValidator.sanitizeErrorMessage(raw != null ? raw : title);
        return respond(status, problem(status, code, title, safeMsg, request));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleGeneric(Exception ex, HttpServletRequest request) {
        if (ex instanceof ErrorResponse errResp) {
            HttpStatusCode status = errResp.getStatusCode();
            String title = resolveTitle(status);
            String code = codeForStatus(status);
            ProblemDetail body = errResp.getBody();
            String raw = (body != null && body.getDetail() != null) ? body.getDetail() : ex.getMessage();
            String safeMsg = JdbcSecurityValidator.sanitizeErrorMessage(raw != null ? raw : title);
            return ResponseEntity.status(status)
                    .headers(errResp.getHeaders())
                    .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                    .body(problem(status, code, title, safeMsg, request));
        }
        String safeMsg = JdbcSecurityValidator.sanitizeErrorMessage(
                ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
        log.error("Unhandled server error ({}): {}", ex.getClass().getSimpleName(), safeMsg);
        return respond(HttpStatus.INTERNAL_SERVER_ERROR,
                problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal_error", "Internal Server Error", safeMsg, request));
    }

    public static ProblemDetail problem(
            HttpStatusCode status,
            String code,
            String title,
            String detail,
            HttpServletRequest request
    ) {
        String safeDetail = detail != null ? detail : title;
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, safeDetail);
        pd.setType(URI.create("urn:sdg:error:" + code));
        pd.setTitle(title);
        if (request != null && request.getRequestURI() != null && !request.getRequestURI().isBlank()) {
            try {
                pd.setInstance(URI.create(request.getRequestURI()));
            } catch (IllegalArgumentException ignored) {
                // Ignore non-URI request paths
            }
        }
        String reqId = MDC.get(RequestIdFilter.MDC_KEY);
        if (reqId == null && request != null && request.getAttribute(RequestIdFilter.REQUEST_ID_ATTR) instanceof String attr) {
            reqId = attr;
        }
        pd.setProperty("code", code);
        pd.setProperty("error", title);
        pd.setProperty("message", safeDetail);
        pd.setProperty("timestamp", Instant.now().toString());
        if (reqId != null && !reqId.isBlank()) {
            pd.setProperty("requestId", reqId);
        }
        return pd;
    }

    public static ResponseEntity<ProblemDetail> respond(HttpStatusCode status, ProblemDetail pd) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(pd);
    }

    private static String resolveTitle(HttpStatusCode status) {
        HttpStatus resolved = HttpStatus.resolve(status.value());
        return resolved != null ? resolved.getReasonPhrase() : "HTTP " + status.value();
    }

    private static String codeForStatus(HttpStatusCode status) {
        HttpStatus resolved = HttpStatus.resolve(status.value());
        return resolved != null ? resolved.name().toLowerCase(Locale.ROOT) : "http_" + status.value();
    }
}
