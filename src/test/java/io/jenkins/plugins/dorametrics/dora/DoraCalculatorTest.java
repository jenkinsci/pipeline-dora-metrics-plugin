package io.jenkins.plugins.dorametrics.dora;

import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import hudson.model.FreeStyleProject;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.util.Period;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

@WithJenkins
class DoraCalculatorTest {

    private JenkinsRule j;

    private MetricsStore store;
    private DoraCalculator calc;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
        MetricsStore.setInstance(null);
        store = MetricsStore.getInstance();
        calc = new DoraCalculator();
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

        DoraCalculator.DoraMetric mttr = calc.meanTimeToRestore(now - 700000, now + 1000, ".*");
        assertNotEquals("N/A", mttr.displayValue);
        assertEquals(DoraCalculator.DoraBand.ELITE, mttr.band); // 10 min < 1 hour = Elite
    }

    @Test
    void mttrNoFailures() {
        long now = System.currentTimeMillis();
        store.insertBuild("mttr-ok", 1, now, 5000, "SUCCESS", "SCM", "main");

        DoraCalculator.DoraMetric mttr = calc.meanTimeToRestore(now - 1000, now + 1000, "mttr-ok");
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
    void ignoresDisabledPipelinesWhenConfigured() throws Exception {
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
        DoraCalculator everything = new DoraCalculator();
        assertEquals(42.857, everything.changeFailureRate(from, to, ".*").rawValue, 0.01);
        assertTrue(everything.meanTimeToRestore(from, to, ".*").rawValue > 0);

        config.setIgnoreDisabledPipelines(true);
        DoraCalculator filtered = new DoraCalculator();
        assertEquals(0.0, filtered.changeFailureRate(from, to, ".*").rawValue, 0.001);
        assertEquals(0.0, filtered.meanTimeToRestore(from, to, ".*").rawValue, 0.001);
        assertEquals(3.0 / 30, filtered.deploymentFrequency(from, to, ".*").rawValue, 0.01);
        config.setIgnoreDisabledPipelines(false); // reset
    }

    @Test
    void ignoresDisabledPipelinesForLeadTime() throws Exception {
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
    void deploymentFrequencyLeavesOutDaysPastRetention() {
        DoraGlobalConfiguration.get().setRetentionDays(30);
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
    void aDateRangeStartsAtTheFirstMidnightInsideRetention() {
        DoraGlobalConfiguration.get().setRetentionDays(7);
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
}
