package com.mspportal.application.config;

import com.mspportal.common.db.DeadlockRetry;
import com.mspportal.common.exception.ApiException;
import com.mspportal.common.exception.TenantAccessDeniedException;
import jakarta.persistence.EntityNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.stream.Collectors;

/**
 * What an API error tells the user (docs/HUONG_DAN_CODEBASE.md §11). Bodies are plain text, read by the frontend's
 * errorText. An ApiException (and the 403/404 exceptions below) is written for the user and sent as it is. Input the
 * framework cannot read gets a fixed sentence naming at most a parameter or field, never a value. Database errors are
 * classified by SQLSTATE without SQL, names or values. Anything else is unexpected: "Something went wrong (ref x)" for
 * the user, the exception with its stack trace in the log once, under the same ref. Requests, headers and bodies are
 * never logged here.
 */
@ControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<String> handleApiException(ApiException ex) {
        return text(HttpStatus.valueOf(ex.getStatus()), ex.getMessage());
    }

    @ExceptionHandler(EntityNotFoundException.class)
    public ResponseEntity<String> handleEntityNotFoundException(EntityNotFoundException ex) {
        return text(HttpStatus.NOT_FOUND, ex.getMessage());
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<String> handleAccessDeniedException(AccessDeniedException ex) {
        return text(HttpStatus.FORBIDDEN, ex.getMessage());
    }

    @ExceptionHandler(TenantAccessDeniedException.class)
    public ResponseEntity<String> handleTenantAccessDenied(TenantAccessDeniedException ex) {
        return text(HttpStatus.FORBIDDEN, ex.getMessage());
    }

    /** Unreadable JSON, or a value an enum does not have: the framework's message names our classes. */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<String> handleUnreadableBody(HttpMessageNotReadableException ex) {
        return text(HttpStatus.BAD_REQUEST, "Invalid request body");
    }

    /** A path or query value of the wrong type (a UUID, a number): the name only, not the value. */
    @ExceptionHandler(TypeMismatchException.class)
    public ResponseEntity<String> handleTypeMismatch(TypeMismatchException ex) {
        String name = ex instanceof MethodArgumentTypeMismatchException m ? m.getName() : ex.getPropertyName();
        return text(HttpStatus.BAD_REQUEST, name == null ? "Invalid request" : "Invalid value for '" + name + "'");
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<String> handleMissingParameter(MissingServletRequestParameterException ex) {
        return text(HttpStatus.BAD_REQUEST, "Missing required parameter '" + ex.getParameterName() + "'");
    }

    /** @Valid failed: the fields, sorted, without the values that were sent (they may be secrets). */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<String> handleInvalidFields(MethodArgumentNotValidException ex) {
        String fields = ex.getBindingResult().getFieldErrors().stream().map(FieldError::getField).distinct().sorted()
                .map(f -> "'" + f + "'").collect(Collectors.joining(", "));
        return text(HttpStatus.BAD_REQUEST, fields.isEmpty() ? "Invalid request" : "Invalid value for " + fields);
    }

    /**
     * Anything else. The framework's own HTTP errors (wrong method 405, wrong content type 415, no such path 404...) keep
     * their status with its standard reason; database errors are classified by SQLSTATE when there is one; the rest is
     * a generic 500.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<String> handleUnexpected(Exception ex) {
        if (ex instanceof org.springframework.web.ErrorResponse framework) {
            HttpStatus status = HttpStatus.valueOf(framework.getStatusCode().value());
            if (status.is4xxClientError()) {
                return text(status, status.getReasonPhrase());
            }
        }
        String sqlState = DeadlockRetry.sqlState(ex);
        if (sqlState != null) {
            if (sqlState.equals("23505") || sqlState.equals("23503")) { // unique key, foreign key
                log.info("Request refused by a database constraint (SQLSTATE {})", sqlState);
                return text(HttpStatus.CONFLICT, "The change conflicts with existing data");
            }
            if (sqlState.equals("23502") || sqlState.equals("23514") || sqlState.startsWith("22")) { // not null, check, data
                log.info("Request refused by the database as invalid data (SQLSTATE {})", sqlState);
                return text(HttpStatus.BAD_REQUEST, "Some of the data is not valid");
            }
        }
        String ref = com.mspportal.common.exception.ErrorRef.next();
        log.error("Unexpected error ref={}", ref, ex);
        return text(HttpStatus.INTERNAL_SERVER_ERROR, "Something went wrong (ref " + ref + ")");
    }

    private static ResponseEntity<String> text(HttpStatus status, String message) {
        return ResponseEntity.status(status).contentType(MediaType.TEXT_PLAIN).body(message);
    }
}
