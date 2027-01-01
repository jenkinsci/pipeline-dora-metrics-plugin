package io.jenkins.plugins.dorametrics.dora;

import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import hudson.model.FreeStyleProject;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.TestStores;
import io.jenkins.plugins.dorametrics.util.Period;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

class DoraCalculatorTest {

    @TempDir
    Path dir;

    private MetricsStore store;
    private DoraCalculator calc;

    @BeforeEach
    void setUp() {
        store = TestStores.at(dir);
        calc = new DoraCalculator(store, null, Collections.emptySet());
    }

    @Test
    void deploymentFrequencyElite() {
        long now = System.currentTimeMillis();
        // 30+ successful builds in 30 days = 1+/day = Elite
        for (int i = 0; i < 35; i++) {
            store.insertBuild("df-job", i + 1, now - (i * 86400000L), 5000, "SUCCESS", "SCM", "main");
        }

        DoraCalculator.DoraMetric df = calc.deploymentFrequency(now - 30L * 86400000, now + 1000, ".*");
        assertEquals(DoraCalculator.DoraBand.ELITE, df.band);
        assertTrue(df.rawValue >= 1.0);
    }

    @Test
    void deploymentFrequencyLow() {
        long now = System.currentTimeMillis();
        // 1 build in 365 days = ~0.003/day = Low (below 0.033 medium threshold)
        store.insertBuild("df-low", 1, now, 5000, "SUCCESS", "SCM", "main");

        DoraCalculator.DoraMetric df = calc.deploymentFrequency(now - 365L * 86400000, now + 1000, "df-low");
        assertEquals(DoraCalculator.DoraBand.LOW, df.band);
    }

    @Test
    void changeFailureRateElite() {
        long now = System.currentTimeMillis();
        // 20 success, 0 failures = 0% = Elite
        for (int i = 0; i < 20; i++) {
            store.insertBuild("cfr-elite", i + 1, now, 5000, "SUCCESS", "SCM", "main");
        }

        DoraCalculator.DoraMetric cfr = calc.changeFailureRate(now - 1000, now + 1000, ".*");
        assertEquals(DoraCalculator.DoraBand.ELITE, cfr.band);
        assertEquals(0.0, cfr.rawValue, 0.1);
    }

    @Test
    void changeFailureRateLow() {
        long now = System.currentTimeMillis();
        // 4 success, 6 failures = 60% = Low
        for (int i = 0; i < 4; i++) {
            store.insertBuild("cfr-low", i + 1, now, 5000, "SUCCESS", "SCM", "main");
        }
        for (int i = 0; i < 6; i++) {
            store.insertBuild("cfr-low", i + 100, now, 5000, "FAILURE", "SCM", "main");
        }

        DoraCalculator.DoraMetric cfr = calc.changeFailureRate(now - 1000, now + 1000, "cfr-low");
        assertEquals(DoraCalculator.DoraBand.LOW, cfr.band);
        assertEquals(60.0, cfr.rawValue, 0.1);
    }

    @Test
    void changeFailureRateNoBuilds() {
        long now = System.currentTimeMillis();
        DoraCalculator.DoraMetric cfr = calc.changeFailureRate(now - 1000, now + 1000, "nonexistent");
        assertEquals("N/A", cfr.displayValue);
    }

    @Test
    void leadTimeWithCommits() {
        long now = System.currentTimeMillis();
        long commitTime = now - 1800000; // 30 min before
        long buildId = store.insertBuild("lt-job", 1, now, 5000, "SUCCESS", "SCM", "main");
        store.insertCommit(buildId, "abc", "dev@test.com", commitTime);

        DoraCalculator.DoraMetric lt = calc.leadTimeForChanges(now - 1000, now + 1000, ".*");
        assertNotEquals("N/A", lt.displayValue);
        assertEquals(DoraCalculator.DoraBand.ELITE, lt.band); // 30 min < 1 hour = Elite
    }

    @Test
    void leadTimeNoCommits() {
        long now = System.currentTimeMillis();
        store.insertBuild("lt-no-commit", 1, now, 5000, "SUCCESS", "SCM", "main");

        DoraCalculator.DoraMetric lt = calc.leadTimeForChanges(now - 1000, now + 1000, "lt-no-commit");
        assertEquals("N/A", lt.displayValue);
    }

    @Test
    void mttrWithRecovery() {
        long now = System.currentTimeMillis();
        // Failure at T, success at T+10min
        store.insertBuild("mttr-job", 1, now - 600000, 5000, "FAILURE", "SCM", "main");
        store.insertBuild("mttr-job", 2, now, 5000, "SUCCESS", "SCM", "main");

        DoraCalculator.DoraMetric mttr = calc.medianTimeToRestore(now - 700000, now + 1000, ".*");
        assertNotEquals("N/A", mttr.displayValue);
        assertEquals(DoraCalculator.DoraBand.ELITE, mttr.band); // 10 min < 1 hour = Elite
    }

    @Test
    void mttrNoFailures() {
        long now = System.currentTimeMillis();
        store.insertBuild("mttr-ok", 1, now, 5000, "SUCCESS", "SCM", "main");

        DoraCalculator.DoraMetric mttr = calc.medianTimeToRestore(now - 1000, now + 1000, "mttr-ok");
        assertEquals("N/A", mttr.displayValue);
        assertEquals(DoraCalculator.DoraBand.NONE, mttr.band); // no failures, nothing to rate
    }

    @Test
    void metricsWithJobPattern() {
        long now = System.currentTimeMillis();
        store.insertBuild("prod/api", 1, now, 5000, "SUCCESS", "SCM", "main");
        store.insertBuild("prod/web", 1, now, 5000, "SUCCESS", "SCM", "main");
        store.insertBuild("dev/test", 1, now, 5000, "FAILURE", "SCM", "main");

        // Only count prod jobs
        DoraCalculator.DoraMetric cfr = calc.changeFailureRate(now - 1000, now + 1000, "prod/.*");
        assertEquals(0.0, cfr.rawValue, 0.1); // No failures in prod
    }

    @Test
    @WithJenkins
    void ignoresDisabledPipelinesWhenConfigured(JenkinsRule j) throws Exception {
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        j.createFreeStyleProject("cfr-active");
        FreeStyleProject disabled = j.createFreeStyleProject("cfr-disabled");
        disabled.disable();

        long now = System.currentTimeMillis();
        long day = 86400000L;
        for (int i = 0; i < 3; i++) {
            store.insertBuild("cfr-active", i + 1, now - i * day, 1000, "SUCCESS", "SCM", "main");
        }
        // Three failures, then a recovery a day later: contributes failures and a restore time.
        for (int i = 0; i < 3; i++) {
            store.insertBuild("cfr-disabled", i + 1, now - (4 - i) * day, 1000, "FAILURE", "SCM", "main");
        }
        store.insertBuild("cfr-disabled", 4, now, 1000, "SUCCESS", "SCM", "main");

        long from = now - 30 * day;
        long to = now + 1000;

        config.setIgnoreDisabledPipelines(false);
        DoraCalculator everything = new DoraCalculator(store, config);
        assertEquals(42.857, everything.changeFailureRate(from, to, ".*").rawValue, 0.01);
        assertTrue(everything.medianTimeToRestore(from, to, ".*").rawValue > 0);

        config.setIgnoreDisabledPipelines(true);
        DoraCalculator filtered = new DoraCalculator(store, config);
        assertEquals(0.0, filtered.changeFailureRate(from, to, ".*").rawValue, 0.001);
        assertEquals(0.0, filtered.medianTimeToRestore(from, to, ".*").rawValue, 0.001);
        assertEquals(3.0 / 30, filtered.deploymentFrequency(from, to, ".*").rawValue, 0.01);
        config.setIgnoreDisabledPipelines(false); // reset
    }

    @Test
    @WithJenkins
    void ignoresDisabledPipelinesForLeadTime(JenkinsRule j) throws Exception {
        long now = System.currentTimeMillis();
        j.createFreeStyleProject("lt-active");
        hudson.model.FreeStyleProject retired = j.createFreeStyleProject("lt-retired");
        retired.disable();

        long active = store.insertBuild("lt-active", 1, now, 1000, "SUCCESS", "SCM", "main");
        store.insertCommit(active, "sha-active", "dev", now - 60_000);
        long disabled = store.insertBuild("lt-retired", 1, now, 1000, "SUCCESS", "SCM", "main");
        store.insertCommit(disabled, "sha-retired", "dev", now - 7_200_000);
        long from = now - 1000, to = now + 1000;

        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        double unfiltered = new DoraCalculator(store, config).leadTimeForChanges(from, to, ".*").rawValue;

        config.setIgnoreDisabledPipelines(true);
        double filtered = new DoraCalculator(store, config).leadTimeForChanges(from, to, ".*").rawValue;

        assertTrue(filtered < unfiltered, "the retired pipeline's two-hour lead time must drop out");
        assertEquals(61_000, filtered, 3000);
    }

    @Test
    @WithJenkins
    void deploymentFrequencyLeavesOutDaysPastRetention(JenkinsRule j) {
        DoraGlobalConfiguration.get().setRetentionDays(30);
        calc = new DoraCalculator(store, DoraGlobalConfiguration.get());
        long now = System.currentTimeMillis();
        long day = 86400000L;
        for (int i = 0; i < 45; i++) {
            store.insertBuild("kept", i + 1, now - i * day / 2, 1000, "SUCCESS", "SCM", "main");
            // past retention, and only here until the next hourly cleanup
            store.insertBuild("expired", i + 1, now - 31 * day - i * day, 1000, "SUCCESS", "SCM", "main");
        }

        DoraCalculator.DoraMetric year = calc.deploymentFrequency(now - 365 * day, now, ".*");
        assertEquals("1.5/day", year.displayValue);
        assertEquals(1.5, year.rawValue, "exactly, so the same request gives the same answer");
        assertEquals(DoraCalculator.DoraBand.ELITE, year.band);
        assertEquals("1.5/day", calc.deploymentFrequency(now - 30 * day, now, ".*").displayValue);
        // a period within retention is not touched, and one wholly past it has no deployments
        assertEquals(2.0, calc.deploymentFrequency(now - 10 * day, now, ".*").rawValue, 0.11);
        DoraCalculator.DoraMetric past = calc.deploymentFrequency(now - 90 * day, now - 40 * day, ".*");
        assertEquals(0.0, past.rawValue);
        // and nothing to rate, rather than a Low
        assertEquals(DoraCalculator.DoraBand.NONE, past.band);
        assertEquals("N/A", past.displayValue);
    }

    @Test
    @WithJenkins
    void aDateRangeStartsAtTheFirstMidnightInsideRetention(JenkinsRule j) {
        DoraGlobalConfiguration.get().setRetentionDays(7);
        calc = new DoraCalculator(store, DoraGlobalConfiguration.get());
        long now = System.currentTimeMillis();
        long day = 86400000L;
        // a zone where it is about noon, so the retention cutoff falls half a day after a midnight
        ZoneOffset noon = ZoneOffset.ofHours(12 - (int) (now % day / 3600_000));
        LocalDate today = Instant.ofEpochMilli(now).atZone(noon).toLocalDate();
        for (int i = 0; i < 7; i++) {
            store.insertBuild("app", i + 1, now - i * day, 1000, "SUCCESS", "SCM", "main");
        }

        // from six days ago to the end of today, one deployment a day
        Period toToday = Period.of(null, today.minusDays(29).toString(), today.toString(), noon.getId(), 30, now);
        double first = calc.deploymentFrequency(toToday.fromMs, toToday.toMs, ".*").rawValue;
        assertEquals(1.0, first, 1e-6);
        assertEquals(first, calc.deploymentFrequency(toToday.fromMs, toToday.toMs, ".*").rawValue,
                "the same request gives the same answer");
        // from six days ago to the end of two days ago, five deployments in five days
        Period past = Period.of(null, today.minusDays(29).toString(), today.minusDays(2).toString(), noon.getId(), 30, now);
        assertEquals(1.0, calc.deploymentFrequency(past.fromMs, past.toMs, ".*").rawValue, 1e-6);
        // divided by the calendar days of the range, so exactly
        assertEquals(1.0, calc.deploymentFrequency(toToday, ".*").rawValue, 0.0);
        assertEquals(1.0, calc.deploymentFrequency(past, ".*").rawValue, 0.0);
    }

    @Test
    @WithJenkins
    void aDateRangeKeepsTheFirstHourAfterTheSpringClockChange(JenkinsRule j) {
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        config.setRetentionDays(7);
        calc = new DoraCalculator(store, config, Collections.emptySet());
        long now = Instant.parse("2026-03-15T17:00:00Z").toEpochMilli();
        Period range = Period.of(null, "2026-03-08", "2026-03-09", "America/New_York", 30, now);
        long retainedBuild = Instant.parse("2026-03-09T04:30:00Z").toEpochMilli();
        try {
            store.insertBuild("app", 1, retainedBuild, MINUTE, "SUCCESS", "SCM", "main");
            assertEquals(1.0, calc.deploymentFrequency(range, ".*", now).rawValue);
        } finally {
            store.close();
        }
    }

    private static final long MINUTE = 60_000L;
    private static final long HOUR = 60 * MINUTE;
    private static final long DAY = 24 * HOUR;

    /** Noon UTC two days ago. Every recovery and deployment below lands on that one day. */
    private static long noonTwoDaysAgo() {
        return LocalDate.now(ZoneOffset.UTC).minusDays(2).atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli();
    }

    /** A failed build and the fix, which starts at {@code fix} and ends {@code ms} after the failure started. */
    private void recovery(String job, long fix, long ms) {
        store.insertBuild(job, 1, fix + MINUTE - ms, MINUTE, "FAILURE", "SCM", "main");
        store.insertBuild(job, 2, fix, MINUTE, "SUCCESS", "SCM", "main");
    }

    /** A deployment that starts at {@code start} and ends {@code ms} after its commit. */
    private void deployment(String job, long start, long ms) {
        long id = store.insertBuild(job, 1, start, MINUTE, "SUCCESS", "SCM", "main");
        store.insertCommit(id, "c-" + job, "dev@test.com", start + MINUTE - ms);
    }

    private DoraCalculator.Day dayOf(long at) {
        return calc.dailyMetrics(at - 5 * DAY, System.currentTimeMillis(), ".*", ZoneOffset.UTC)
                .get(Instant.ofEpochMilli(at).atZone(ZoneOffset.UTC).toLocalDate());
    }

    @Test
    void recoveryTimeIsTheMedianOfTheRecoveries() {
        long fix = noonTwoDaysAgo();
        recovery("r1", fix, 10 * MINUTE);
        recovery("r2", fix, 20 * MINUTE);
        recovery("r3", fix, 30 * HOUR);

        DoraCalculator.DoraMetric m = calc.medianTimeToRestore(fix - 5 * DAY, System.currentTimeMillis(), ".*");
        assertEquals(20 * MINUTE, m.rawValue, 0.0, "the middle one of three, where the mean is 10.2h");
        assertEquals("20m 0s", m.displayValue);
        assertEquals(DoraCalculator.DoraBand.ELITE, m.band, "20 minutes is under the hour Elite needs");
        assertEquals(20 * MINUTE, (long) dayOf(fix).restoreTimeMs(), "the day's figure is the median too");
    }

    @Test
    void leadTimeIsTheMedianForThePeriodAndTheDay() {
        long start = noonTwoDaysAgo();
        deployment("l1", start, HOUR);
        deployment("l2", start, 2 * HOUR);
        deployment("l3", start, 20 * DAY);

        DoraCalculator.DoraMetric m = calc.leadTimeForChanges(start - 5 * DAY, System.currentTimeMillis(), ".*");
        assertEquals(2 * HOUR, m.rawValue, 0.0, "the middle one of three, where the mean is 6.7d");
        assertEquals("2.0h", m.displayValue);
        assertEquals(DoraCalculator.DoraBand.ELITE, m.band, "2 hours is under the day Elite needs");
        assertEquals(2 * HOUR, (long) dayOf(start).leadTimeMs(), "the day's figure is the median too");
    }

    @Test
    void anEvenCountTakesTheMeanOfTheMiddleTwo() {
        long fix = noonTwoDaysAgo();
        recovery("e1", fix, 10 * MINUTE);
        recovery("e2", fix, 20 * MINUTE);
        recovery("e3", fix, 40 * MINUTE);
        recovery("e4", fix, 30 * HOUR);

        DoraCalculator.DoraMetric m = calc.medianTimeToRestore(fix - 5 * DAY, System.currentTimeMillis(), ".*");
        assertEquals(30 * MINUTE, m.rawValue, 0.0, "20m and 40m in the middle, where the mean is 7.8h");
        assertEquals("30m 0s", m.displayValue);
        assertEquals(30 * MINUTE, (long) dayOf(fix).restoreTimeMs());
    }

    @Test
    void theMeanOfTheMiddleTwoIsRoundedToTheNearestMillisecond() {
        long at = noonTwoDaysAgo();
        recovery("h1", at, 10 * MINUTE);
        recovery("h2", at, 10 * MINUTE + 1);
        deployment("h3", at, HOUR);
        deployment("h4", at, HOUR + 1);

        long now = System.currentTimeMillis();
        assertEquals(10 * MINUTE + 1, calc.medianTimeToRestore(at - 5 * DAY, now, "h1|h2").rawValue, 0.0,
                "half a millisecond rounds up");
        assertEquals(HOUR + 1, calc.leadTimeForChanges(at - 5 * DAY, now, "h3|h4").rawValue, 0.0);
        DoraCalculator.Day day = dayOf(at);
        assertEquals(10 * MINUTE + 1, (long) day.restoreTimeMs(), "the day rounds the same way");
        assertEquals(HOUR + 1, (long) day.leadTimeMs());
    }

    @Test
    void aLeadTimeOfZeroShowsAsZero() {
        long start = noonTwoDaysAgo();
        deployment("z1", start, 0);

        DoraCalculator.DoraMetric m = calc.leadTimeForChanges(start - 5 * DAY, System.currentTimeMillis(), ".*");
        assertEquals("0s", m.displayValue, "a commit made as the deployment ended has a lead time of 0, not none");
        assertEquals(DoraCalculator.DoraBand.ELITE, m.band);
        assertEquals(0.0, m.rawValue, 0.0);
    }

    /** Build {@code number} of {@code job}, a deployment that starts at {@code start} and ends {@code ms} after its commit. */
    private void deployment(String job, int number, long start, long ms) {
        long id = store.insertBuild(job, number, start, MINUTE, "SUCCESS", "SCM", "main");
        store.insertCommit(id, "c-" + job + "-" + number, start + MINUTE - ms);
    }

    @Test
    void aPeriodOfMostlyNegativeLeadTimesIsNeverNegativeOrElite() {
        long start = noonTwoDaysAgo();
        deployment("skew", 1, start, -10 * MINUTE);
        deployment("skew", 2, start + HOUR, -5 * MINUTE);
        deployment("skew", 3, start + 2 * HOUR, 10 * DAY);

        long now = System.currentTimeMillis();
        long firstTwo = start + 90 * MINUTE;
        DoraCalculator forJob = new DoraCalculator(store, null, Collections.emptySet()).forJob("skew");
        for (DoraCalculator c : new DoraCalculator[] {calc, forJob}) {
            DoraCalculator.DoraMetric m = c.leadTimeForChanges(start - 5 * DAY, now, ".*");
            assertEquals(10 * DAY, m.rawValue, 0.0, "the one lead time of 0 or more, where the median of all three is -5m");
            assertEquals("10.0d", m.displayValue);
            assertEquals(DoraCalculator.DoraBand.MEDIUM, m.band);

            DoraCalculator.DoraMetric none = c.leadTimeForChanges(start - 5 * DAY, firstTwo, ".*");
            assertEquals("N/A", none.displayValue, "two commits dated after their deployments ended give no lead time");
            assertEquals(DoraCalculator.DoraBand.NONE, none.band);
        }
    }

    @Test
    void aDayWithOnlyNegativeLeadTimesHasNoDayFigure() {
        long start = noonTwoDaysAgo();
        deployment("ahead1", start, -5 * MINUTE);
        deployment("ahead2", start, -20 * MINUTE);

        DoraCalculator.Day day = dayOf(start);
        assertEquals(2, day.deployments(), "both deployments still count");
        assertNull(day.leadTimeMs(), "commits dated after their deployments ended give the day no lead time");
    }
}
