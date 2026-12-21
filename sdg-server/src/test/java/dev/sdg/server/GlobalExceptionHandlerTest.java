package dev.sdg.server;

import dev.sdg.core.safety.ProductionGuard;
import dev.sdg.server.storage.OptimisticLockException;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Path;
import jakarta.validation.metadata.ConstraintDescriptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.ErrorResponse;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.server.ResponseStatusException;

import java.lang.reflect.Method;
import java.net.URI;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void mapsDomainConflictSafetySecurityAndAccessDeniedExceptions() {
        MockHttpServletRequest req = new MockHttpServletRequest("PUT", "/api/v1/projects/demo/config");
        MDC.put(RequestIdFilter.MDC_KEY, "req-mdc-1");

        ResponseEntity<ProblemDetail> conflict = handler.handleConflict(
                new OptimisticLockException("demo", 2, 5), req);
        assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(conflict.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(conflict.getBody()).isNotNull();
        assertThat(conflict.getBody().getType()).isEqualTo(URI.create("urn:sdg:error:optimistic_lock_conflict"));
        assertThat(conflict.getBody().getInstance()).isEqualTo(URI.create("/api/v1/projects/demo/config"));
        assertThat(conflict.getBody().getProperties())
                .containsEntry("currentVersion", 5)
                .containsEntry("expectedVersion", 2)
                .containsEntry("requestId", "req-mdc-1");

        ResponseEntity<ProblemDetail> prod = handler.handleProductionSafety(
                new ProductionGuard.ProductionSafetyException("Blocked prod target jdbc:postgresql://u:TopSecret@prod:5432/db"), req);
        assertThat(prod.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(prod.getBody().getProperties()).containsEntry("code", "production_safety_blocked");
        assertThat(prod.getBody().getDetail()).doesNotContain("TopSecret");

        ResponseEntity<ProblemDetail> sec = handler.handleSecurity(
                new SecurityException("Blocked URL jdbc:mysql://u:MyPass@host/db"), req);
        assertThat(sec.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(sec.getBody().getProperties()).containsEntry("code", "forbidden");
        assertThat(sec.getBody().getDetail()).doesNotContain("MyPass");

        ResponseEntity<ProblemDetail> deniedWithMsg = handler.handleAccessDenied(
                new AccessDeniedException("Requires EDITOR role"), req);
        assertThat(deniedWithMsg.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(deniedWithMsg.getBody().getDetail()).contains("Requires EDITOR role");

        ResponseEntity<ProblemDetail> deniedNullMsg = handler.handleAccessDenied(
                new AccessDeniedException(null), req);
        assertThat(deniedNullMsg.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(deniedNullMsg.getBody().getDetail()).isEqualTo("Access denied");
    }

    @Test
    void handlesMethodArgumentNotValidWithSensitiveRedactionTruncationAndEmptyErrors() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/projects");
        Method accept = SampleTarget.class.getDeclaredMethod("accept", String.class);
        MethodParameter param = new MethodParameter(accept, 0);

        // Non-empty field errors covering sensitive fields, null value, long value truncation, null defaultMessage
        BeanPropertyBindingResult br = new BeanPropertyBindingResult(new Object(), "payload");
        String longVal = "x".repeat(200);
        br.addError(new FieldError("payload", "dbPassword", "super-secret", false, null, null, "must not be weak"));
        br.addError(new FieldError("payload", "webhookSecret", "whsec_123", false, null, null, "invalid secret"));
        br.addError(new FieldError("payload", "apiToken", "sdg_pat_xyz", false, null, null, "invalid token"));
        br.addError(new FieldError("payload", "signingKey", "key-abc", false, null, null, "invalid key"));
        br.addError(new FieldError("payload", "description", longVal, false, null, null, "too long"));
        br.addError(new FieldError("payload", "name", null, false, null, null, null));

        ResponseEntity<ProblemDetail> res = handler.handleMethodArgumentNotValid(
                new MethodArgumentNotValidException(param, br), req);
        assertThat(res.getStatusCode().value()).isEqualTo(422);
        assertThat(res.getBody()).isNotNull();
        assertThat(res.getBody().getDetail()).startsWith("6 validation error(s): dbPassword");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> errors = (List<Map<String, Object>>) res.getBody().getProperties().get("fieldErrors");
        assertThat(errors).hasSize(6);
        assertThat(errors.get(0)).containsEntry("rejectedValue", "***");
        assertThat(errors.get(1)).containsEntry("rejectedValue", "***");
        assertThat(errors.get(2)).containsEntry("rejectedValue", "***");
        assertThat(errors.get(3)).containsEntry("rejectedValue", "***");
        assertThat((String) errors.get(4).get("rejectedValue")).hasSize(163).endsWith("...");
        assertThat(errors.get(5)).containsEntry("rejectedValue", null).containsEntry("message", "is invalid");

        // Empty binding result falls back to generic summary
        BeanPropertyBindingResult emptyBr = new BeanPropertyBindingResult(new Object(), "payload");
        ResponseEntity<ProblemDetail> emptyRes = handler.handleMethodArgumentNotValid(
                new MethodArgumentNotValidException(param, emptyBr), req);
        assertThat(emptyRes.getStatusCode().value()).isEqualTo(422);
        assertThat(emptyRes.getBody().getDetail()).isEqualTo("Request validation failed");
    }

    @Test
    void handlesConstraintViolationWithPopulatedAndEmptyViolationSets() {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/projects");

        Set<ConstraintViolation<?>> violations = new LinkedHashSet<>();
        violations.add(new StubViolation("apiKey", "must match pattern", "raw-secret-key"));
        violations.add(new StubViolation(null, "cannot be empty", "short-val"));
        ResponseEntity<ProblemDetail> populated = handler.handleConstraintViolation(
                new ConstraintViolationException(violations), req);
        assertThat(populated.getStatusCode().value()).isEqualTo(422);
        assertThat(populated.getBody().getDetail()).startsWith("2 validation error(s): ");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> errors = (List<Map<String, Object>>) populated.getBody().getProperties().get("fieldErrors");
        assertThat(errors).hasSize(2);
        assertThat(errors).anySatisfy(e -> {
            assertThat(e).containsEntry("field", "apiKey");
            assertThat(e).containsEntry("rejectedValue", "***");
        });
        assertThat(errors).anySatisfy(e -> {
            assertThat(e).containsEntry("field", "");
            assertThat(e).containsEntry("rejectedValue", "short-val");
        });

        ResponseEntity<ProblemDetail> empty = handler.handleConstraintViolation(
                new ConstraintViolationException(Set.of()), req);
        assertThat(empty.getStatusCode().value()).isEqualTo(422);
        assertThat(empty.getBody().getDetail()).isEqualTo("Constraint validation failed");
    }

    @Test
    void handlesBadRequestUnsupportedUnreadableNotFoundAndResponseStatusExceptions() {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/projects/demo/runs");

        ResponseEntity<ProblemDetail> badReq = handler.handleBadRequest(
                new IllegalArgumentException("Invalid seed"), req);
        assertThat(badReq.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(badReq.getBody().getProperties()).containsEntry("code", "bad_request");

        ResponseEntity<ProblemDetail> unsupported = handler.handleUnsupported(
                new UnsupportedOperationException("Not supported in filesystem mode"), req);
        assertThat(unsupported.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(unsupported.getBody().getProperties()).containsEntry("code", "unsupported_operation");

        // Unreadable with cause message vs null cause message
        ResponseEntity<ProblemDetail> unreadableWithCause = handler.handleUnreadable(
                new HttpMessageNotReadableException("outer",
                        new RuntimeException("Unexpected token near password=hidden"),
                        new MockHttpInputMessage(new byte[0])), req);
        assertThat(unreadableWithCause.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(unreadableWithCause.getBody().getDetail()).doesNotContain("hidden");

        ResponseEntity<ProblemDetail> unreadableNoMessage = handler.handleUnreadable(
                new HttpMessageNotReadableException(null, new MockHttpInputMessage(new byte[0])), req);
        assertThat(unreadableNoMessage.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(unreadableNoMessage.getBody().getDetail()).isEqualTo("Malformed JSON request body");

        ResponseEntity<ProblemDetail> notFoundWithMsg = handler.handleNotFound(
                new NoSuchElementException("Run not found"), req);
        assertThat(notFoundWithMsg.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(notFoundWithMsg.getBody().getDetail()).isEqualTo("Run not found");

        ResponseEntity<ProblemDetail> notFoundNullMsg = handler.handleNotFound(
                new NoSuchElementException(), req);
        assertThat(notFoundNullMsg.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(notFoundNullMsg.getBody().getDetail()).isEqualTo("Resource not found");

        // Standard status with reason + custom non-standard HTTP status without reason
        ResponseEntity<ProblemDetail> rateLimited = handler.handleResponseStatus(
                new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Slow down"), req);
        assertThat(rateLimited.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(rateLimited.getBody().getProperties()).containsEntry("code", "too_many_requests");
        assertThat(rateLimited.getBody().getDetail()).isEqualTo("Slow down");

        ResponseEntity<ProblemDetail> customStatus = handler.handleResponseStatus(
                new ResponseStatusException(HttpStatusCode.valueOf(599)), req);
        assertThat(customStatus.getStatusCode().value()).isEqualTo(599);
        assertThat(customStatus.getBody().getTitle()).isEqualTo("HTTP 599");
        assertThat(customStatus.getBody().getProperties()).containsEntry("code", "http_599");
        assertThat(customStatus.getBody().getDetail()).isEqualTo("HTTP 599");
    }

    @Test
    void handlesErrorResponseExceptionGenericErrorResponseAndUnexpectedExceptions() {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/projects");

        // ErrorResponseException with ProblemDetail detail
        ProblemDetail customPd = ProblemDetail.forStatusAndDetail(HttpStatus.GONE, "Resource expired");
        ResponseEntity<ProblemDetail> errWithDetail = handler.handleErrorResponse(
                new ErrorResponseException(HttpStatus.GONE, customPd, null), req);
        assertThat(errWithDetail.getStatusCode()).isEqualTo(HttpStatus.GONE);
        assertThat(errWithDetail.getBody().getDetail()).isEqualTo("Resource expired");

        // ErrorResponseException with null detail falls back to message
        ProblemDetail noDetailPd = ProblemDetail.forStatus(HttpStatus.BAD_GATEWAY);
        ResponseEntity<ProblemDetail> errFallbackMsg = handler.handleErrorResponse(
                new ErrorResponseException(HttpStatus.BAD_GATEWAY, noDetailPd, null), req);
        assertThat(errFallbackMsg.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(errFallbackMsg.getBody().getDetail()).isNotBlank();

        // ErrorResponseException with null detail and null message falls back to status title
        ErrorResponseException nullAllErr = new ErrorResponseException(
                HttpStatusCode.valueOf(598), ProblemDetail.forStatus(HttpStatusCode.valueOf(598)), null) {
            @Override
            public String getMessage() { return null; }
        };
        ResponseEntity<ProblemDetail> errFallbackTitle = handler.handleErrorResponse(nullAllErr, req);
        assertThat(errFallbackTitle.getStatusCode().value()).isEqualTo(598);
        assertThat(errFallbackTitle.getBody().getDetail()).isEqualTo("HTTP 598");

        // Generic Exception implementing ErrorResponse preserves headers and handles detail/message/title fallbacks
        HttpHeaders retryHeaders = new HttpHeaders();
        retryHeaders.add("Retry-After", "45");
        CustomErrorResponse customWithDetail = new CustomErrorResponse(
                HttpStatus.SERVICE_UNAVAILABLE, retryHeaders,
                ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Maintenance window"),
                "ignored-msg");
        ResponseEntity<ProblemDetail> genericErrDetail = handler.handleGeneric(customWithDetail, req);
        assertThat(genericErrDetail.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(genericErrDetail.getHeaders().getFirst("Retry-After")).isEqualTo("45");
        assertThat(genericErrDetail.getBody().getDetail()).isEqualTo("Maintenance window");

        CustomErrorResponse customNoDetail = new CustomErrorResponse(
                HttpStatus.NOT_IMPLEMENTED, HttpHeaders.EMPTY,
                ProblemDetail.forStatus(HttpStatus.NOT_IMPLEMENTED),
                "Fallback exception message");
        ResponseEntity<ProblemDetail> genericErrMsg = handler.handleGeneric(customNoDetail, req);
        assertThat(genericErrMsg.getStatusCode()).isEqualTo(HttpStatus.NOT_IMPLEMENTED);
        assertThat(genericErrMsg.getBody().getDetail()).isEqualTo("Fallback exception message");

        CustomErrorResponse customNullAll = new CustomErrorResponse(
                HttpStatus.GATEWAY_TIMEOUT, HttpHeaders.EMPTY, null, null);
        ResponseEntity<ProblemDetail> genericErrTitle = handler.handleGeneric(customNullAll, req);
        assertThat(genericErrTitle.getStatusCode()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
        assertThat(genericErrTitle.getBody().getDetail()).isEqualTo("Gateway Timeout");

        // Plain unexpected Exception (with message and with null message)
        ResponseEntity<ProblemDetail> unexpected = handler.handleGeneric(
                new IllegalStateException("Unexpected failure"), req);
        assertThat(unexpected.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(unexpected.getBody().getDetail()).isEqualTo("Unexpected failure");

        ResponseEntity<ProblemDetail> unexpectedNull = handler.handleGeneric(
                new IllegalStateException((String) null), req);
        assertThat(unexpectedNull.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(unexpectedNull.getBody().getDetail()).isEqualTo("IllegalStateException");
    }

    @Test
    void handlesProblemDetailEdgeCasesForInvalidUriNullRequestAndRequestIdSources() {
        // Null request + null detail -> uses title, omits instance and requestId
        ProblemDetail nullReqPd = GlobalExceptionHandler.problem(
                HttpStatus.BAD_REQUEST, "bad_request", "Bad Request", null, null);
        assertThat(nullReqPd.getDetail()).isEqualTo("Bad Request");
        assertThat(nullReqPd.getInstance()).isNull();
        assertThat(nullReqPd.getProperties()).doesNotContainKey("requestId");

        // Blank requestURI + request attribute requestId
        MockHttpServletRequest blankUriReq = new MockHttpServletRequest("GET", "");
        blankUriReq.setAttribute(RequestIdFilter.REQUEST_ID_ATTR, "attr-req-42");
        ProblemDetail attrPd = GlobalExceptionHandler.problem(
                HttpStatus.NOT_FOUND, "not_found", "Not Found", "Missing", blankUriReq);
        assertThat(attrPd.getInstance()).isNull();
        assertThat(attrPd.getProperties()).containsEntry("requestId", "attr-req-42");

        // Invalid URI characters in requestURI ignored gracefully + non-String request attribute ignored
        MockHttpServletRequest badUriReq = new MockHttpServletRequest("GET", "/api/bad path {not-a-uri}");
        badUriReq.setAttribute(RequestIdFilter.REQUEST_ID_ATTR, 12345);
        ProblemDetail badUriPd = GlobalExceptionHandler.problem(
                HttpStatus.BAD_REQUEST, "bad_request", "Bad Request", "Oops", badUriReq);
        assertThat(badUriPd.getInstance()).isNull();
        assertThat(badUriPd.getProperties()).doesNotContainKey("requestId");

        // Blank MDC requestId omitted
        MDC.put(RequestIdFilter.MDC_KEY, "   ");
        MockHttpServletRequest nullUriReq = new MockHttpServletRequest();
        nullUriReq.setRequestURI(null);
        ProblemDetail blankMdcPd = GlobalExceptionHandler.problem(
                HttpStatus.BAD_REQUEST, "bad_request", "Bad Request", "Oops", nullUriReq);
        assertThat(blankMdcPd.getInstance()).isNull();
        assertThat(blankMdcPd.getProperties()).doesNotContainKey("requestId");
    }

    private static final class SampleTarget {
        @SuppressWarnings("unused")
        void accept(String value) {}
    }

    private static final class CustomErrorResponse extends Exception implements ErrorResponse {
        private final HttpStatusCode status;
        private final HttpHeaders headers;
        private final ProblemDetail body;

        CustomErrorResponse(HttpStatusCode status, HttpHeaders headers, ProblemDetail body, String message) {
            super(message);
            this.status = status;
            this.headers = headers;
            this.body = body;
        }

        @Override
        public HttpStatusCode getStatusCode() { return status; }

        @Override
        public HttpHeaders getHeaders() { return headers; }

        @Override
        public ProblemDetail getBody() { return body; }
    }

    private static final class StubViolation implements ConstraintViolation<Object> {
        private final String pathText;
        private final String message;
        private final Object invalidValue;

        StubViolation(String pathText, String message, Object invalidValue) {
            this.pathText = pathText;
            this.message = message;
            this.invalidValue = invalidValue;
        }

        @Override public String getMessage() { return message; }
        @Override public String getMessageTemplate() { return message; }
        @Override public Object getRootBean() { return null; }
        @Override public Class<Object> getRootBeanClass() { return Object.class; }
        @Override public Object getLeafBean() { return null; }
        @Override public Object[] getExecutableParameters() { return new Object[0]; }
        @Override public Object getExecutableReturnValue() { return null; }
        @Override public Path getPropertyPath() {
            return new Path() {
                @Override public Iterator<Node> iterator() { return Collections.emptyIterator(); }
                @Override public String toString() { return pathText; }
            };
        }
        @Override public Object getInvalidValue() { return invalidValue; }
        @Override public ConstraintDescriptor<?> getConstraintDescriptor() { return null; }
        @Override public <U> U unwrap(Class<U> type) { throw new UnsupportedOperationException(); }
    }
}
