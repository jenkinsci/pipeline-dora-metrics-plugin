package io.jenkins.plugins.dorametrics.ui;

import hudson.Extension;
import hudson.model.Action;
import hudson.model.Job;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator.DoraMetric;
import io.jenkins.plugins.dorametrics.rankings.PipelineRanker.RankedStage;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.MetricsStore.BuildRecord;
import io.jenkins.plugins.dorametrics.store.StoreUnavailableException;
import io.jenkins.plugins.dorametrics.util.DurationFormatter;
import jenkins.model.TransientActionFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Adds a "DORA Metrics" tab to each job page.
 * Caches build data per request to avoid repeated DB queries.
 */
public class JobMetricsAction implements Action {

    private final Job<?, ?> job;
    private transient List<BuildRecord> cachedBuilds;
    /** Set once a read for this page has failed, so every figure after it is N/A without reading again. */
    private transient boolean storeFailed;

    public JobMetricsAction(Job<?, ?> job) {
        this.job = job;
    }

    @Override
    public String getIconFileName() { return "symbol-bar-chart-outline plugin-ionicons-api"; }

    @Override
    public String getDisplayName() { return "DORA Metrics"; }

    @Override
    public String getUrlName() { return "dora-metrics"; }

    public String getJobName() { return job.getFullName(); }

    /** The last 30 days, or fewer when Data Retention keeps fewer, as every number on the tab covers. */
    public String getPeriodLabel() {
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        int days = config == null ? 30 : Math.min(30, config.getRetentionDays());
        return days == 1 ? "Last day" : "Last " + days + " days";
    }

    /**
     * The job's own page always shows its own numbers, even when the job is
     * disabled and left out of the global metrics.
     */
    private DoraCalculator perJobCalculator() {
        return RequestFigures.get().calculator("job " + job.getFullName(),
                () -> new DoraCalculator(MetricsStore.getInstance(), DoraGlobalConfiguration.get(), java.util.Collections.emptySet())
                        .forJob(job.getFullName()));
    }

    private String jobPattern() {
        return "^" + java.util.regex.Pattern.quote(job.getFullName()) + "$";
    }

    private List<BuildRecord> getBuilds() {
        if (cachedBuilds == null) {
            cachedBuilds = read(() -> MetricsStore.getInstance()
                    .getBuilds(job.getFullName(), thirtyDaysAgo(), now()), Collections.emptyList());
        }
        return cachedBuilds;
    }

    /** What {@code read} gives, or {@code otherwise} once the database could not be read for this page. */
    private <T> T read(Supplier<T> read, T otherwise) {
        if (storeFailed) {
            return otherwise;
        }
        try {
            return read.get();
        } catch (StoreUnavailableException e) {
            // the store has logged why, and index.jelly shows getStoreProblem in place of the figures
            storeFailed = true;
            return otherwise;
        }
    }

    /**
     * What the tab says in place of its figures when the database could not be read for it, or
     * null. The same for every user: it names no file and no SQLite error. index.jelly works out
     * every figure before it asks.
     */
    public String getStoreProblem() {
        return storeFailed ? StoreUnavailableException.MESSAGE : null;
    }

    /**
     * What the tab says about the builds its figures left out because their names are not
     * checked against Production Stage Pattern yet, or null when none were. index.jelly works out
     * every figure before it asks.
     */
    public String getPendingNote() {
        return storeFailed ? null : DoraDashboardAction.pendingNote(perJobCalculator().pendingBuilds());
    }

    /** Whether only builds that ran a production deploy stage are deployments, so N/A can say none ran. */
    public boolean isCountingProductionStages() {
        return RequestFigures.get().stagePattern != null;
    }

    private static DoraMetric notAvailable(String name) {
        return new DoraMetric(name, "N/A", DoraCalculator.DoraBand.NONE, 0);
    }

    public DoraMetric getDeploymentFrequency() {
        return read(() -> perJobCalculator().deploymentFrequency(thirtyDaysAgo(), now(), jobPattern()),
                notAvailable("Deployment Frequency"));
    }

    public DoraMetric getLeadTime() {
        return read(() -> perJobCalculator().leadTimeForChanges(thirtyDaysAgo(), now(), jobPattern()),
                notAvailable("Change Lead Time"));
    }

    public DoraMetric getMedianTimeToRestore() {
        return read(() -> perJobCalculator().medianTimeToRestore(thirtyDaysAgo(), now(), jobPattern()),
                notAvailable("Failed Deployment Recovery Time"));
    }

    public DoraMetric getChangeFailureRate() {
        return read(() -> perJobCalculator().changeFailureRate(thirtyDaysAgo(), now(), jobPattern()),
                notAvailable("Change Fail Rate"));
    }

    public DoraMetric getBuildFailureRate() {
        return isCountingProductionStages()
                ? read(() -> perJobCalculator().buildFailureRate(thirtyDaysAgo(), now(), jobPattern()),
                notAvailable(DoraCalculator.BUILD_FAILURE_RATE))
                : null;
    }

    public List<RankedStage> getSlowestStages() {
        Map<String, List<Long>> stageDurations = new LinkedHashMap<>();

        List<Long> buildIds = getBuilds().stream().map(b -> b.id).collect(java.util.stream.Collectors.toList());
        Map<Long, List<MetricsStore.StageRecord>> stagesByBuild = read(
                () -> MetricsStore.getInstance().getStagesByBuild(buildIds), Collections.emptyMap());
        for (BuildRecord build : getBuilds()) {
            for (MetricsStore.StageRecord stage : stagesByBuild.getOrDefault(build.id, Collections.emptyList())) {
                stageDurations.computeIfAbsent(stage.stageName, k -> new ArrayList<>())
                        .add(stage.durationMs);
            }
        }

        List<RankedStage> ranked = new ArrayList<>();
        for (Map.Entry<String, List<Long>> entry : stageDurations.entrySet()) {
            double avg = entry.getValue().stream().mapToLong(Long::longValue).average().orElse(0);
            ranked.add(new RankedStage(entry.getKey(), avg,
                    DurationFormatter.format((long) avg), entry.getValue().size()));
        }

        ranked.sort((a, b) -> Double.compare(b.value, a.value));
        return ranked.size() > 10 ? ranked.subList(0, 10) : ranked;
    }

    public String getAvgDurationFormatted() {
        double avg = getBuilds().stream().mapToLong(b -> b.durationMs).average().orElse(0);
        return DurationFormatter.format((long) avg);
    }

    public long getTotalBuilds() { return getBuilds().size(); }

    public long getSuccessfulBuilds() {
        return getBuilds().stream().filter(BuildRecord::isSuccess).count();
    }

    public long getFailedBuilds() {
        return getBuilds().stream().filter(BuildRecord::isFailure).count();
    }

    private long now() { return RequestFigures.get().now; }
    private long thirtyDaysAgo() { return now() - (30L * 86400_000); }

    @Extension
    public static class Factory extends TransientActionFactory<Job> {

        @Override
        public Class<Job> type() { return Job.class; }

        /**
         * Only jobs the settings track get the tab. For any other job nothing is recorded, and
         * a page of zeros and N/A would read as if it were being measured.
         */
        @Override
        public Collection<? extends Action> createFor(Job target) {
            DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
            if (config != null && !config.shouldTrackJob(target.getFullName())) {
                return Collections.emptySet();
            }
            return Collections.singleton(new JobMetricsAction(target));
        }
    }
}
