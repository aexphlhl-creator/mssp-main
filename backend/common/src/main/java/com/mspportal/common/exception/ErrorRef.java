package com.mspportal.common.exception;

import java.security.SecureRandom;
import java.util.HexFormat;

/** A short random reference (8 hex characters) tying a message shown to people to its details in the log. */
public final class ErrorRef {

    private static final SecureRandom RANDOM = new SecureRandom();

    private ErrorRef() {
    }

    public static String next() {
        byte[] bytes = new byte[4];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
