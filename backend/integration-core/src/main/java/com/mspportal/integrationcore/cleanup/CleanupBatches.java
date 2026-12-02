package com.mspportal.integrationcore.cleanup;

import com.mspportal.common.db.DeadlockRetry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.IntSupplier;

/** Deletes old rows in batches, each its own transaction, so a cleanup never holds many rows for long (§16). */
public final class CleanupBatches {

    public static final int SIZE = 5000;

    private static final Logger log = LoggerFactory.getLogger(CleanupBatches.class);

    private CleanupBatches() {
    }

    /**
     * Runs {@code batch} (one DELETE of at most {@link #SIZE} rows) until it deletes nothing. A batch ended by a
     * deadlock is retried once in a new transaction. A batch that fails otherwise (23503: a row is still referenced)
     * is rolled back and stops the run, which then reports itself INCOMPLETE: going on would hit the same rows again.
     * Batches committed before stay deleted; the next run starts from what is left. Returns true when complete.
     */
    public static boolean run(String what, Object cutoff, TransactionTemplate transactions, IntSupplier batch) {
        int total = 0;
        for (int n = 1, number = 1; n > 0; number++) {
            try {
                n = DeadlockRetry.once(what + " batch " + number, () -> transactions.execute(tx -> batch.getAsInt()));
            } catch (RuntimeException e) {
                log.warn("{} INCOMPLETE: batch {} (rows older than {}, up to {}) failed with SQLSTATE {} and was rolled back; "
                                + "{} rows deleted before it stay deleted, the rest waits for the next run: {}",
                        what, number, cutoff, SIZE, DeadlockRetry.sqlState(e), total, e.getMessage());
                return false;
            }
            total += n;
        }
        log.info("{}: deleted {} rows older than {}", what, total, cutoff);
        return true;
    }
}
