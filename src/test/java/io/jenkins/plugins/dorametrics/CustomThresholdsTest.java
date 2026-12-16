package io.jenkins.plugins.dorametrics;

import hudson.util.FormValidation;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator.DoraBand;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator.DoraMetric;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.TestStores;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static io.jenkins.plugins.dorametrics.dora.DoraCalculator.DoraBand.ELITE;
import static io.jenkins.plugins.dorametrics.dora.DoraCalculator.DoraBand.HIGH;
import static io.jenkins.plugins.dorametrics.dora.DoraCalculator.DoraBand.LOW;
import static io.jenkins.plugins.dorametrics.dora.DoraCalculator.DoraBand.MEDIUM;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Band thresholds someone changed. Each metric is put a step to each side of every changed
 * threshold and rated with the defaults and with the changed thresholds, so the band moves
 * where the new threshold is and the default one is not. A threshold that is not a number, or a
 * time too long to count in milliseconds, rates by the default or the cap, and every form check
 * refuses it. Needs no Jenkins: the settings are made without a saved file to load.
 */
class CustomThresholdsTest {

    private static final long MIN = 60_000L;
    private static final long HOUR = 60 * MIN;
    private static final long DAY = 24 * HOUR;

    @TempDir
    Path dir;

    private MetricsStore store;
    private long from;
    private long to;
    private int jobs;

    @BeforeEach
    void setUp() {
        store = TestStores.at(dir);
        // 16 days, so each deploy adds 1/16 a day and every rate below is exact
        to = System.currentTimeMillis() - DAY;
        from = to - 16 * DAY;
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    /** The settings of a fresh install, made without Jenkins, so with no saved file to load. */
    private static DoraGlobalConfiguration settings() {
        return new DoraGlobalConfiguration() {
            @Override
            public synchronized void load() {
            }
        };
    }

    @Test
    void aChangedDeploymentFrequencyThresholdMovesTheBand() {
        DoraGlobalConfiguration changed = settings();
        changed.setDfEliteThreshold(0.5);    // default 1
        changed.setDfHighThreshold(0.25);    // default 0.142
        changed.setDfMediumThreshold(0.125); // default 0.033

        // deploys in the 16 days, the band with the defaults, the band with the thresholds above
        deploys(8, HIGH, ELITE, changed);    // 0.5 a day, Elite is 0.5 or more
        deploys(7, HIGH, HIGH, changed);     // 0.4375
        deploys(4, HIGH, HIGH, changed);     // 0.25, High is 0.25 or more
        deploys(3, HIGH, MEDIUM, changed);   // 0.1875
        deploys(2, MEDIUM, MEDIUM, changed); // 0.125, Medium is 0.125 or more
        deploys(1, MEDIUM, LOW, changed);    // 0.0625
    }

    @Test
    void aChangedLeadTimeThresholdMovesTheBand() {
        DoraGlobalConfiguration changed = settings();
        changed.setLtEliteSeconds(2 * 3600);    // default a day
        changed.setLtHighSeconds(12 * 3600);    // default a week
        changed.setLtMediumSeconds(3 * 86400);  // default 30 days

        // lead time, the band with the defaults, the band with the thresholds above
        leadTime(2 * HOUR - 1, ELITE, ELITE, changed);   // Elite is under 2 hours
        leadTime(2 * HOUR, ELITE, HIGH, changed);
        leadTime(12 * HOUR - 1, ELITE, HIGH, changed);   // High is under 12 hours
        leadTime(12 * HOUR, ELITE, MEDIUM, changed);
        leadTime(3 * DAY - 1, HIGH, MEDIUM, changed);    // Medium is under 3 days
        leadTime(3 * DAY, HIGH, LOW, changed);
    }

    @Test
    void aChangedTimeToRestoreThresholdMovesTheBand() {
        DoraGlobalConfiguration changed = settings();
        changed.setMttrEliteSeconds(10 * 60);     // default an hour
        changed.setMttrHighSeconds(2 * 3600);     // default a day
        changed.setMttrMediumSeconds(12 * 3600);  // default a week

        // time to restore, the band with the defaults, the band with the thresholds above
        restore(10 * MIN - 1, ELITE, ELITE, changed);   // Elite is under 10 minutes
        restore(10 * MIN, ELITE, HIGH, changed);
        restore(2 * HOUR - 1, HIGH, HIGH, changed);     // High is under 2 hours
        restore(2 * HOUR, HIGH, MEDIUM, changed);
        restore(12 * HOUR - 1, HIGH, MEDIUM, changed);  // Medium is under 12 hours
        restore(12 * HOUR, HIGH, LOW, changed);
    }

    @Test
    void aChangedChangeFailureRateThresholdMovesTheBand() {
        DoraGlobalConfiguration changed = settings();
        changed.setCfrElitePercent(12.5);   // default 5
        changed.setCfrHighPercent(25);      // default 10
        changed.setCfrMediumPercent(37.5);  // default 15

        // failed of 16 deployments, the band with the defaults, the band with the thresholds above
        failures(2, MEDIUM, ELITE, changed);  // 12.5%, Elite is 12.5% or less
        failures(3, LOW, HIGH, changed);      // 18.75%
        failures(4, LOW, HIGH, changed);      // 25%, High is 25% or less
        failures(5, LOW, MEDIUM, changed);    // 31.25%
        failures(6, LOW, MEDIUM, changed);    // 37.5%, Medium is 37.5% or less
        failures(7, LOW, LOW, changed);       // 43.75%
    }

    @Test
    void theMediumChangeFailureRateMustBeAPercentage() {
        DoraGlobalConfiguration form = settings();
        assertEquals(FormValidation.Kind.ERROR, form.doCheckCfrMediumPercent("-1").kind);
        assertEquals(FormValidation.Kind.ERROR, form.doCheckCfrMediumPercent("-0.5").kind);
        assertEquals(FormValidation.Kind.ERROR, form.doCheckCfrMediumPercent("100.5").kind);
        assertEquals(FormValidation.Kind.ERROR, form.doCheckCfrMediumPercent("101").kind);
        assertEquals("Must be between 0 and 100", form.doCheckCfrMediumPercent("101").getMessage());
        assertEquals(FormValidation.Kind.ERROR, form.doCheckCfrMediumPercent("abc").kind);
        assertEquals("Must be a number", form.doCheckCfrMediumPercent("abc").getMessage());
        assertEquals(FormValidation.Kind.OK, form.doCheckCfrMediumPercent("0").kind);
        assertEquals(FormValidation.Kind.OK, form.doCheckCfrMediumPercent("15").kind);
        assertEquals(FormValidation.Kind.OK, form.doCheckCfrMediumPercent("37.5").kind);
        assertEquals(FormValidation.Kind.OK, form.doCheckCfrMediumPercent("100").kind);
        assertEquals(FormValidation.Kind.OK, form.doCheckCfrMediumPercent("").kind);
    }

    private static final String[] THRESHOLDS = {"dfEliteThreshold", "dfHighThreshold", "dfMediumThreshold",
            "ltEliteSeconds", "ltHighSeconds", "ltMediumSeconds", "mttrEliteSeconds", "mttrHighSeconds",
            "mttrMediumSeconds", "cfrElitePercent", "cfrHighPercent", "cfrMediumPercent"};

    /** The defaults, in the order of {@link #THRESHOLDS}. */
    private static final String[] DEFAULTS = {"1", "0.142", "0.033", "86400", "604800", "2592000",
            "3600", "86400", "604800", "5", "10", "15"};

    @Test
    void noThresholdCheckTakesWhatIsNotANumber() throws Exception {
        DoraGlobalConfiguration form = settings();
        List<String> wrong = new ArrayList<>();
        for (String field : THRESHOLDS) {
            for (String value : new String[] {"NaN", "Infinity", "-Infinity", "1e400", " NaN "}) {
                FormValidation answer = check(form, field, value);
                if (answer == null) {
                    wrong.add(field + " has no check");
                    break;
                }
                if (answer.kind != FormValidation.Kind.ERROR || !"Must be a number".equals(answer.getMessage())) {
                    wrong.add(field + " [" + value + "] " + answer.kind + " " + answer.getMessage());
                }
            }
        }
        assertEquals(List.of(), wrong);
    }

    @Test
    void everyThresholdCheckTakesItsDefaultAndRefusesWhatTheBandsCannotUse() throws Exception {
        DoraGlobalConfiguration form = settings();
        List<String> wrong = new ArrayList<>();
        for (int i = 0; i < THRESHOLDS.length; i++) {
            String field = THRESHOLDS[i];
            FormValidation byDefault = check(form, field, DEFAULTS[i]);
            if (byDefault == null) {
                wrong.add(field + " has no check");
                continue;
            }
            if (byDefault.kind != FormValidation.Kind.OK) wrong.add(field + " refuses its default " + DEFAULTS[i]);
            if (check(form, field, "").kind != FormValidation.Kind.OK) wrong.add(field + " refuses an empty field");
            if (check(form, field, "-1").kind != FormValidation.Kind.ERROR) wrong.add(field + " takes -1");
            if (field.endsWith("Seconds")) {
                // more seconds than a long can count in milliseconds
                for (String tooLong : new String[] {"1e16", "1e30", "9223372036854775807"}) {
                    FormValidation answer = check(form, field, tooLong);
                    if (answer.kind != FormValidation.Kind.ERROR) wrong.add(field + " takes " + tooLong);
                }
            }
        }
        assertEquals(List.of(), wrong);
    }

    @Test
    void aTimeCheckTakesTheMaximumAndRefusesOneMore() throws Exception {
        DoraGlobalConfiguration form = settings();
        List<String> wrong = new ArrayList<>();
        for (String field : THRESHOLDS) {
            if (!field.endsWith("Seconds")) continue;
            // 9223372036854775 is more than a double holds exactly, so these must be read as whole numbers
            FormValidation atMost = check(form, field, "9223372036854775");
            if (atMost.kind != FormValidation.Kind.OK) wrong.add(field + " refuses the maximum: " + atMost.getMessage());
            FormValidation oneMore = check(form, field, "9223372036854776");
            if (oneMore.kind != FormValidation.Kind.ERROR
                    || !"Must be at most 9223372036854775".equals(oneMore.getMessage())) {
                wrong.add(field + " takes one more than the maximum: " + oneMore.kind);
            }
        }
        assertEquals(List.of(), wrong);
    }

    @Test
    void aMediumChangeFailureRateSetToNaNWithoutTheFormRatesByItsDefault() {
        DoraGlobalConfiguration changed = settings();
        changed.setCfrMediumPercent(Double.NaN);
        failures(2, MEDIUM, MEDIUM, changed);  // 12.5%, Medium is 15% or less by default
    }

    @Test
    void aHighDeploymentFrequencySetToNaNWithoutTheFormRatesByItsDefault() {
        DoraGlobalConfiguration changed = settings();
        changed.setDfHighThreshold(Double.NaN);
        deploys(4, HIGH, HIGH, changed);  // 0.25 a day, High is 0.142 or more by default
    }

    @Test
    void anEliteLeadTimeOfTheLongMaximumDoesNotOverflow() {
        DoraGlobalConfiguration set = settings();
        set.setLtEliteSeconds(Long.MAX_VALUE);
        leadTime(HOUR, ELITE, ELITE, set);
        // a value that reaches the calculator without the setter, as from a subclass
        DoraGlobalConfiguration returned = new DoraGlobalConfiguration() {
            @Override
            public synchronized void load() {
            }

            @Override
            public long getLtEliteSeconds() {
                return Long.MAX_VALUE;
            }
        };
        leadTime(HOUR, ELITE, ELITE, returned);
    }

    @Test
    void aMediumTimeToRestoreOfTheLongMaximumDoesNotOverflow() {
        DoraGlobalConfiguration set = settings();
        set.setMttrMediumSeconds(Long.MAX_VALUE);
        restore(8 * DAY, LOW, MEDIUM, set);  // Medium is under a week by default
        DoraGlobalConfiguration returned = new DoraGlobalConfiguration() {
            @Override
            public synchronized void load() {
            }

            @Override
            public long getMttrMediumSeconds() {
                return Long.MAX_VALUE;
            }
        };
        restore(8 * DAY, LOW, MEDIUM, returned);
    }

    /**
     * Asks the check of a field, found by the name Stapler wires to the form, with only the
     * value filled in. Null when the field has no check.
     */
    private static FormValidation check(DoraGlobalConfiguration form, String field, String value) throws Exception {
        String name = "doCheck" + Character.toUpperCase(field.charAt(0)) + field.substring(1);
        for (Method method : DoraGlobalConfiguration.class.getMethods()) {
            if (method.getName().equals(name)) {
                Object[] args = new Object[method.getParameterCount()];
                args[0] = value;
                return (FormValidation) method.invoke(form, args);
            }
        }
        return null;
    }

    private String nextJob(String metric) {
        return metric + "-" + ++jobs;
    }

    private void deploys(int count, DoraBand withDefaults, DoraBand withChanged, DoraGlobalConfiguration changed) {
        String job = nextJob("deploys");
        for (int i = 1; i <= count; i++) {
            store.insertBuild(job, i, from + i * HOUR, MIN, "SUCCESS", "SCM", "main");
        }
        assertBands(job, count + " deploys", DoraCalculator::deploymentFrequency, withDefaults, withChanged, changed);
    }

    private void leadTime(long leadMs, DoraBand withDefaults, DoraBand withChanged, DoraGlobalConfiguration changed) {
        String job = nextJob("lead");
        long start = from + DAY;
        long id = store.insertBuild(job, 1, start, MIN, "SUCCESS", "SCM", "main");
        store.insertCommit(id, "c1", start + MIN - leadMs);
        assertBands(job, "a lead time of " + leadMs + " ms", DoraCalculator::leadTimeForChanges,
                withDefaults, withChanged, changed);
    }

    private void restore(long restoreMs, DoraBand withDefaults, DoraBand withChanged, DoraGlobalConfiguration changed) {
        String job = nextJob("restore");
        long failed = from + DAY;
        store.insertBuild(job, 1, failed, MIN, "FAILURE", "SCM", "main");
        // the fix starts a minute before it ends, restoreMs after the failure started
        store.insertBuild(job, 2, failed + restoreMs - MIN, MIN, "SUCCESS", "SCM", "main");
        assertBands(job, "a restore of " + restoreMs + " ms", DoraCalculator::medianTimeToRestore,
                withDefaults, withChanged, changed);
    }

    private void failures(int failed, DoraBand withDefaults, DoraBand withChanged, DoraGlobalConfiguration changed) {
        String job = nextJob("failures");
        for (int i = 1; i <= 16; i++) {
            store.insertBuild(job, i, from + i * HOUR, MIN, i <= failed ? "FAILURE" : "SUCCESS", "SCM", "main");
        }
        assertBands(job, failed + " of 16 failed", DoraCalculator::changeFailureRate,
                withDefaults, withChanged, changed);
    }

    @FunctionalInterface
    private interface Metric {
        DoraMetric of(DoraCalculator calculator, long fromMs, long toMs, String jobPattern);
    }

    /** Rates {@code job} with the default thresholds and with {@code changed}. */
    private void assertBands(String job, String figure, Metric metric, DoraBand withDefaults, DoraBand withChanged,
                             DoraGlobalConfiguration changed) {
        DoraMetric byDefault = metric.of(new DoraCalculator(store, settings(), Set.of()), from, to, job);
        assertEquals(withDefaults, byDefault.band, figure + ", " + byDefault.displayValue + ", default thresholds");
        DoraMetric byChanged = metric.of(new DoraCalculator(store, changed, Set.of()), from, to, job);
        assertEquals(withChanged, byChanged.band, figure + ", " + byChanged.displayValue + ", changed thresholds");
    }
}
