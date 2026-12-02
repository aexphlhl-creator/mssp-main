package com.mspportal.application;

import com.mspportal.common.exception.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

/** Test only: throws each kind of error the API can meet, for ErrorDisclosureTest. */
@RestController
@RequestMapping("/api/v1/test-errors")
class ErrorDisclosureTestController {

    enum Colour { RED, GREEN }

    record Body(@NotBlank @Size(max = 5) String name, @Min(1) Integer count, Colour colour) {
    }

    static final String SECRETS = "password=TEST_PASSWORD_456 token=TEST_BEARER_TOKEN_789 key=TEST_API_KEY_123";
    static final String SQL = "insert into devices (hostname, ip_address) values ('web-01', '10.0.0.7')";

    /** An SQL failure as Spring wraps it: SQL, table, column, constraint and value in the messages. */
    static DataIntegrityViolationException db(String sqlState) {
        SQLException sql = new SQLException("ERROR: violates constraint \"devices_hostname_key\" on table devices, column hostname, "
                + "Key (hostname)=(web-01)", sqlState);
        return new DataIntegrityViolationException("could not execute statement [" + SQL + "]", new RuntimeException("JDBC wrap", sql));
    }

    @GetMapping("/{kind}")
    void fail(@PathVariable String kind, @RequestParam(required = false) String marker) {
        switch (kind) {
            case "internal" -> throw new RuntimeException("Failed in com.mspportal.monitoring.service.AlertService using java.util.HashMap");
            case "sql" -> throw new UncategorizedSQLException("insert", SQL, new SQLException("ERROR: relation devices column hostname", "XX000"));
            case "npe" -> {
                Object nothing = null;
                nothing.toString();
            }
            case "null-message" -> throw new RuntimeException((String) null);
            case "empty-message" -> throw new IllegalStateException("");
            case "nested" -> throw new RuntimeException("wrapper", new IllegalStateException("inner com.mspportal.Secret " + SECRETS));
            case "secrets" -> throw new RuntimeException(SECRETS);
            case "marker" -> throw new IllegalStateException("marker-" + marker);
            case "api-404" -> throw ApiException.notFound("Widget not found");
            case "api-400" -> throw ApiException.badRequest("Widget name is required");
            case "api-403" -> throw ApiException.forbidden("You cannot change this widget");
            case "api-409" -> throw ApiException.conflict("Widget is not pending approval");
            case "access-denied" -> throw new AccessDeniedException("Only MSP staff can assign tickets");
            case "db-23505", "db-23503", "db-23502", "db-23514", "db-22001", "db-22P02", "db-42P01" -> throw db(kind.substring(3));
            case "db-none" -> throw new DataIntegrityViolationException("could not execute statement [" + SQL + "]");
            default -> throw new IllegalArgumentException("unknown kind " + kind);
        }
    }

    @GetMapping("/uuid/{id}")
    String uuid(@PathVariable UUID id) {
        return "ok";
    }

    @GetMapping("/param")
    String param(@RequestParam int count) {
        return "ok";
    }

    @PostMapping("/validated")
    String validated(@Valid @RequestBody Body body) {
        return "ok";
    }

    @PostMapping("/secret-body")
    void secretBody(@RequestBody Map<String, String> body) {
        throw new IllegalStateException("bug while handling a request");
    }

    @PreAuthorize("hasRole('PLATFORM_ADMIN')")
    @GetMapping("/admin-only")
    String adminOnly() {
        return "ok";
    }
}
