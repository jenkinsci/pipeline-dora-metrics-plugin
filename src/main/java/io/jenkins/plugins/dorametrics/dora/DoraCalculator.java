package io.jenkins.plugins.dorametrics.dora;

import io.jenkins.plugins.dorametrics.JobVisibility;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.store.JobScope;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.MetricsStore.BuildRecord;
import io.jenkins.plugins.dorametrics.util.DurationFormatter;
import io.jenkins.plugins.dorametrics.util.Period;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Calculates all four DORA metrics from stored build data.
 * Uses optimized SQL aggregates where possible.
 */
public class DoraCalculator {

    public enum DoraBand {
        // white text on each colour reaches 4.5:1 contrast
        ELITE("Elite", "#116329"),
        HIGH("High", "#1f883d"),
        MEDIUM("Medium", "#9a6700"),
        LOW("Low", "#cf222e"),
        /** Nothing to rate yet, such as no deployments or no failures in the period. */
        NONE("N/A", "#6e7781");

        public final String label;
        public final String color;

        DoraBand(String label, String color) {
            this.label = label;
            this.color = color;
        }
    }

    /** The name the dashboard and the API give the build failure rate. */
    public static final String BUILD_FAILURE_RATE = "Build Failure Rate";

    /** One job's builds from oldest to newest: by start, then by number when they started together. */
    private static final Comparator<BuildRecord> OLDEST_FIRST =
            Comparator.comparingLong((BuildRecord b) -> b.timestamp).thenComparingInt(b -> b.buildNumber);

    private final MetricsStore store;
    private final DoraGlobalConfiguration config;
    // The jobs every calculation covers, resolved once per calculator.
    private final JobScope scope;
    /** Set for a single job's figures, which can then be read by job name rather than by pattern. */
    private String onlyJob;
    /**
     * Production Stage Pattern when only builds that ran a stage matching it are deployments, or
     * null. Read once, so every figure of this calculator follows the same setting even when it
     * is saved while they are worked out.
     */
    private String stagePattern;
    /** The most builds of a period its reads found not checked against the pattern yet. */
    private long pendingInPeriod;
    /** By job, the builds before a period not checked yet that a walk of this calculator read. */
    private final Map<String, Integer> pendingBefore = new java.util.HashMap<>();
    /** By job, the builds after a period not checked yet that a walk of this calculator read. */
    private final Map<String, Integer> pendingAfter = new java.util.HashMap<>();

    public DoraCalculator() {
        this(MetricsStore.getInstance(), DoraGlobalConfiguration.get());
    }

    /** Constructor for testing with injected dependencies. */
    public DoraCalculator(MetricsStore store, DoraGlobalConfiguration config) {
        this(store, config, JobVisibility.scopeForCurrentUser(config, store));
    }

    /** Constructor with an explicit set of jobs to leave out. */
    public DoraCalculator(MetricsStore store, DoraGlobalConfiguration config, Set<String> excludedJobs) {
        this(store, config, JobScope.excluding(excludedJobs));
    }

    /** The counts of production deployments read so far, by period, job pattern and stage pattern. */
    private final java.util.Map<String, long[]> stageCounts = new java.util.HashMap<>();

    private DoraCalculator(MetricsStore store, DoraGlobalConfiguration config, JobScope scope) {
        this.store = store;
        this.config = config;
        this.scope = scope;
        this.stagePattern = DoraGlobalConfiguration.stagePatternInUse(config);
    }

    /**
     * Deployment Frequency: successful deploys per day of the period, leaving out the days older
     * than Data Retention. No builds are left from those days, which is not the same as no deployments.
     * A period with no build that ended in success, unstable or failure has nothing to rate, and is N/A.
     */
    public DoraMetric deploymentFrequency(long fromMs, long toMs, String jobPattern) {
        return deploymentFrequency(fromMs, toMs, jobPattern, (toMs - fromMs) / (double) 86400_000,
                System.currentTimeMillis(), null);
    }

    /**
     * As above, per calendar day of the period, so a range of whole days is divided by exactly its
     * days, a day of 23 or 25 hours included.
     */
    public DoraMetric deploymentFrequency(Period period, String jobPattern) {
        return deploymentFrequency(period, jobPattern, System.currentTimeMillis());
    }

    DoraMetric deploymentFrequency(Period period, String jobPattern, long nowMs) {
        return deploymentFrequency(period.fromMs, period.toMs, jobPattern, period.days, nowMs,
                period.calendarRange ? period.zone : null);
    }

    private DoraMetric deploymentFrequency(long fromMs, long toMs, String jobPattern, double days, long nowMs,
                                          ZoneId calendarZone) {
        if (config != null) {
            // A minute of slack keeps days=N at exactly the days kept.
            long retentionStart = nowMs - config.getRetentionDays() * 86400_000L - 60_000;
            if (fromMs < retentionStart) {
                if (calendarZone == null) {
                    long daysCut = (retentionStart - fromMs + 86400_000 - 1) / 86400_000;
                    fromMs += daysCut * 86400_000;
                    days -= daysCut;
                } else {
                    LocalDate firstDay = Instant.ofEpochMilli(fromMs).atZone(calendarZone).toLocalDate();
                    LocalDate retainedDay = Instant.ofEpochMilli(retentionStart).atZone(calendarZone).toLocalDate();
                    if (retainedDay.atStartOfDay(calendarZone).toInstant().toEpochMilli() < retentionStart) {
                        retainedDay = retainedDay.plusDays(1);
                    }
                    fromMs = retainedDay.atStartOfDay(calendarZone).toInstant().toEpochMilli();
                    days -= ChronoUnit.DAYS.between(firstDay, retainedDay);
                }
            }
        }
        String stagePattern = stagePattern();
        long successCount;
        if (stagePattern == null) {
            successCount = store.countSuccessfulBuilds(fromMs, toMs, jobPattern, scope, branchPattern());
            if (successCount == 0 && store.countFinishedBuilds(fromMs, toMs, jobPattern, scope, branchPattern()) == 0) {
                // no build ended in success, unstable or failure, so nothing to rate, as for the change failure rate
                return new DoraMetric("Deployment Frequency", "N/A", DoraBand.NONE, 0);
            }
        } else {
            long[] deployments = countStageDeployments(fromMs, toMs, jobPattern, stagePattern);
            successCount = deployments[MetricsStore.SUCCESSFUL_DEPLOYMENTS];
            if (deployments[MetricsStore.DEPLOYMENTS] == 0) {
                // no production deploy stage ran, so there is nothing to rate
                return new DoraMetric("Deployment Frequency", "N/A", DoraBand.NONE, 0);
            }
        }
        double frequency = successCount / Math.max(1, days);

        double elite = config != null ? config.getDfEliteThreshold() : 1.0;
        double high = config != null ? config.getDfHighThreshold() : 0.142;
        double medium = config != null ? config.getDfMediumThreshold() : 0.033;

        DoraBand band = frequency >= elite ? DoraBand.ELITE
                : frequency >= high ? DoraBand.HIGH
                : frequency >= medium ? DoraBand.MEDIUM
                : DoraBand.LOW;

        return new DoraMetric("Deployment Frequency", frequencyText(frequency), band, frequency);
    }

    /**
     * Change Lead Time: the median time from commit to deploy, with the mean kept beside it. A lead
     * time of 0 is a real one, so only a period without any is N/A.
     */
    public DoraMetric leadTimeForChanges(long fromMs, long toMs, String jobPattern) {
        long[] leadTimes = leadTimes(fromMs, toMs, jobPattern).stream().mapToLong(row -> row[1]).toArray();

        if (leadTimes.length == 0) {
            return new DoraMetric("Change Lead Time", "N/A", DoraBand.NONE, 0);
        }
        long medianMs = median(leadTimes);

        double ltElite = config != null ? config.getLtEliteSeconds() * 1000.0 : 86400L * 1000;
        double ltHigh = config != null ? config.getLtHighSeconds() * 1000.0 : 604800L * 1000;
        double ltMedium = config != null ? config.getLtMediumSeconds() * 1000.0 : 2592000L * 1000;

        DoraBand band = medianMs < ltElite ? DoraBand.ELITE
                : medianMs < ltHigh ? DoraBand.HIGH
                : medianMs < ltMedium ? DoraBand.MEDIUM
                : DoraBand.LOW;

        return new DoraMetric("Change Lead Time",
                DurationFormatter.format(medianMs), band, medianMs, mean(leadTimes));
    }

    /**
     * The lead times in the window, read by job name when this calculator is for one job. A lead time
     * below zero comes from a commit dated after its build ended, as a skewed clock can give. It is no
     * measurement, so it is left out here, and the period, the days and the mean all go without it.
     */
    private List<long[]> leadTimes(long fromMs, long toMs, String jobPattern) {
        String stagePattern = stagePattern();
        List<long[]> rows;
        if (stagePattern == null) {
            rows = onlyJob != null
                    ? store.leadTimesOfJob(onlyJob, fromMs, toMs, jobPattern, scope, branchPattern())
                    : store.leadTimes(fromMs, toMs, jobPattern, scope, branchPattern());
        } else {
            MetricsStore.LeadTimes leads = onlyJob != null
                    ? store.leadTimesOfJob(onlyJob, fromMs, toMs, jobPattern, scope, branchPattern(), stagePattern)
                    : store.leadTimes(fromMs, toMs, jobPattern, scope, branchPattern(), stagePattern);
            leads.pendingBefore().forEach((job, builds) -> pendingBefore.merge(job, builds, Math::max));
            rows = leads.rows();
        }
        return rows.stream().filter(row -> row[1] >= 0).toList();
    }

    /**
     * Failed Deployment Recovery Time: the median time from the first failure of a run of failures until the build that
     * fixed it finished, with the mean kept beside it. A run of failures that began before the window counts when its fix
     * lands inside the window. One that is still open is not counted: it has no end yet. When only builds that ran a
     * production deploy stage are deployments, it runs over those deployments alone.
     */
    public DoraMetric medianTimeToRestore(long fromMs, long toMs, String jobPattern) {
        long[] restoreTimes = restoreTimes(fromMs, toMs, jobPattern).stream().mapToLong(r -> r[1]).toArray();

        if (restoreTimes.length == 0) {
            return new DoraMetric("Failed Deployment Recovery Time", "N/A", DoraBand.NONE, 0);
        }

        long medianMs = median(restoreTimes);

        double mttrElite = config != null ? config.getMttrEliteSeconds() * 1000.0 : 3600L * 1000;
        double mttrHigh = config != null ? config.getMttrHighSeconds() * 1000.0 : 86400L * 1000;
        double mttrMedium = config != null ? config.getMttrMediumSeconds() * 1000.0 : 604800L * 1000;

        DoraBand band = medianMs < mttrElite ? DoraBand.ELITE
                : medianMs < mttrHigh ? DoraBand.HIGH
                : medianMs < mttrMedium ? DoraBand.MEDIUM
                : DoraBand.LOW;

        return new DoraMetric("Failed Deployment Recovery Time",
                DurationFormatter.format(medianMs), band, medianMs, mean(restoreTimes));
    }

    /**
     * The recoveries {@link #medianTimeToRestore} works out, as {@code [start of the build that ended
     * one, time to restore]}, one for each, in no order.
     */
    public List<long[]> restoreTimes(long fromMs, long toMs, String jobPattern) {
        String stagePattern = stagePattern();
        List<BuildRecord> walked = stagePattern == null
                ? buildsFor(fromMs, toMs, jobPattern)
                : deploymentsFor(fromMs, toMs, jobPattern, stagePattern);
        return restores(walked, fromMs, toMs, jobPattern, stagePattern);
    }

    /**
     * Change Fail Rate: failed deployments as a share of all deployments. Aborted and
     * not-built builds deployed nothing, so they count toward neither. When only builds that ran a
     * production deploy stage are deployments, a build that ran none counts toward neither too.
     */
    public DoraMetric changeFailureRate(long fromMs, long toMs, String jobPattern) {
        String stagePattern = stagePattern();
        if (stagePattern == null) {
            return failureRate("Change Fail Rate", fromMs, toMs, jobPattern);
        }
        long[] deployments = countStageDeployments(fromMs, toMs, jobPattern, stagePattern);
        return rate("Change Fail Rate", deployments[MetricsStore.FAILED_DEPLOYMENTS], deployments[MetricsStore.DEPLOYMENTS]);
    }

    /**
     * The production deployments of a period as the store counts them, read once for each period
     * this calculator is asked about, so the frequency and the fail rate of one request share them,
     * and the builds not checked against the pattern yet noted.
     */
    private long[] countStageDeployments(long fromMs, long toMs, String jobPattern, String stagePattern) {
        String key = fromMs + " " + toMs + " " + jobPattern + " " + stagePattern;
        long[] counts = stageCounts.get(key);
        if (counts == null) {
            counts = store.countStageDeployments(fromMs, toMs, jobPattern, scope, branchPattern(), stagePattern);
            stageCounts.put(key, counts);
        }
        notePending(counts[MetricsStore.PENDING_BUILDS]);
        return counts.clone();
    }

    /**
     * Build Failure Rate: failed builds as a share of the builds that passed, were unstable or
     * failed, which is Change Fail Rate when every successful build is a deployment. The band it
     * carries is that of Change Fail Rate's thresholds, but DORA's bands rate deployments, so the
     * pages and the API do not show it.
     */
    public DoraMetric buildFailureRate(long fromMs, long toMs, String jobPattern) {
        return failureRate(BUILD_FAILURE_RATE, fromMs, toMs, jobPattern);
    }

    private DoraMetric failureRate(String name, long fromMs, long toMs, String jobPattern) {
        long total = store.countFinishedBuilds(fromMs, toMs, jobPattern, scope, branchPattern());
        return rate(name, total == 0 ? 0 : store.countFailedBuilds(fromMs, toMs, jobPattern, scope, branchPattern()), total);
    }

    /** {@code failures} as a share of {@code total}, rated against the Change Fail Rate thresholds. */
    private DoraMetric rate(String name, long failures, long total) {
        if (total == 0) {
            return new DoraMetric(name, "N/A", DoraBand.NONE, 0);
        }
        double rate = (double) failures / total * 100;

        double cfrElite = config != null ? config.getCfrElitePercent() : 5.0;
        double cfrHigh = config != null ? config.getCfrHighPercent() : 10.0;
        double cfrMedium = config != null ? config.getCfrMediumPercent() : 15.0;

        DoraBand band = rate <= cfrElite ? DoraBand.ELITE
                : rate <= cfrHigh ? DoraBand.HIGH
                : rate <= cfrMedium ? DoraBand.MEDIUM
                : DoraBand.LOW;

        return new DoraMetric(name, String.format(Locale.ROOT, "%.1f%%", rate), band, rate);
    }

    /**
     * The builds in the window that the metrics look at: this calculator's exclusions, the job
     * pattern, and the production branches when only those count.
     */
    private List<BuildRecord> buildsFor(long fromMs, long toMs, String jobPattern) {
        List<BuildRecord> builds = onlyJob != null
                ? store.getBuilds(onlyJob, fromMs, toMs)
                : store.getAllBuilds(fromMs, toMs, scope);
        return filtered(builds, jobPattern);
    }

    /**
     * As {@link #buildsFor}, the production deployments in the window, each with its deployment's
     * result, when only builds that ran a production deploy stage are deployments, and the builds
     * not checked against the pattern yet, as PENDING, which it notes.
     */
    private List<BuildRecord> deploymentsFor(long fromMs, long toMs, String jobPattern, String stagePattern) {
        List<BuildRecord> deployments = filtered(store.stageDeployments(onlyJob, fromMs, toMs, scope, stagePattern), jobPattern);
        notePending(deployments.stream().filter(d -> MetricsStore.PENDING.equals(d.result)).count());
        return deployments;
    }

    /** The builds the job pattern and the production branches let through. */
    private List<BuildRecord> filtered(List<BuildRecord> builds, String jobPattern) {
        if (!".*".equals(jobPattern) && jobPattern != null && !builds.isEmpty()) {
            java.util.regex.Pattern job = java.util.regex.Pattern.compile(jobPattern);
            builds = builds.stream()
                    .filter(b -> job.matcher(b.jobName).matches())
                    .collect(Collectors.toList());
        }
        String branchPattern = branchPattern();
        if (branchPattern != null) {
            builds = builds.stream()
                    .filter(b -> MetricsStore.isOnBranch(b, branchPattern))
                    .collect(Collectors.toList());
        }
        return builds;
    }

    /**
     * Every recovery among {@code builds} as {@code [start of the fixing build, time to restore]}:
     * from the first failure of a run of failures until the build that fixed it finished.
     * The tracked builds from each job's settling success up to the window are walked with
     * the builds of the window, in the order they finished and, as on the job page, the
     * newest one decides: a failure that finishes after a newer build has passed opens
     * nothing, and an older build that passes late does not fix a newer failure. Only
     * builds that started after the settling success can change anything, so this gives
     * the recoveries a walk over the whole history gives, wherever the window starts.
     * With a stage pattern the records are production deployments, each with its
     * deployment's result. A build not checked against the pattern yet is neither a
     * failure nor a success, but it may have been either, so every recovery of its job
     * that ends after it does is left out. One that started after the settling success
     * and before the window decides the failure still open at the start, whatever its
     * end, so it counts as ending when the window starts, and every recovery of its job
     * in the window is left out.
     * A build that starts after the window can still finish before a build of the window
     * and decide whether that one fixed anything, so the tracked builds after the window
     * that finish no later than the last successful build of the window are walked too, here
     * only, where they can move the newest success or failure but never count as a fix:
     * a recovery is counted only when its fixing build started inside the window. That
     * gives the same recoveries wherever the window ends, as at its start. One of those
     * builds not checked yet leaves out the recoveries it could change the same way, and
     * counts in {@link #pendingBuilds()}, since it is why they are missing.
     */
    private List<long[]> restores(List<BuildRecord> builds, long fromMs, long toMs, String jobPattern,
                                  String stagePattern) {
        Map<String, List<BuildRecord>> byJob = builds.stream()
                .collect(Collectors.groupingBy(b -> b.jobName));
        MetricsStore.OpenFailures open = store.failureStreaksOpenAt(onlyJob, fromMs, toMs, jobPattern, scope,
                branchPattern(), stagePattern);
        open.pendingBefore().forEach((job, pending) -> pendingBefore.merge(job, pending, Math::max));
        Map<String, Long> pendingEnds = open.firstPendingEnd();
        // per job, the latest end of a successful build of the window that finishes after it:
        // only a pass can be decided by a later build, so a build after the window that
        // finishes later than that decides nothing in it
        Map<String, Long> horizons = new java.util.HashMap<>();
        for (BuildRecord build : builds) {
            long end = build.timestamp + build.durationMs;
            if (end > toMs && build.isSuccess()) {
                horizons.merge(build.jobName, end, Math::max);
            }
        }
        Map<String, List<BuildRecord>> deciding = store.buildsDecidingAfterEnd(horizons, toMs, scope,
                branchPattern(), stagePattern);
        deciding.forEach((job, after) -> {
            int pending = (int) after.stream().filter(b -> MetricsStore.PENDING.equals(b.result)).count();
            if (pending > 0) {
                pendingAfter.merge(job, pending, Math::max);
            }
        });

        List<long[]> restores = new ArrayList<>();
        for (Map.Entry<String, List<BuildRecord>> entry : byJob.entrySet()) {
            List<BuildRecord> jobBuilds = new ArrayList<>(entry.getValue());
            jobBuilds.addAll(open.before().getOrDefault(entry.getKey(), List.of()));
            jobBuilds.addAll(deciding.getOrDefault(entry.getKey(), List.of()));
            jobBuilds.sort(Comparator.comparingLong((BuildRecord b) -> b.timestamp + b.durationMs)
                    .thenComparing(OLDEST_FIRST));
            // earliest start of the failures in the run still open, whenever they began
            Long failureStart = null;
            // one before the window counts as ending when the window starts, whatever its own end
            Long endBefore = pendingEnds.get(entry.getKey());
            Long firstPendingEnd = endBefore == null ? null : Math.min(endBefore, fromMs);
            for (BuildRecord build : jobBuilds) {
                if (MetricsStore.PENDING.equals(build.result)) {
                    long end = build.timestamp + build.durationMs;
                    firstPendingEnd = firstPendingEnd == null ? end : Math.min(firstPendingEnd, end);
                }
            }
            BuildRecord newestFailure = null;
            BuildRecord newestSuccess = null;
            for (BuildRecord build : jobBuilds) {
                if (build.isFailure()) {
                    if (newestSuccess != null && isNewer(newestSuccess, build)) {
                        continue; // a newer build had already passed
                    }
                    failureStart = failureStart == null ? build.timestamp : Math.min(failureStart, build.timestamp);
                    if (newestFailure == null || isNewer(build, newestFailure)) {
                        newestFailure = build;
                    }
                } else if (build.isSuccess()) {
                    if (newestSuccess == null || isNewer(build, newestSuccess)) {
                        newestSuccess = build;
                    }
                    if (failureStart != null && (newestFailure == null || isNewer(build, newestFailure))) {
                        long end = build.timestamp + build.durationMs;
                        if (build.timestamp >= fromMs && build.timestamp <= toMs
                                && (firstPendingEnd == null || end < firstPendingEnd)) {
                            restores.add(new long[] {build.timestamp, end - failureStart});
                        }
                        failureStart = null;
                        newestFailure = null;
                    }
                }
            }
        }
        return restores;
    }

    private static boolean isNewer(BuildRecord a, BuildRecord b) {
        return OLDEST_FIRST.compare(a, b) > 0;
    }

    /**
     * Narrows this calculator's figures that read builds one by one, and its lead time, to one
     * job, read by its name. The job pattern passed alongside still has to match only that job.
     */
    public DoraCalculator forJob(String jobName) {
        this.onlyJob = jobName;
        return this;
    }

    /**
     * Counts deployments with {@code stagePattern}, as {@link DoraGlobalConfiguration#stagePatternInUse}
     * gave it, or with every successful build when it is null, so the figures of one page follow
     * the setting as it was read once for the page.
     */
    public DoraCalculator countingStagesOf(String stagePattern) {
        this.stagePattern = stagePattern;
        return this;
    }

    /** The four metrics for one day, as the cards show them for a whole period. */
    public static final class Day {
        private int deployments;
        private int deploymentAttempts;
        private int failures;
        private final List<Long> leadTimes = new ArrayList<>();
        private final List<Long> restoreTimes = new ArrayList<>();

        public int deployments() {
            return deployments;
        }

        /** Failed deployments as a percentage of deployments, or null with none that day. */
        public Double changeFailureRate() {
            return deploymentAttempts == 0 ? null : failures * 100.0 / deploymentAttempts;
        }

        /** The median lead time of the day, or null with none. */
        public Long leadTimeMs() {
            return leadTimes.isEmpty() ? null : median(leadTimes.stream().mapToLong(Long::longValue).toArray());
        }

        /** The median recovery time of the day, or null with none. */
        public Long restoreTimeMs() {
            return restoreTimes.isEmpty() ? null : median(restoreTimes.stream().mapToLong(Long::longValue).toArray());
        }
    }

    /**
     * The four metrics day by day across the window, every day present, each build counted on
     * the day it started in {@code zone}, with the same filters as the whole-period metrics.
     * When only builds that ran a production deploy stage are deployments, all four follow them.
     */
    public java.util.SortedMap<LocalDate, Day> dailyMetrics(long fromMs, long toMs, String jobPattern, ZoneId zone) {
        java.util.SortedMap<LocalDate, Day> days = new java.util.TreeMap<>();
        LocalDate last = Instant.ofEpochMilli(toMs).atZone(zone).toLocalDate();
        for (LocalDate d = Instant.ofEpochMilli(fromMs).atZone(zone).toLocalDate(); !d.isAfter(last); d = d.plusDays(1)) {
            days.put(d, new Day());
        }
        String stagePattern = stagePattern();
        List<BuildRecord> deployments = stagePattern == null
                ? buildsFor(fromMs, toMs, jobPattern)
                : deploymentsFor(fromMs, toMs, jobPattern, stagePattern);
        for (BuildRecord b : deployments) {
            Day day = days.get(Instant.ofEpochMilli(b.timestamp).atZone(zone).toLocalDate());
            if (day == null) continue;
            if (b.isSuccess()) day.deployments++;
            if (b.isFailure()) day.failures++;
            if (b.isSuccess() || b.isFailure() || "UNSTABLE".equals(b.result)) day.deploymentAttempts++;
        }
        for (long[] lead : leadTimes(fromMs, toMs, jobPattern)) {
            Day day = days.get(Instant.ofEpochMilli(lead[0]).atZone(zone).toLocalDate());
            if (day == null) continue;
            day.leadTimes.add(lead[1]);
        }
        for (long[] restore : restores(deployments, fromMs, toMs, jobPattern, stagePattern)) {
            Day day = days.get(Instant.ofEpochMilli(restore[0]).atZone(zone).toLocalDate());
            if (day == null) continue;
            day.restoreTimes.add(restore[1]);
        }
        return days;
    }

    /**
     * The median of {@code values}, which holds at least one. With an even count it is the mean of
     * the middle two, rounded to the nearest millisecond, half up.
     */
    static long median(long[] values) {
        long[] sorted = values.clone();
        Arrays.sort(sorted);
        int middle = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[middle] : Math.round((sorted[middle - 1] + (double) sorted[middle]) / 2);
    }

    /** The mean of {@code values}, which holds at least one. */
    private static double mean(long[] values) {
        return Arrays.stream(values).average().orElseThrow();
    }

    /**
     * Deploys per day, per week or per month, whichever keeps the number at one or more, so a
     * team deploying monthly does not read "0.0/day" next to a Medium band.
     */
    static String frequencyText(double perDay) {
        if (perDay >= 1 || perDay == 0) {
            return String.format(Locale.ROOT, "%.1f/day", perDay);
        }
        if (perDay * 7 >= 1) {
            return String.format(Locale.ROOT, "%.1f/week", perDay * 7);
        }
        return String.format(Locale.ROOT, "%.1f/month", perDay * 30);
    }

    /**
     * Production Stage Pattern when only builds that ran a stage matching it are deployments, or
     * null when every successful build is one, as it is by default.
     */
    private String stagePattern() {
        return stagePattern;
    }

    /** The pattern this calculator counts deployments with, or null when every successful build is one. */
    public String stagePatternInUse() {
        return stagePattern;
    }

    private void notePending(long builds) {
        pendingInPeriod = Math.max(pendingInPeriod, builds);
    }

    /**
     * How many builds the figures worked out so far left out because they are not checked
     * against Production Stage Pattern yet: those of the period, those before it that a lead
     * time or a recovery could have started from, and those after it that could have decided
     * a recovery in it. They are left out of every figure, so counts may be low, and
     * rates and times cover the checked builds only. 0 outside stage mode.
     */
    public long pendingBuilds() {
        long around = 0;
        for (int builds : pendingBefore.values()) {
            around += builds;
        }
        for (int builds : pendingAfter.values()) {
            around += builds;
        }
        return pendingInPeriod + around;
    }

    /** Where deployments come from with {@code config}: every_build or production_stage. */
    public static String deploymentsFrom(DoraGlobalConfiguration config) {
        return DoraGlobalConfiguration.stagePatternInUse(config) == null ? "every_build" : "production_stage";
    }

    /** Where this calculator's deployments come from, as the overview says it: every_build or production_stage. */
    public String deploymentsFrom() {
        return stagePattern == null ? "every_build" : "production_stage";
    }

    /**
     * The branches that count, or null for all of them. "Track All Branches" off means only
     * builds on a branch matching "Production Branch Pattern" count toward the four metrics.
     */
    private String branchPattern() {
        if (config == null || config.isTrackAllBranches()) {
            return null;
        }
        String pattern = config.getProductionBranchPattern();
        return pattern == null || pattern.isEmpty() ? null : pattern;
    }

    public static class DoraMetric {
        public final String name;
        public final String displayValue;
        public final DoraBand band;
        public final double rawValue;
        /** For the two times, the mean of the times whose median is {@code rawValue}. Null for the others. */
        public final Double meanMs;

        public DoraMetric(String name, String displayValue, DoraBand band, double rawValue) {
            this(name, displayValue, band, rawValue, null);
        }

        public DoraMetric(String name, String displayValue, DoraBand band, double rawValue, Double meanMs) {
            this.name = name;
            this.displayValue = displayValue;
            this.band = band;
            this.rawValue = rawValue;
            this.meanMs = meanMs;
        }
    }
}
