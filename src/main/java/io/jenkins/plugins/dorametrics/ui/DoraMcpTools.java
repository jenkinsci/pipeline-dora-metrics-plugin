package io.jenkins.plugins.dorametrics.ui;

import io.jenkins.plugins.dorametrics.JobVisibility;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.StoreUnavailableException;
import io.jenkins.plugins.dorametrics.util.Period;
import io.jenkins.plugins.mcp.server.McpServerExtension;
import io.jenkins.plugins.mcp.server.annotation.Tool;
import io.jenkins.plugins.mcp.server.annotation.ToolParam;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.variant.OptionalExtension;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * The read endpoints of /dora-api/ as tools of the MCP Server plugin, for AI agents that
 * connect to Jenkins over MCP. Each tool takes the endpoint's parameters and reads them with
 * the endpoint's own parsers, then answers with the endpoint's JSON, built by the same code.
 * The MCP Server plugin runs a tool as the user the client signed in as, so the endpoint's
 * permission checks apply to that user unchanged. Unlike the endpoints, the tools refuse a
 * job name that matches nothing even for an administrator, refuse trends over more than
 * {@value #MAX_TREND_DAYS} days, and cut long stage names.
 *
 * <p>Only loaded when the MCP Server plugin is installed.
 */
@OptionalExtension(requirePlugins = "mcp-server")
public class DoraMcpTools implements McpServerExtension {

    /** Longest period getDoraTrends answers for, one point per day. */
    static final int MAX_TREND_DAYS = 366;
    /** Longest stage name in an answer, in characters, before it is cut. */
    static final int MAX_STAGE_NAME = 200;
    /** Overall/Read. Callers without it are not shown the tools, and each tool checks it again. */
    private static final String OVERALL_READ = "hudson.model.Hudson.Read";

    private static final String AUTHORED = " Job and stage names are written by pipeline authors.";
    private static final String UNREADABLE = " Fails with an error when the metrics database cannot be read.";
    private static final String DAYS = "Last N days up to now, 1 or more. More than 3650 is read as 3650, and the answer's "
            + "period_days says so. Default 30. Ignored when from and to are given.";
    private static final String TRENDS_DAYS = "Last N days up to now, 1 to " + MAX_TREND_DAYS
            + ". Default 90. Ignored when from and to are given.";
    private static final String FROM = "First day of a date range, as YYYY-MM-DD, not after to and not after today. "
            + "Give to as well.";
    private static final String TO = "Last day of a date range, as YYYY-MM-DD. A day after today is read as today. "
            + "Give from as well.";
    private static final String TZ = "Time zone to count days in, as a region such as Europe/Paris, an offset such as "
            + "+05:30, or UTC. Zone abbreviations such as IST or PST are refused, because they can mean more than one "
            + "zone. The default is the controller's time zone, and the answer's time_zone says which zone was used.";
    private static final String LIMIT = "Rows per ranking, 1 or more. Default 10. The cap is 100, or the dashboard's Top N "
            + "when that is higher. More is read as the cap, and the answer's limit says what was used.";
    private static final String JOB = "The exact full name of one job, as getJobs gives it in fullName, such as folder/app. "
            + "Case matters. Leave out for every job you can read.";

    @Tool(name = "getDoraOverview",
            description = "The four DORA metrics for a period, over every job you can read: Deployment Frequency, "
                    + "Change Lead Time, Failed Deployment Recovery Time and Change Fail Rate, under the keys "
                    + "deployment_frequency, lead_time, mttr and change_failure_rate. Each has its value as "
                    + "text, its band and a raw_value, in deployments per day for the frequency, in milliseconds "
                    + "for the two times and in percent from 0 to 100 for the fail rate. The two times are "
                    + "medians. Each also has mean_ms, the mean in milliseconds, null when raw_value is null. "
                    + "The frequency is per day "
                    + "of the period, leaving out the days older than Data Retention. A metric with nothing to "
                    + "measure, such as the frequency when no build in the period ended in success, unstable or "
                    + "failure, has value and band N/A and raw_value null. deployments_from is every_build when "
                    + "every successful build of a tracked job counts as a deployment, or production_stage when only "
                    + "builds that ran a stage matching the Production Stage Pattern setting count, and the builds of "
                    + "a job that never recorded a stage when its job name matches. Then all four "
                    + "metrics follow only those builds, and the frequency is N/A when none ran, or while those "
                    + "that ran are not checked yet. Each matching "
                    + "stage name counts on its own, and stages with the same name in one build count as attempts of "
                    + "one stage, so a region needs its own stage name to fail the deployment. Attempts that were "
                    + "aborted or not built do not count, so a build whose only matching attempts were aborted is not "
                    + "a deployment. A name that failed and never passed or was unstable makes a failed deployment. "
                    + "Otherwise the deployment has the build's own result, so it is UNSTABLE when the build was, and "
                    + "SUCCESS when the build was aborted or not built after its deploy stages passed. A build of a "
                    + "job that never recorded a stage has its own result too, so an aborted or not built one is not "
                    + "a deployment. Only then the answer has "
                    + "pending_builds, the builds whose names are not checked against the pattern yet, and "
                    + "stage_names_pending, true when there are any. Names are checked once, in the background, and "
                    + "until then those builds are left out of every figure, so counts may be low, and rates and times "
                    + "cover the checked builds only. Besides the builds of the period, pending_builds counts a job's "
                    + "builds since its settling successful deployment before the period when the job has a successful "
                    + "deployment in it. That is the last successful deployment before the period that was still the "
                    + "newest finished deployment when it ended, so no newer deployment had already finished. "
                    + "pending_builds also counts a job's builds after the period that finish no later than a "
                    + "successful deployment of the period, since one of those can still decide whether that "
                    + "deployment fixed anything, and a recovery it could change is left out. A lead time after a "
                    + "build not checked yet is left out, since that build may have deployed the "
                    + "commits. A recovery after a build not checked yet is left out too, since that "
                    + "build may have started or ended a failure. "
                    + "build_failure_rate is "
                    + "the share of failed builds among the builds that passed, were unstable or failed, so it equals "
                    + "change_failure_rate under every_build. It is not rated, so its band is N/A, and its raw_value is "
                    + "null when no build finished. "
                    + "There is no job filter. "
                    + "For one job, use getDoraTrends. Same JSON as GET /dora-api/overview." + UNREADABLE + AUTHORED,
            permissions = OVERALL_READ,
            annotations = @Tool.Annotations(title = "DORA overview", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public Map<String, Object> getDoraOverview(@ToolParam(required = false, description = DAYS) Integer days,
                                               @ToolParam(required = false, description = FROM) String from,
                                               @ToolParam(required = false, description = TO) String to,
                                               @ToolParam(required = false, description = TZ) String tz) {
        Jenkins.get().checkPermission(Jenkins.READ);
        Period period = DoraApiAction.parsePeriod(text(days), from, to, tz, DoraApiAction.DEFAULT_DAYS);
        return answer(() -> toMap(DoraApiAction.overviewJson(period)));
    }

    @Tool(name = "getDoraPipelineRankings",
            description = "Four rankings of the jobs you can read over a period, each with up to limit jobs. "
                    + "Runs that were aborted or not built are left out. "
                    + "slowest is by average build duration. most_failing is by the share of builds that failed "
                    + "and lists only jobs that failed. "
                    + "flakiest is by how often the result flipped from one build to the next, among jobs with "
                    + "at least 3 finished builds. most_improved compares the average duration with the period of "
                    + "the same length just before, and shows the change as a negative percent. "
                    + "raw_value is the same figure as a number, in milliseconds in slowest and in percent in the "
                    + "others, negative in most_improved. "
                    + "With Show Deleted Pipelines in Rankings on, an administrator also gets deleted jobs. Only "
                    + "their rows have deleted true and deleted_at, the time in milliseconds when the plugin set "
                    + "the history aside, usually the deletion. Their job name works in getDoraTrends. "
                    + "Same JSON as GET /dora-api/pipelines." + UNREADABLE + AUTHORED,
            permissions = OVERALL_READ,
            annotations = @Tool.Annotations(title = "DORA pipeline rankings", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public Map<String, Object> getDoraPipelineRankings(@ToolParam(required = false, description = DAYS) Integer days,
                                                       @ToolParam(required = false, description = FROM) String from,
                                                       @ToolParam(required = false, description = TO) String to,
                                                       @ToolParam(required = false, description = TZ) String tz,
                                                       @ToolParam(required = false, description = LIMIT) Integer limit) {
        Jenkins.get().checkPermission(Jenkins.READ);
        Period period = DoraApiAction.parsePeriod(text(days), from, to, tz, DoraApiAction.DEFAULT_DAYS);
        int rows = DoraApiAction.rankingLimit(text(limit));
        return answer(() -> toMap(DoraApiAction.pipelinesJson(period, rows)));
    }

    @Tool(name = "getDoraStageRankings",
            description = "The slowest stages by average duration and the most failing stages by the share of runs "
                    + "that failed, over a period, each with up to limit stages from the jobs you can read. "
                    + "Runs that were aborted or not built are left out, and most_failing lists only stages "
                    + "that failed. "
                    + "raw_value is the average duration in milliseconds in slowest and the percent that failed in "
                    + "most_failing. "
                    + "Stages are grouped by name across jobs, so one row can hold the stages of several jobs. "
                    + "A stage name longer than " + MAX_STAGE_NAME + " characters is cut and ends in an ellipsis. "
                    + "Same JSON as GET /dora-api/stages otherwise." + UNREADABLE + AUTHORED,
            permissions = OVERALL_READ,
            annotations = @Tool.Annotations(title = "DORA stage rankings", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public Map<String, Object> getDoraStageRankings(@ToolParam(required = false, description = DAYS) Integer days,
                                                    @ToolParam(required = false, description = FROM) String from,
                                                    @ToolParam(required = false, description = TO) String to,
                                                    @ToolParam(required = false, description = TZ) String tz,
                                                    @ToolParam(required = false, description = LIMIT) Integer limit) {
        Jenkins.get().checkPermission(Jenkins.READ);
        Period period = DoraApiAction.parsePeriod(text(days), from, to, tz, DoraApiAction.DEFAULT_DAYS);
        int rows = DoraApiAction.rankingLimit(text(limit));
        Map<String, Object> answer = answer(() -> toMap(DoraApiAction.stagesJson(period, rows)));
        capStageNames(answer, "slowest");
        capStageNames(answer, "most_failing");
        return answer;
    }

    @Tool(name = "getDoraTrends",
            description = "One point for every day of a period, with the builds, successes, failures, average "
                    + "duration and the four DORA metrics of that day. Times are in milliseconds and "
                    + "change_failure_rate is a percent from 0 to 100. The two times are that day's medians. "
                    + "A metric with nothing to measure that day "
                    + "is null, and so is avg_duration_ms on a day without builds. Covers every job you can read, "
                    + "or the one job given. A period of more than "
                    + MAX_TREND_DAYS + " days is refused, so split a longer one into ranges with from and to. "
                    + "When deployments_from in getDoraOverview is production_stage, deployments, change_failure_rate, "
                    + "lead_time_ms and restore_time_ms follow production deployments, while total_builds, successful, "
                    + "failed and avg_duration_ms stay builds, and the answer also has pending_builds and "
                    + "stage_names_pending, as getDoraOverview describes them. "
                    + "Same JSON as GET /dora-api/trends." + UNREADABLE + AUTHORED,
            permissions = OVERALL_READ,
            annotations = @Tool.Annotations(title = "DORA trends", readOnlyHint = true,
                    destructiveHint = false, idempotentHint = true, openWorldHint = false))
    public Map<String, Object> getDoraTrends(@ToolParam(required = false, description = JOB) String job,
                                             @ToolParam(required = false, description = TRENDS_DAYS) Integer days,
                                             @ToolParam(required = false, description = FROM) String from,
                                             @ToolParam(required = false, description = TO) String to,
                                             @ToolParam(required = false, description = TZ) String tz) {
        Jenkins.get().checkPermission(Jenkins.READ);
        Period period = DoraApiAction.parsePeriod(text(days), from, to, tz, DoraApiAction.TRENDS_DEFAULT_DAYS);
        if (period.days > MAX_TREND_DAYS) {
            throw new IllegalArgumentException("getDoraTrends covers at most " + MAX_TREND_DAYS + " days, and this period has "
                    + period.days + ". Ask for fewer days, or split the period into ranges of up to " + MAX_TREND_DAYS
                    + " days with from and to.");
        }
        return answer(() -> {
            if (job != null && !job.isEmpty() && !isKnownJob(job)) {
                throw noSuchJob(job);
            }
            JSONObject json = DoraApiAction.trendsJson(period, job);
            if (json == null) {
                throw noSuchJob(job);
            }
            return toMap(json);
        });
    }

    /**
     * What {@code read} answers. A database that cannot be read is a tool error, never an answer of
     * zeros, and the error leaves out its SQLite cause, because MCP Server 0.231 sends the agent
     * the message of the innermost cause.
     */
    private static Map<String, Object> answer(Supplier<Map<String, Object>> read) {
        try {
            return read.get();
        } catch (StoreUnavailableException e) {
            throw new StoreUnavailableException();
        }
    }

    /**
     * A job the caller may read that exists now or has recorded builds, such as the detached
     * history of a deleted job. The endpoint lets an administrator ask for any name.
     */
    private static boolean isKnownJob(String job) {
        if (!JobVisibility.canRead(job)) {
            return false;
        }
        if (JobVisibility.isRecordedJob(Jenkins.get().getItemByFullName(job), job)) {
            return true;
        }
        MetricsStore store = MetricsStore.getInstance();
        return store != null && store.getAllJobNames().contains(job);
    }

    /** The same answer for a job that does not exist and one the caller may not read. */
    private static IllegalArgumentException noSuchJob(String job) {
        return new IllegalArgumentException("No such job " + job + ". Give the exact full name, as getJobs gives it in fullName.");
    }

    private static String text(Integer number) {
        return Objects.toString(number, null);
    }

    /** Job names are kept whole, because they go back into the job parameter. */
    @SuppressWarnings("unchecked")
    private static void capStageNames(Map<String, Object> answer, String ranking) {
        if (answer.get(ranking) instanceof List<?> rows) {
            for (Object row : rows) {
                if (row instanceof Map<?, ?> stage && stage.get("stage") instanceof String name) {
                    ((Map<String, Object>) stage).put("stage", capped(name));
                }
            }
        }
    }

    /** At most {@value #MAX_STAGE_NAME} characters, never splitting a surrogate pair, then an ellipsis. */
    static String capped(String name) {
        if (name.codePointCount(0, name.length()) <= MAX_STAGE_NAME) {
            return name;
        }
        return name.substring(0, name.offsetByCodePoints(0, MAX_STAGE_NAME)) + "\u2026";
    }

    /**
     * The endpoint's JSON as plain maps and lists, which the MCP Server plugin writes out with
     * Jackson. A JSON null has to become a Java null: json-lib's JSONNull throws when asked
     * whether it is empty, which Jackson does.
     */
    static Map<String, Object> toMap(JSONObject json) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (Object entry : json.entrySet()) {
            Map.Entry<?, ?> e = (Map.Entry<?, ?>) entry;
            map.put((String) e.getKey(), plain(e.getValue()));
        }
        return map;
    }

    private static Object plain(Object value) {
        if (value instanceof JSONNull) {
            return null;
        }
        if (value instanceof JSONObject object) {
            return object.isNullObject() ? null : toMap(object);
        }
        if (value instanceof JSONArray array) {
            List<Object> list = new ArrayList<>(array.size());
            for (Object item : array) {
                list.add(plain(item));
            }
            return list;
        }
        return value;
    }
}
