package io.jenkins.plugins.dorametrics.dora;

import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.TestStores;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Time to restore when a job's builds overlap follows the job's status as Jenkins shows it:
 * the newest build that has finished decides whether the job is red.
 */
class TimeToRestoreOverlapTest {

    private static final long MIN = 60_000L;
    private static final long HOUR = 60 * MIN;

    @TempDir
    Path dir;

    private MetricsStore store;
    private long from;
    private long to;
    private long t;
    private int number;

    @BeforeEach
    void setUp() {
        store = TestStores.at(dir);
        // one whole UTC day in the past, so the trends have exactly one point
        from = LocalDate.now(ZoneOffset.UTC).minusDays(10).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
        to = from + 24 * HOUR - 1;
        t = from + 2 * HOUR;
    }

    private void build(long startMin, long durationMin, String result) {
        store.insertBuild("svc", ++number, t + startMin * MIN, durationMin * MIN, result, "SCM", "main");
    }

    private DoraCalculator.DoraMetric mttr() {
        return new DoraCalculator(store, null, Collections.emptySet()).medianTimeToRestore(from, to, ".*");
    }

    /** The day's time to restore in the trends, which should be what the card shows. */
    private Long trendRestoreMs() {
        var days = new DoraCalculator(store, null, Collections.emptySet()).dailyMetrics(from, to, ".*", ZoneOffset.UTC);
        assertEquals(1, days.size());
        return days.values().iterator().next().restoreTimeMs();
    }

    /** #2 is newer and passed before #1 failed, so the job never went red. */
    @Test
    void aNewerPassThatFinishedBeforeTheFailureIsNotItsFix() {
        build(0, 30, "FAILURE");   // #1 0:00 to 0:30
        build(5, 5, "SUCCESS");    // #2 0:05 to 0:10
        assertEquals("N/A", mttr().displayValue, "restored before the failure was known");
    }

    /** #1 hangs until it times out, after the newer #2 passed. The job stays green throughout. */
    @Test
    void aFailureThatLandsAfterANewerPassOpensNothing() {
        build(0, 30, "FAILURE");   // #1 0:00 to 0:30
        build(5, 5, "SUCCESS");    // #2 0:05 to 0:10
        build(40, 10, "SUCCESS");  // #3 0:40 to 0:50
        assertEquals("N/A", mttr().displayValue);
    }

    /** The newer #2 fails first. The older #1 passing late fixes nothing, so the job is red until #3. */
    @Test
    void anOlderPassThatFinishesLateDoesNotFixANewerFailure() {
        build(0, 30, "SUCCESS");   // #1 0:00 to 0:30
        build(5, 5, "FAILURE");    // #2 0:05 to 0:10
        build(40, 10, "SUCCESS");  // #3 0:40 to 0:50
        assertEquals(45 * MIN, mttr().rawValue, 1.0);
    }

    /**
     * #2 passes after the newer #3 has failed, so it ends nothing. The job is red from #1 at 0:20
     * until #4 at 0:50, one restore of 50m from #1's start.
     */
    @Test
    void anOlderPassDoesNotEndFailuresWhenANewerBuildHasAlreadyFailed() {
        build(0, 20, "FAILURE");   // #1 0:00 to 0:20
        build(5, 25, "SUCCESS");   // #2 0:05 to 0:30
        build(10, 15, "FAILURE");  // #3 0:10 to 0:25
        build(40, 10, "SUCCESS");  // #4 0:40 to 0:50
        assertEquals(50 * MIN, mttr().rawValue, 1.0);
        assertEquals(50 * MIN, trendRestoreMs(), "the trends agree with the card");
    }

    /** A failure from before the window stays open while an older build passes late, until #4 fixes it. */
    @Test
    void aFailureFromBeforeTheWindowIsNotFixedByAnOlderPass() {
        build(-180, 1, "FAILURE"); // #1 an hour before the window
        build(0, 30, "SUCCESS");   // #2 0:00 to 0:30
        build(5, 5, "FAILURE");    // #3 0:05 to 0:10
        build(40, 10, "SUCCESS");  // #4 0:40 to 0:50
        assertEquals(230 * MIN, mttr().rawValue, 1.0, "from #1's start to #4's end");
        assertEquals(230 * MIN, trendRestoreMs());
    }

    /** Builds that never overlap: each failure runs until the next pass, and aborted builds neither start nor end it. */
    @Test
    void buildsThatNeverOverlap() {
        build(0, 1, "FAILURE");
        build(10, 20, "SUCCESS");
        build(60, 5, "FAILURE");
        build(70, 1, "ABORTED");
        build(80, 10, "SUCCESS");
        assertEquals(30 * MIN, mttr().rawValue, 1.0);
        assertEquals(30 * MIN, trendRestoreMs());
    }
}
