package io.jenkins.plugins.dorametrics.rankings;

import io.jenkins.plugins.dorametrics.JobFilter;
import io.jenkins.plugins.dorametrics.JobVisibility;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.store.JobScope;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.MetricsStore.BuildRecord;
import io.jenkins.plugins.dorametrics.util.DurationFormatter;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Ranks pipelines and stages. Slowest and most failing come from SQL aggregates, most improved
 * and flakiest from the build rows grouped by job.
 */
public class PipelineRanker {

    private final MetricsStore store;
    // The jobs every ranking covers, resolved once per ranker.
    private final JobScope scope;

    public PipelineRanker() {
        this(MetricsStore.getInstance());
    }

    /** Constructor for testing. */
    public PipelineRanker(MetricsStore store) {
        this(store, JobVisibility.scopeForCurrentUser(DoraGlobalConfiguration.get(), store));
    }

    /** Constructor with an explicit set of jobs to leave out. */
    public PipelineRanker(MetricsStore store, Set<String> excludedJobs) {
        this(store, JobScope.excluding(excludedJobs));
    }

    private PipelineRanker(MetricsStore store, JobScope scope) {
        this.store = store;
        this.scope = scope;
    }

    public List<RankedPipeline> slowestPipelines(long fromMs, long toMs, int limit) {
        List<MetricsStore.JobStats> stats = store.getJobStats(fromMs, toMs, limit, "avg_dur DESC", scope);
        List<RankedPipeline> ranked = new ArrayList<>();
        for (MetricsStore.JobStats s : stats) {
            ranked.add(new RankedPipeline(s.jobName, s.avgDurationMs,
                    DurationFormatter.format((long) s.avgDurationMs), s.buildCount));
        }
        return ranked;
    }

    public List<RankedPipeline> mostFailingPipelines(long fromMs, long toMs, int limit) {
        List<MetricsStore.JobStats> stats = store.getJobStats(fromMs, toMs, limit, "failure_rate DESC", scope);
        List<RankedPipeline> ranked = new ArrayList<>();
        for (MetricsStore.JobStats s : stats) {
            if (s.failureCount == 0) continue; // never failed
            double failureRate = s.buildCount > 0 ? (double) s.failureCount / s.buildCount * 100 : 0;
            ranked.add(new RankedPipeline(s.jobName, failureRate,
                    String.format(Locale.ROOT, "%.1f%%", failureRate), s.buildCount));
        }
        ranked.sort((a, b) -> Double.compare(b.value, a.value));
        return ranked.stream().limit(limit).collect(Collectors.toList());
    }

    public List<RankedPipeline> mostImproved(long currentFrom, long currentTo,
                                              long previousFrom, long previousTo, int limit) {
        Map<String, List<BuildRecord>> current = groupByJob(currentFrom, currentTo);
        Map<String, List<BuildRecord>> previous = groupByJob(previousFrom, previousTo);
        List<RankedPipeline> ranked = new ArrayList<>();

        for (Map.Entry<String, List<BuildRecord>> entry : current.entrySet()) {
            String jobName = entry.getKey();
            List<BuildRecord> before = previous.get(jobName);
            if (before == null) continue;

            double currentAvg = entry.getValue().stream()
                    .mapToLong(b -> b.durationMs).average().orElse(0);
            double previousAvg = before.stream()
                    .mapToLong(b -> b.durationMs).average().orElse(0);
            if (previousAvg <= 0) continue;

            double improvement = ((previousAvg - currentAvg) / previousAvg) * 100;
            if (improvement <= 0) continue; // slower or unchanged is not an improvement
            ranked.add(new RankedPipeline(jobName, improvement,
                    String.format(Locale.ROOT, "%+.1f%%", -improvement), entry.getValue().size()));
        }

        ranked.sort((a, b) -> Double.compare(b.value, a.value));
        return ranked.stream().limit(limit).collect(Collectors.toList());
    }

    public List<RankedPipeline> flakiestPipelines(long fromMs, long toMs, int limit) {
        Map<String, List<BuildRecord>> byJob = groupByJob(fromMs, toMs);
        List<RankedPipeline> ranked = new ArrayList<>();

        for (Map.Entry<String, List<BuildRecord>> entry : byJob.entrySet()) {
            List<BuildRecord> builds = entry.getValue();
            if (builds.size() < 3) continue;

            builds.sort(Comparator.comparingLong(b -> b.timestamp));
            int transitions = 0;
            for (int i = 1; i < builds.size(); i++) {
                if (!builds.get(i).result.equals(builds.get(i - 1).result)) {
                    transitions++;
                }
            }

            double flakyScore = (double) transitions / (builds.size() - 1) * 100;
            if (transitions == 0) continue; // never flipped, so not flaky at all
            ranked.add(new RankedPipeline(entry.getKey(), flakyScore,
                    String.format(Locale.ROOT, "%.0f%% transitions", flakyScore), builds.size()));
        }

        ranked.sort((a, b) -> Double.compare(b.value, a.value));
        return ranked.stream().limit(limit).collect(Collectors.toList());
    }

    public List<RankedStage> slowestStages(long fromMs, long toMs, int limit) {
        List<MetricsStore.StageStats> stats = store.getStageStats(fromMs, toMs, limit, "avg_dur DESC", scope);
        List<RankedStage> ranked = new ArrayList<>();
        for (MetricsStore.StageStats s : stats) {
            ranked.add(new RankedStage(s.stageName, s.avgDurationMs,
                    DurationFormatter.format((long) s.avgDurationMs), s.totalRuns));
        }
        return ranked;
    }

    public List<RankedStage> mostFailingStages(long fromMs, long toMs, int limit) {
        List<MetricsStore.StageStats> stats = store.getStageStats(fromMs, toMs, limit, "failure_rate DESC", scope);
        List<RankedStage> ranked = new ArrayList<>();
        for (MetricsStore.StageStats s : stats) {
            if (s.failureCount == 0) continue; // never failed
            double failureRate = s.totalRuns > 0 ? (double) s.failureCount / s.totalRuns * 100 : 0;
            ranked.add(new RankedStage(s.stageName, failureRate,
                    String.format(Locale.ROOT, "%.1f%%", failureRate), s.totalRuns));
        }
        ranked.sort((a, b) -> Double.compare(b.value, a.value));
        return ranked.stream().limit(limit).collect(Collectors.toList());
    }

    private static boolean finishedWithAResult(BuildRecord build) {
        return "SUCCESS".equals(build.result) || "UNSTABLE".equals(build.result) || "FAILURE".equals(build.result);
    }

    /**
     * An aborted or skipped run says nothing about how long the pipeline takes or whether it
     * passes, so only runs that finished with a result count.
     */
    private Map<String, List<BuildRecord>> groupByJob(long fromMs, long toMs) {
        return store.getAllBuilds(fromMs, toMs, scope).stream()
                .filter(PipelineRanker::finishedWithAResult)
                .collect(Collectors.groupingBy(b -> b.jobName));
    }

    public static class RankedPipeline {
        public final String jobName;
        public final double value;
        public final String displayValue;
        public final int buildCount;

        private static final DateTimeFormatter DELETED_AT_UTC =
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT).withZone(ZoneOffset.UTC);

        private final boolean deleted;

        public RankedPipeline(String jobName, double value, String displayValue, int buildCount) {
            this(jobName, value, displayValue, buildCount, false);
        }

        private RankedPipeline(String jobName, double value, String displayValue, int buildCount, boolean deleted) {
            this.jobName = jobName;
            this.value = value;
            this.displayValue = displayValue;
            this.buildCount = buildCount;
            this.deleted = deleted;
        }

        /**
         * This row as the kept history of a deleted job. Only the filter that let the row through
         * for that reason calls this. The name alone cannot tell, because a live branch job's name
         * may hold the marker too.
         */
        public RankedPipeline asDeleted() {
            return new RankedPipeline(jobName, value, displayValue, buildCount, true);
        }

        /** The kept history of a deleted job, which has no job page to link to. */
        public boolean isDeleted() {
            return deleted;
        }

        /** The name to show, which for a deleted job is its name without the marker. */
        public String getName() {
            return deleted ? JobFilter.originalName(jobName) : jobName;
        }

        /**
         * When the plugin set a deleted job's history aside, in milliseconds, or 0 for a live job.
         * That is the first marker's time, the job's own. A folder deleted after the job adds
         * its own marker behind it.
         */
        public long getDeletedAt() {
            int marker = jobName.indexOf(MetricsStore.DELETED_MARKER);
            if (!deleted || marker < 0) {
                return 0;
            }
            int start = marker + MetricsStore.DELETED_MARKER.length();
            int end = jobName.indexOf('@', start);
            try {
                return Long.parseLong(jobName.substring(start, end < 0 ? jobName.length() : end));
            } catch (NumberFormatException e) {
                return 0;
            }
        }

        /** The deleted tag as the page shows it without its script, in UTC. */
        public String getDeletedLabel() {
            long at = getDeletedAt();
            return at > 0 ? "deleted " + DELETED_AT_UTC.format(Instant.ofEpochMilli(at)) + " UTC" : "deleted";
        }
    }

    public static class RankedStage {
        public final String stageName;
        public final double value;
        public final String displayValue;
        public final int occurrences;

        public RankedStage(String stageName, double value, String displayValue, int occurrences) {
            this.stageName = stageName;
            this.value = value;
            this.displayValue = displayValue;
            this.occurrences = occurrences;
        }
    }
}
