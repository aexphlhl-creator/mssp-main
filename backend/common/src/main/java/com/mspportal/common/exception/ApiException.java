package com.mspportal.common.exception;

/**
 * An error meant for the user: its message is written for them and is sent as it is, with its HTTP status. Any other
 * exception that reaches the API is unexpected and answers a generic 500 with a reference to the log, so messages of
 * the framework, the database or a bug never reach the user. Never put a secret or a stored value in the message.
 */
public class ApiException extends RuntimeException {

    private final int status;

    public ApiException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int getStatus() {
        return status;
    }

    /** The thing asked for does not exist (another tenant's things answer 403 where the code checks the tenant). */
    public static ApiException notFound(String message) {
        return new ApiException(404, message);
    }

    /** What was sent cannot be used: a missing or malformed value. */
    public static ApiException badRequest(String message) {
        return new ApiException(400, message);
    }

    /** The caller may see the thing but not do this to it. */
    public static ApiException forbidden(String message) {
        return new ApiException(403, message);
    }

    /** The request is valid but the thing is not in a state that allows it. */
    public static ApiException conflict(String message) {
        return new ApiException(409, message);
    }

    /** A provider (Zabbix, Commvault...) failed or answered something unusable; the message says what. */
    public static ApiException providerFailed(String message) {
        return new ApiException(502, message);
    }
}
