package io.jenkins.plugins.dorametrics.ui;

import hudson.Extension;
import hudson.model.RootAction;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator.DoraMetric;
import io.jenkins.plugins.dorametrics.rankings.PipelineRanker;
import io.jenkins.plugins.dorametrics.rankings.PipelineRanker.RankedPipeline;
import io.jenkins.plugins.dorametrics.rankings.PipelineRanker.RankedStage;
import io.jenkins.plugins.dorametrics.store.StoreUnavailableException;
import jenkins.model.Jenkins;
import org.kohsuke.stapler.Stapler;
import org.kohsuke.stapler.StaplerRequest2;

import java.util.List;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Dashboard UI at /dora-metrics/. Data methods called from Jelly template.
 * API endpoints are handled by {@link DoraApiAction} at /dora-api/.
 */
@Extension
public class DoraDashboardAction implements RootAction {

    @Override
    public String getIconFileName() { return "symbol-bar-chart-outline plugin-ionicons-api"; }

    @Override
    public String getDisplayName() { return "DORA Metrics"; }

    @Override
    public String getUrlName() { return "dora-metrics"; }

    /** Whether the current user may trigger a build history import. Used by index.jelly. */
    @SuppressWarnings("unused") // called from Jelly
    public boolean isCanImport() {
        return Jenkins.get().hasPermission(Jenkins.ADMINISTER);
    }

    // === Dashboard data for Jelly ===

    private static final Logger LOGGER = Logger.getLogger(DoraDashboardAction.class.getName());

    public DoraMetric getDeploymentFrequency() {
        return orNotAvailable("Deployment Frequency",
                () -> new DoraCalculator().deploymentFrequency(thirtyDaysAgo(), now(), getPattern()));
    }

    public DoraMetric getLeadTime() {
        return orNotAvailable("Change Lead Time",
                () -> new DoraCalculator().leadTimeForChanges(thirtyDaysAgo(), now(), getPattern()));
    }

    public DoraMetric getMttr() {
        return orNotAvailable("Failed Deployment Recovery Time",
                () -> new DoraCalculator().meanTimeToRestore(thirtyDaysAgo(), now(), getPattern()));
    }

    public DoraMetric getChangeFailureRate() {
        return orNotAvailable("Change Fail Rate",
                () -> new DoraCalculator().changeFailureRate(thirtyDaysAgo(), now(), getPattern()));
    }

    /**
     * The metric, or N/A when it cannot be worked out. The page still renders, and the reason
     * goes to the log rather than nowhere. Once the database could not be read for this request,
     * every metric is N/A without reading again, and {@link #getStoreProblem()} says why.
     */
    public static DoraMetric orNotAvailable(String name, Supplier<DoraMetric> metric) {
        if (storeFailedThisRequest()) {
            return notAvailable(name);
        }
        try {
            return metric.get();
        } catch (StoreUnavailableException e) {
            // the store has logged why
            storeFailed();
            return notAvailable(name);
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Could not work out " + name + " for the dashboard", e);
            return notAvailable(name);
        }
    }

    private static DoraMetric notAvailable(String name) {
        return new DoraMetric(name, "N/A", DoraCalculator.DoraBand.NONE, 0);
    }

    private static final String STORE_FAILED = DoraDashboardAction.class.getName() + ".storeFailed";

    /** Whether a read of the database failed earlier in this request. */
    static boolean storeFailedThisRequest() {
        StaplerRequest2 req = Stapler.getCurrentRequest2();
        return req != null && req.getAttribute(STORE_FAILED) != null;
    }

    static void storeFailed() {
        StaplerRequest2 req = Stapler.getCurrentRequest2();
        if (req != null) {
            req.setAttribute(STORE_FAILED, Boolean.TRUE);
        }
    }

    /**
     * What the page says in place of its figures when the database could not be read for it, or
     * null. The same for every user: it names no file and no SQLite error. index.jelly works out
     * every figure before it asks.
     */
    public String getStoreProblem() {
        return storeFailedThisRequest() ? StoreUnavailableException.MESSAGE : null;
    }

    public List<RankedPipeline> getSlowestPipelines() {
        return orEmpty("Slowest Pipelines",
                () -> topVisible(new PipelineRanker().slowestPipelines(thirtyDaysAgo(), now(), Integer.MAX_VALUE)));
    }

    public List<RankedPipeline> getMostFailingPipelines() {
        return orEmpty("Most Failing Pipelines",
                () -> topVisible(new PipelineRanker().mostFailingPipelines(thirtyDaysAgo(), now(), Integer.MAX_VALUE)));
    }

    public List<RankedPipeline> getMostImprovedPipelines() {
        return orEmpty("Most Improved Pipelines", () -> {
            long n = now(); long ago = thirtyDaysAgo();
            return topVisible(new PipelineRanker().mostImproved(ago, n, ago - (30L * 86400_000), ago, Integer.MAX_VALUE));
        });
    }

    public List<RankedPipeline> getFlakiestPipelines() {
        return orEmpty("Flakiest Pipelines",
                () -> topVisible(new PipelineRanker().flakiestPipelines(thirtyDaysAgo(), now(), Integer.MAX_VALUE)));
    }

    public List<RankedStage> getSlowestStages() {
        return orEmpty("Slowest Stages", () -> new PipelineRanker().slowestStages(thirtyDaysAgo(), now(), getTopN()));
    }

    public List<RankedStage> getMostFailingStages() {
        return orEmpty("Most Failing Stages", () -> new PipelineRanker().mostFailingStages(thirtyDaysAgo(), now(), getTopN()));
    }

    /**
     * The ranking, or an empty one when it cannot be worked out, with the reason in the log. When
     * the database cannot be read, the page shows N/A in the table and {@link #getStoreProblem()}.
     */
    private static <T> List<T> orEmpty(String name, Supplier<List<T>> ranking) {
        if (storeFailedThisRequest()) {
            return java.util.Collections.emptyList();
        }
        try {
            return ranking.get();
        } catch (StoreUnavailableException e) {
            storeFailed();
            return java.util.Collections.emptyList();
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Could not rank " + name + " for the dashboard", e);
            return java.util.Collections.emptyList();
        }
    }

    /**
     * Convert job full name to Jenkins URL path for drill-down links.
     * e.g. "production/api-gateway" -> "job/production/job/api-gateway"
     */
    public String jobUrl(String jobName) {
        if (jobName == null) return "";
        // Each part is encoded, so a multibranch job such as feature%2Fx stays one path part
        StringBuilder url = new StringBuilder();
        for (String part : jobName.split("/")) {
            if (url.length() > 0) url.append('/');
            url.append("job/").append(hudson.Util.rawEncode(part));
        }
        return url.toString();
    }

    /**
     * Filter out jobs the current user does not have permission to see, with the same filter as
     * the REST answer, which also marks the rows of deleted jobs.
     */
    private List<RankedPipeline> filterVisible(List<RankedPipeline> pipelines) {
        return DoraApiAction.filterVisible(pipelines, Jenkins.get());
    }

    /**
     * The first Top N rows the user can open. Ranked in full and cut afterwards, because rows
     * that are filtered out, such as the history of a deleted job, would otherwise take slots.
     */
    private List<RankedPipeline> topVisible(List<RankedPipeline> ranked) {
        return filterVisible(ranked).stream().limit(getTopN()).collect(Collectors.toList());
    }

    // === Helpers ===

    /**
     * Every tracked job. The job settings, folders included, are already applied through
     * the jobs every calculator is built to cover, so filtering again by the production
     * pattern alone would drop the jobs that only a production folder brings in.
     */
    private String getPattern() {
        return ".*";
    }

    /** How many rows each ranking shows, for the page's script too. */
    public int getTopN() {
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        return config != null ? config.getDashboardTopN() : 10;
    }

    /** How many days of builds are kept, so the page can say when a period reaches past it. */
    public int getRetentionDays() {
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        return config != null ? config.getRetentionDays() : 365;
    }

    private long now() { return System.currentTimeMillis(); }

    private long thirtyDaysAgo() { return now() - (30L * 86400_000); }
}
