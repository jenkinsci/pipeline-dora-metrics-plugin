package io.jenkins.plugins.dorametrics.store;

import org.junit.jupiter.api.Test;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

import java.sql.BatchUpdateException;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StoreHealthTest {

    private static SQLiteException sqlite(SQLiteErrorCode code) {
        return new SQLiteException("[" + code.name() + "] for a test", code);
    }

    @Test
    void onlyTheFirstFailureOfAnOutageAsksForATrace() {
        StoreHealth health = new StoreHealth();

        assertTrue(health.failed(StoreHealth.Side.WRITE, sqlite(SQLiteErrorCode.SQLITE_READONLY)));
        assertFalse(health.failed(StoreHealth.Side.WRITE, sqlite(SQLiteErrorCode.SQLITE_FULL)));

        StoreHealth.Outage outage = health.writeOutage();
        assertEquals(2, outage.failures);
        assertEquals("SQLITE_FULL", outage.code, "the last error is the one shown");
        assertTrue(outage.message.contains("SQLITE_FULL"));
    }

    @Test
    void readsThatWorkDoNotHideWritesThatFail() {
        StoreHealth health = new StoreHealth();
        health.failed(StoreHealth.Side.WRITE, sqlite(SQLiteErrorCode.SQLITE_READONLY));

        assertNull(health.succeeded(StoreHealth.Side.READ));

        assertTrue(health.isFailing());
        assertNotNull(health.writeOutage());
        assertNull(health.readOutage());
    }

    @Test
    void recoveryReturnsTheOutageItEnded() {
        StoreHealth health = new StoreHealth();
        for (int i = 0; i < 3; i++) {
            health.failed(StoreHealth.Side.READ, sqlite(SQLiteErrorCode.SQLITE_NOTADB));
        }

        StoreHealth.Outage ended = health.succeeded(StoreHealth.Side.READ);

        assertEquals(3, ended.failures);
        assertFalse(health.isFailing());
        assertNull(health.succeeded(StoreHealth.Side.READ), "nothing more to end");
        assertTrue(health.failed(StoreHealth.Side.READ, sqlite(SQLiteErrorCode.SQLITE_NOTADB)),
                "the next failure begins a new outage");
    }

    @Test
    void aConstraintOnOneRowIsNotAnOutage() {
        StoreHealth health = new StoreHealth();
        SQLiteException unique = sqlite(SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE);

        assertFalse(health.failed(StoreHealth.Side.WRITE, unique));
        assertFalse(health.failed(StoreHealth.Side.WRITE,
                new BatchUpdateException("batch entry 0: " + unique.getMessage(), null, 0, new long[0], unique)));
        assertFalse(health.failed(StoreHealth.Side.WRITE,
                new SQLException("Interrupted while waiting to write", new InterruptedException())));

        assertFalse(health.isFailing());
        assertTrue(StoreHealth.isOutage(new BatchUpdateException("batch entry 0", null, 0, new long[0],
                sqlite(SQLiteErrorCode.SQLITE_READONLY))), "a batch that failed on the database is one");
        assertTrue(StoreHealth.isOutage(new SQLException("No suitable driver")), "so is a driver that is missing");
    }

    @Test
    void buildsNotRecordedOutliveTheOutage() {
        StoreHealth health = new StoreHealth();
        health.failed(StoreHealth.Side.WRITE, sqlite(SQLiteErrorCode.SQLITE_FULL));
        health.buildNotRecorded();
        health.buildNotRecorded();

        assertFalse(health.clearNotRecorded(), "not while writes still fail");
        assertEquals(2, health.buildsNotRecorded());

        health.succeeded(StoreHealth.Side.WRITE);

        assertFalse(health.isFailing());
        assertEquals(2, health.buildsNotRecorded(), "working again brings nothing back");
        assertTrue(health.clearNotRecorded());
        assertEquals(0, health.buildsNotRecorded());
        assertNull(health.notRecorded());
    }

    @Test
    void anImportClearsOnlyTheBuildsLostBeforeItStarted() {
        StoreHealth health = new StoreHealth();
        health.buildNotRecorded();
        health.buildNotRecorded();
        StoreHealth.NotRecorded atStart = health.notRecorded();
        long started = System.currentTimeMillis();
        health.buildNotRecorded();

        health.importCompleted(atStart, started);

        assertEquals(1, health.buildsNotRecorded(), "the one lost while it ran is still missing");
        assertEquals(started, health.notRecorded().since);

        health.importCompleted(health.notRecorded(), System.currentTimeMillis());
        assertEquals(0, health.buildsNotRecorded());
    }

    @Test
    void anImportDoesNotClearCountsThatBeganAfterAClear() {
        StoreHealth health = new StoreHealth();
        health.buildNotRecorded();
        StoreHealth.NotRecorded atStart = health.notRecorded();
        assertTrue(health.clearNotRecorded());
        health.buildNotRecorded();

        health.importCompleted(atStart, System.currentTimeMillis());

        assertEquals(1, health.buildsNotRecorded());
        health.importCompleted(null, System.currentTimeMillis());
        assertEquals(1, health.buildsNotRecorded(), "an import that began with nothing missing clears nothing");
    }
}
