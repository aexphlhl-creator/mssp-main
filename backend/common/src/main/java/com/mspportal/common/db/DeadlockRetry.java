package com.mspportal.common.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.function.Supplier;

/**
 * One retry for a transaction PostgreSQL chose to break a deadlock with (SQLSTATE 40P01, deadlock_detected), and
 * nothing else: constraint violations, bad data, lost connections and lock timeouts are not retried here.
 * The action must open its own transaction (a @Transactional service method called through its proxy, or a
 * TransactionTemplate), so the failed one is fully rolled back and the retry runs in a new one.
 */
public final class DeadlockRetry {

    public static final String DEADLOCK_DETECTED = "40P01";

    private static final Logger log = LoggerFactory.getLogger(DeadlockRetry.class);

    private DeadlockRetry() {
    }

    public static <T> T once(String what, Supplier<T> action) {
        try {
            return action.get();
        } catch (RuntimeException e) {
            if (!DEADLOCK_DETECTED.equals(sqlState(e))) {
                throw e;
            }
            log.warn("{} was ended by PostgreSQL to break a deadlock; running it once more", what);
            return action.get();
        }
    }

    public static void once(String what, Runnable action) {
        once(what, () -> {
            action.run();
            return null;
        });
    }

    /** The SQLSTATE of the first SQLException in the cause chain, or null. */
    public static String sqlState(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
        }
        return null;
    }
}
