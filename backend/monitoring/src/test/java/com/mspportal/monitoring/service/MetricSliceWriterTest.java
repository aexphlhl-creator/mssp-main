package com.mspportal.monitoring.service;

import com.mspportal.monitoring.service.MetricSliceWriter.Decision;
import com.mspportal.monitoring.service.MetricSliceWriter.Existing;
import com.mspportal.monitoring.service.MetricSliceWriter.Failure;
import com.mspportal.monitoring.service.MetricSliceWriter.SliceFailedException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.sql.SQLException;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The §16 failure table and the §5 decision table, without a database. */
class MetricSliceWriterTest {

    private static RuntimeException sql(String state) {
        return new DataAccessResourceFailureException("failed", new SQLException("failed", state));
    }

    private static SliceFailedException classify(String state, Instant txDeadline, Instant runDeadline) {
        return MetricSliceWriter.classify(sql(state), txDeadline, runDeadline, 1, 0);
    }

    @Test
    void sqlStatesMapToTheirFailureClassAndKeepTheirCode() {
        Instant later = Instant.now().plusSeconds(60);
        assertEquals(Failure.LOCK_CONFLICT, classify("40P01", later, later).getFailure());
        assertEquals(Failure.LOCK_CONFLICT, classify("55P03", later, later).getFailure());
        assertEquals(Failure.SESSION_LOST, classify("25P03", later, later).getFailure());
        assertEquals(Failure.SESSION_LOST, classify("57P01", later, later).getFailure());
        assertEquals(Failure.SESSION_LOST, classify("08006", later, later).getFailure());
        assertEquals(Failure.INCONSISTENT, classify("23505", later, later).getFailure(), "anything else fails the slice");
        assertEquals("55P03", classify("55P03", later, later).getSqlState());
        assertEquals(1, classify("55P03", later, later).getLockRetries(), "retries so far travel with the failure");
    }

    @Test
    void aCancelIsOursOnlyAfterTheTransactionDeadline() {
        Instant past = Instant.now().minusMillis(1);
        Instant later = Instant.now().plusSeconds(60);

        SliceFailedException beforeDeadline = classify("57014", later, later);
        assertEquals(Failure.CANCELED, beforeDeadline.getFailure(), "someone else cancelled it");

        SliceFailedException txDeadline = classify("57014", past, later);
        assertEquals(Failure.TX_DEADLINE, txDeadline.getFailure());
        assertFalse(txDeadline.isDeferred(), "the run still has time: retried");

        SliceFailedException runDeadline = classify("57014", past, past);
        assertEquals(Failure.TX_DEADLINE, runDeadline.getFailure());
        assertTrue(runDeadline.isDeferred(), "the run is out of time: the device is deferred, not retried");
    }

    @Test
    void aDeadlineFoundByTheApplicationDefersOnlyWhenTheRunIsOver() {
        SliceFailedException found = new SliceFailedException(Failure.TX_DEADLINE, null, "deadline", null, false, 0, 0);
        assertFalse(MetricSliceWriter.classify(found, Instant.now(), Instant.now().plusSeconds(60), 0, 1).isDeferred());
        assertTrue(MetricSliceWriter.classify(found, Instant.now(), Instant.now().minusMillis(1), 0, 1).isDeferred());
    }

    @Test
    void decisionTableOfOneMinute() {
        Instant t = Instant.parse("2026-10-16T10:01:30Z");
        Existing stored = new Existing(t, 7L, 2, 100L, "A");
        assertEquals(Decision.INSERTED, MetricSliceWriter.decide(null, t, 7L));
        assertEquals(Decision.UPDATED, MetricSliceWriter.decide(stored, t.plusSeconds(1), 7L));
        assertEquals(Decision.REJECTED_OLDER, MetricSliceWriter.decide(stored, t.minusSeconds(1), 8L));
        assertEquals(Decision.UNCHANGED, MetricSliceWriter.decide(stored, t, 7L));
        assertEquals(Decision.UPDATED, MetricSliceWriter.decide(stored, t, 8L));
        assertEquals(Decision.UPDATED, MetricSliceWriter.decide(new Existing(t, null, null, null, "A"), t, 8L),
                "a row stored before V40 has no fingerprint: recomputed");
    }
}
