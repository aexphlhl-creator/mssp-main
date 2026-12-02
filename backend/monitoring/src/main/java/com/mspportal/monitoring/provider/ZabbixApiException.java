package com.mspportal.monitoring.provider;

import java.util.Locale;
import java.util.Map;

/** A failed Zabbix API call, classified so callers can decide whether to retry, log in again or report it. */
public class ZabbixApiException extends RuntimeException {

    /**
     * DEADLINE: stopped because the caller's deadline came; the work is deferred, not failed. RATE_LIMITED: HTTP 429,
     * from a proxy in front of Zabbix (Zabbix itself does not limit requests).
     */
    public enum Kind { AUTH, PERMISSION, INVALID_REQUEST, NETWORK, SERVER, RATE_LIMITED, DEADLINE }

    private final Kind kind;

    public ZabbixApiException(Kind kind, String message) {
        this(kind, message, null);
    }

    public ZabbixApiException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public Kind getKind() {
        return kind;
    }

    public boolean isTransient() {
        return kind == Kind.NETWORK || kind == Kind.SERVER || kind == Kind.RATE_LIMITED;
    }

    /** Zabbix answers -32602 both for bad parameters and for expired sessions, so the "data" text decides. */
    static ZabbixApiException fromError(String method, Map<?, ?> error) {
        String data = String.valueOf(error.get("data"));
        String text = data.toLowerCase(Locale.ROOT);
        String code = String.valueOf(error.get("code"));
        Kind kind;
        if (text.contains("not authori") || text.contains("session terminated") || text.contains("incorrect user name or password")) {
            kind = Kind.AUTH;
        } else if (text.contains("no permissions")) {
            kind = Kind.PERMISSION;
        } else if ("-32603".equals(code) || "-32400".equals(code)) {
            kind = Kind.SERVER;
        } else {
            kind = Kind.INVALID_REQUEST;
        }
        return new ZabbixApiException(kind, method + " failed: " + error.get("message") + " " + data);
    }
}
