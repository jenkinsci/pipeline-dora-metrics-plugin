package io.jenkins.plugins.dorametrics.ui;

import hudson.Extension;
import hudson.model.RootAction;
import io.jenkins.plugins.dorametrics.JobVisibility;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.collectors.BuildHistoryImporter;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator.DoraMetric;
import io.jenkins.plugins.dorametrics.rankings.PipelineRanker;
import io.jenkins.plugins.dorametrics.rankings.PipelineRanker.RankedPipeline;
import io.jenkins.plugins.dorametrics.store.JobScope;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.MetricsStore.BuildRecord;
import io.jenkins.plugins.dorametrics.store.StoreHealth;
import io.jenkins.plugins.dorametrics.store.StoreUnavailableException;
import io.jenkins.plugins.dorametrics.util.BadParameterException;
import io.jenkins.plugins.dorametrics.util.DurationFormatter;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.kohsuke.stapler.HttpResponse;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.GET;
import org.kohsuke.stapler.verb.POST;

import io.jenkins.plugins.dorametrics.util.Period;
import java.io.IOException;
import java.io.Writer;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import static io.jenkins.plugins.dorametrics.util.JsonValues.orNull;

/**
 * REST API at /dora-api/ for DORA metrics data.
 */
@Extension
public class DoraApiAction implements RootAction {

    private static final Logger LOGGER = Logger.getLogger(DoraApiAction.class.getName());

    /** The period of the overview and the rankings when a request gives none. */
    static final int DEFAULT_DAYS = 30;
    /** The period of the trends when a request gives none. */
    static final int TRENDS_DEFAULT_DAYS = 90;

    @Override
    public String getIconFileName() { return null; }

    @Override
    public String getDisplayName() { return null; }

    @Override
    public String getUrlName() { return "dora-api"; }

    /**
     * Starts a build history import. Administer only, and POST only, because it writes.
     * Returns immediately: the import runs on Jenkins' own executor, and the caller polls
     * {@link #doImportStatus()} for the counters.
     */
    @POST
    public HttpResponse doImportHistory() {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);

        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        int days = BuildHistoryImporter.resolveDays(config);

        // startAsync takes the slot before it returns, so the caller's first status poll
        // cannot see "not running" and mistake the previous run's counters for this one.
        if (!BuildHistoryImporter.startAsync(days)) {
            return new org.kohsuke.stapler.json.JsonHttpResponse(statusJson("An import is already running"), 200);
        }

        JSONObject json = new JSONObject();
        json.put("started", true);
        json.put("days", days);
        return new org.kohsuke.stapler.json.JsonHttpResponse(json, 200);
    }

    /**
     * Counters for the running or most recent import. Administer only, and deliberately
     * counters only: it exposes no job names or build data.
     */
    @GET
    public HttpResponse doImportStatus() {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        return new org.kohsuke.stapler.json.JsonHttpResponse(statusJson(null), 200);
    }

    private static JSONObject statusJson(String message) {
        JSONObject json = new JSONObject();
        json.put("running", BuildHistoryImporter.isRunning());
        BuildHistoryImporter.Result last = BuildHistoryImporter.getLastResult();
        if (last != null) {
            json.put("jobs", last.jobs);
            json.put("recorded", last.recorded);
            json.put("skipped", last.skipped);
            json.put("failed", last.failed);
            json.put("durationMs", last.durationMs);
            // Without these a run that stopped early, or threw, reads as an ordinary finish.
            json.put("completed", last.completed);
            if (last.error != null) {
                json.put("error", last.error);
            }
        }
        if (message != null) {
            json.put("message", message);
        }
        // whether the import can work at all, and how many builds it has to bring back
        StoreHealth health = MetricsStore.getInstance().health();
        JSONObject database = new JSONObject();
        database.put("readable", health.readOutage() == null);
        database.put("writable", health.writeOutage() == null);
        database.put("builds_not_recorded", health.buildsNotRecorded());
        json.put("database", database);
        return json;
    }

    @GET
    public HttpResponse doOverview(@QueryParameter(value = "days") String daysParam,
                                  @QueryParameter(value = "from") String fromParam,
                                  @QueryParameter(value = "to") String toParam,
                                  @QueryParameter(value = "tz") String tzParam) {
        Jenkins.get().checkPermission(Jenkins.READ);
        Period period = period(daysParam, fromParam, toParam, tzParam, DEFAULT_DAYS);
        return new org.kohsuke.stapler.json.JsonHttpResponse(orUnavailable(() -> overviewJson(period)), 200);
    }

    /*
     * overviewJson, pipelinesJson, stagesJson and trendsJson are the bodies of the read endpoints.
     * DoraMcpTools answers with them too, so both return the same data. The caller checks
     * Overall/Read first; which jobs the current user may see is applied in here.
     */
    static JSONObject overviewJson(Period period) {
        int days = period.days;
        long toMs = period.toMs;
        long fromMs = period.fromMs;
        String pattern = getPattern();

        DoraCalculator calc = RequestFigures.get().calculator("", DoraCalculator::new);
        JSONObject json = new JSONObject();
        json.put("period_days", days);
        json.put("time_zone", period.zone.getId());
        json.put("deployment_frequency", metricToJson(calc.deploymentFrequency(period, pattern)));
        json.put("lead_time", timeToJson(calc.leadTimeForChanges(fromMs, toMs, pattern)));
        json.put("mttr", timeToJson(calc.medianTimeToRestore(fromMs, toMs, pattern)));
        DoraMetric failureRate = calc.changeFailureRate(fromMs, toMs, pattern);
        json.put("change_failure_rate", metricToJson(failureRate));
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        String deploymentsFrom = calc.deploymentsFrom();
        // counting every build, the fail rate is already the build failure rate
        json.put("build_failure_rate", buildRateToJson("every_build".equals(deploymentsFrom)
                ? failureRate : calc.buildFailureRate(fromMs, toMs, pattern)));
        json.put("retention_days", config != null ? config.getRetentionDays() : 365);
        json.put("deployments_from", deploymentsFrom);
        putPending(json, calc);
        return json;
    }

    /**
     * In stage mode, how many builds the figures left out because their names are not checked
     * against Production Stage Pattern yet, and whether there are any.
     */
    private static void putPending(JSONObject json, DoraCalculator calc) {
        if (calc.stagePatternInUse() != null) {
            long pending = calc.pendingBuilds();
            json.put("pending_builds", pending);
            json.put("stage_names_pending", pending > 0);
        }
    }

    @GET
    public HttpResponse doPipelines(@QueryParameter(value = "days") String daysParam,
                                     @QueryParameter(value = "limit") String limitParam,
                                     @QueryParameter(value = "from") String fromParam,
                                     @QueryParameter(value = "to") String toParam,
                                     @QueryParameter(value = "tz") String tzParam) {
        Jenkins.get().checkPermission(Jenkins.READ);
        Period period = period(daysParam, fromParam, toParam, tzParam, DEFAULT_DAYS);
        int limit = limit(limitParam);
        return new org.kohsuke.stapler.json.JsonHttpResponse(orUnavailable(() -> pipelinesJson(period, limit)), 200);
    }

    static JSONObject pipelinesJson(Period period, int limit) {
        long toMs = period.toMs;
        long fromMs = period.fromMs;

        PipelineRanker ranker = new PipelineRanker();
        Jenkins jenkins = Jenkins.get();
        JSONObject json = new JSONObject();
        json.put("period_days", period.days);
        json.put("time_zone", period.zone.getId());
        json.put("limit", limit);
        // Ranked in full and cut after filtering, so filtered rows do not take slots
        json.put("slowest", rankingsToJson(topVisible(ranker.slowestPipelines(fromMs, toMs, Integer.MAX_VALUE), jenkins, limit)));
        json.put("most_failing", rankingsToJson(topVisible(ranker.mostFailingPipelines(fromMs, toMs, Integer.MAX_VALUE), jenkins, limit)));
        json.put("flakiest", rankingsToJson(topVisible(ranker.flakiestPipelines(fromMs, toMs, Integer.MAX_VALUE), jenkins, limit)));
        // against the period of the same length just before this one
        long previousFrom = fromMs - (toMs - fromMs);
        JSONArray improved = rankingsToJson(topVisible(
                ranker.mostImproved(fromMs, toMs, previousFrom, fromMs, Integer.MAX_VALUE), jenkins, limit));
        // the ranker keeps the gain positive to sort on, so negate it to match the text in value
        for (int i = 0; i < improved.size(); i++) {
            JSONObject row = improved.getJSONObject(i);
            row.put("raw_value", -row.getDouble("raw_value"));
        }
        json.put("most_improved", improved);
        return json;
    }

    /** Stage rankings for the period, as the dashboard lists them. */
    @GET
    public HttpResponse doStages(@QueryParameter(value = "days") String daysParam,
                                 @QueryParameter(value = "limit") String limitParam,
                                 @QueryParameter(value = "from") String fromParam,
                                 @QueryParameter(value = "to") String toParam,
                                 @QueryParameter(value = "tz") String tzParam) {
        Jenkins.get().checkPermission(Jenkins.READ);
        Period period = period(daysParam, fromParam, toParam, tzParam, DEFAULT_DAYS);
        int limit = limit(limitParam);
        return new org.kohsuke.stapler.json.JsonHttpResponse(orUnavailable(() -> stagesJson(period, limit)), 200);
    }

    static JSONObject stagesJson(Period period, int limit) {
        PipelineRanker ranker = new PipelineRanker();
        JSONObject json = new JSONObject();
        json.put("period_days", period.days);
        json.put("time_zone", period.zone.getId());
        json.put("limit", limit);
        json.put("slowest", stagesToJson(ranker.slowestStages(period.fromMs, period.toMs, limit)));
        json.put("most_failing", stagesToJson(ranker.mostFailingStages(period.fromMs, period.toMs, limit)));
        return json;
    }

    static JSONArray stagesToJson(List<PipelineRanker.RankedStage> stages) {
        JSONArray arr = new JSONArray();
        for (PipelineRanker.RankedStage s : stages) {
            JSONObject j = new JSONObject();
            j.put("stage", s.stageName);
            j.put("value", s.displayValue);
            j.put("raw_value", s.value);
            j.put("runs", s.occurrences);
            arr.add(j);
        }
        return arr;
    }

    /**
     * One point for every day of the period, in the viewer's time zone when {@code tz} is
     * given. Besides the build counts and durations, each day carries the four DORA metrics
     * for that day, filtered as the dashboard cards are, so a chart can show what they show.
     * A metric with nothing to measure that day is null.
     */
    @GET
    public HttpResponse doTrends(@QueryParameter(value = "days") String daysParam,
                                  @QueryParameter(value = "job") String jobName,
                                  @QueryParameter(value = "from") String fromParam,
                                  @QueryParameter(value = "to") String toParam,
                                  @QueryParameter(value = "tz") String tzParam) {
        Jenkins.get().checkPermission(Jenkins.READ);
        Period period = period(daysParam, fromParam, toParam, tzParam, TRENDS_DEFAULT_DAYS);
        JSONObject json = orUnavailable(() -> trendsJson(period, jobName));
        if (json == null) {
            // Same answer for a job that does not exist and one the user may not read
            return org.kohsuke.stapler.HttpResponses.notFound();
        }
        return new org.kohsuke.stapler.json.JsonHttpResponse(json, 200);
    }

    /**
     * Null when the user may not read the job. An administrator may read any name, so for an
     * administrator a job that does not exist gives a period without builds.
     */
    static JSONObject trendsJson(Period period, String jobName) {
        MetricsStore store = MetricsStore.getInstance();
        boolean singleJob = jobName != null && !jobName.isEmpty();
        if (singleJob && !JobVisibility.canRead(jobName)) {
            return null;
        }
        List<BuildRecord> builds = singleJob
                ? store.getBuilds(jobName, period.fromMs, period.toMs)
                : store.getAllBuilds(period.fromMs, period.toMs,
                        JobVisibility.scopeForCurrentUser(DoraGlobalConfiguration.get(), store));
        Map<LocalDate, List<BuildRecord>> byDate = builds.stream()
                .collect(Collectors.groupingBy(b -> Instant.ofEpochMilli(b.timestamp).atZone(period.zone).toLocalDate()));

        DoraCalculator calc = singleJob
                ? RequestFigures.get().calculator("job " + jobName,
                        () -> new DoraCalculator(store, DoraGlobalConfiguration.get(), java.util.Collections.emptySet()).forJob(jobName))
                : RequestFigures.get().calculator("", DoraCalculator::new);
        String pattern = singleJob ? "^" + java.util.regex.Pattern.quote(jobName) + "$" : getPattern();
        Map<LocalDate, DoraCalculator.Day> dora = calc.dailyMetrics(period.fromMs, period.toMs, pattern, period.zone);

        JSONArray trendData = new JSONArray();
        dora.forEach((date, day) -> {
            List<BuildRecord> dateBuilds = byDate.getOrDefault(date, java.util.Collections.emptyList());
            JSONObject point = new JSONObject();
            point.put("date", date.toString());
            point.put("total_builds", dateBuilds.size());
            point.put("successful", dateBuilds.stream().filter(BuildRecord::isSuccess).count());
            point.put("failed", dateBuilds.stream().filter(BuildRecord::isFailure).count());
            // a day without builds has no duration, not a duration of zero
            Double avgMs = dateBuilds.isEmpty() ? null : dateBuilds.stream().mapToLong(b -> b.durationMs).average().orElse(0);
            point.put("avg_duration_ms", orNull(avgMs));
            // as text in the rankings' format, for the chart tooltip
            point.put("avg_duration", orNull(avgMs == null ? null : DurationFormatter.format(avgMs.longValue())));
            point.put("deployments", day.deployments());
            point.put("change_failure_rate", orNull(day.changeFailureRate()));
            point.put("lead_time_ms", orNull(day.leadTimeMs()));
            point.put("restore_time_ms", orNull(day.restoreTimeMs()));
            trendData.add(point);
        });

        JSONObject json = new JSONObject();
        json.put("period_days", period.days);
        json.put("time_zone", period.zone.getId());
        json.put("job", jobName != null ? jobName : "all");
        json.put("trends", trendData);
        putPending(json, calc);
        return json;
    }

    @GET
    public HttpResponse doExport(@QueryParameter(value = "days") String daysParam,
                                  @QueryParameter(value = "format") String format,
                                  @QueryParameter(value = "from") String fromParam,
                                  @QueryParameter(value = "to") String toParam,
                                  @QueryParameter(value = "tz") String tzParam) {
        Jenkins.get().checkPermission(Jenkins.READ);
        Period period = period(daysParam, fromParam, toParam, tzParam, 90);
        int days = period.days;
        long toMs = period.toMs;
        long fromMs = period.fromMs;

        MetricsStore store = MetricsStore.getInstance();
        JobScope scope = orUnavailable(() -> JobVisibility.scopeForCurrentUser(DoraGlobalConfiguration.get(), store));
        boolean csv = "csv".equalsIgnoreCase(format);
        // written as the builds are read, so a long period is never held in memory
        return new org.kohsuke.stapler.HttpResponse() {
            @Override
            public void generateResponse(org.kohsuke.stapler.StaplerRequest2 req,
                                          org.kohsuke.stapler.StaplerResponse2 rsp,
                                          Object node) throws java.io.IOException, jakarta.servlet.ServletException {
                try {
                    writeExport(store, fromMs, toMs, days, period.zone.getId(), scope, csv, () -> {
                        if (csv) {
                            rsp.setContentType("text/csv;charset=UTF-8");
                            rsp.setHeader("Content-Disposition", "attachment; filename=dora-metrics-export.csv");
                        } else {
                            rsp.setStatus(200);
                            rsp.setContentType("application/json;charset=UTF-8");
                        }
                        return rsp.getWriter();
                    });
                } catch (StoreUnavailableException e) {
                    // nothing has been sent, so the whole answer can still be the error
                    unavailable().generateResponse(req, rsp, node);
                }
            }
        };
    }

    private static final String CSV_HEADER = "job_name,build_number,timestamp,duration_ms,result,trigger_type,branch\n";

    /** Opens the export's answer, its status and headers set. */
    @FunctionalInterface
    interface ExportAnswer {
        Writer open() throws IOException;
    }

    /**
     * Writes the export of the builds in the window as they are read. The answer is opened only
     * when the first page of builds has been read, so a read that fails before that throws
     * {@link StoreUnavailableException} with nothing sent. One that fails on a later page ends the
     * export there, with a warning in the log. A JSON export then lacks its closing brackets, so
     * it does not parse. A CSV export ends after its last complete row.
     */
    static void writeExport(MetricsStore store, long fromMs, long toMs, int days, String zone, JobScope scope,
                            boolean csv, ExportAnswer answer) throws IOException {
        long[] written = {-1};
        Writer[] opened = {null};
        try {
            store.streamAllBuilds(fromMs, toMs, scope, !csv, new MetricsStore.BuildSink() {
                // the user's jobs were worked out when the request started, and every page is a read
                // of its own, so each page asks again whether the user may still read each job
                private final JobVisibility.Recheck recheck = JobVisibility.Recheck.forCurrentUser();

                @Override
                public java.util.function.Predicate<String> jobsTaken() {
                    return recheck.forPage();
                }

                @Override
                public void start(long total) throws IOException {
                    opened[0] = answer.open();
                    opened[0].write(csv ? CSV_HEADER : jsonExportHead(days, zone, total));
                    written[0] = 0;
                }

                @Override
                public void build(BuildRecord b, List<MetricsStore.StageRecord> stages) throws IOException {
                    Writer out = opened[0];
                    if (csv) {
                        // a plain \n on every platform, so the export does not depend on the controller's OS
                        out.write(String.format(Locale.ROOT, "%s,%d,%d,%d,%s,%s,%s",
                                escapeCsv(b.jobName), b.buildNumber, b.timestamp, b.durationMs,
                                escapeCsv(b.result), escapeCsv(b.triggerType),
                                escapeCsv(b.branch != null ? b.branch : "")));
                        out.write('\n');
                    } else {
                        if (written[0] > 0) {
                            out.write(',');
                        }
                        JSONObject j = new JSONObject();
                        j.put("job", b.jobName);
                        j.put("build", b.buildNumber);
                        j.put("timestamp", b.timestamp);
                        j.put("duration_ms", b.durationMs);
                        j.put("result", b.result);
                        j.put("trigger", orNull(b.triggerType));
                        j.put("branch", orNull(b.branch));
                        j.write(out);
                    }
                    written[0]++;
                }
            });
        } catch (StoreUnavailableException e) {
            if (opened[0] == null) {
                throw e;
            }
            // the answer is under way and can no longer become an error, so it stops here, and a
            // JSON export is left without its closing brackets so that it does not parse
            LOGGER.log(Level.WARNING, "The export was cut short after " + written[0] + " builds, reading them failed", e);
            opened[0].close();
            return;
        }
        Writer out = opened[0];
        if (!csv) {
            out.write("]}");
        }
        out.close();
    }

    /**
     * The answer while the database cannot be read: 503, as Jenkins answers while it is not ready,
     * with the same message for every user, which names no file and no SQLite error.
     */
    private static org.kohsuke.stapler.json.JsonHttpResponse unavailable() {
        return new org.kohsuke.stapler.json.JsonHttpResponse(
                new JSONObject().element("error", StoreUnavailableException.MESSAGE), 503);
    }

    /** What {@code read} gives, or a 503 when the database cannot be read, never an empty answer in its place. */
    private static <T> T orUnavailable(Supplier<T> read) {
        try {
            return read.get();
        } catch (StoreUnavailableException e) {
            throw unavailable();
        }
    }

    /** What the JSON export starts with, written by JSONObject as the whole answer would be, up to its builds. */
    private static String jsonExportHead(int days, String zone, long total) {
        JSONObject head = new JSONObject();
        head.put("period_days", days);
        head.put("time_zone", zone);
        head.put("total_builds", total);
        String text = head.toString();
        return text.substring(0, text.length() - 1) + ",\"builds\":[";
    }

    private static Period period(String days, String from, String to, String tz, int defaultDays) {
        try {
            return parsePeriod(days, from, to, tz, defaultDays);
        } catch (BadParameterException e) {
            throw badRequest(e);
        }
    }

    private static int limit(String limitParam) {
        try {
            return rankingLimit(limitParam);
        } catch (BadParameterException e) {
            throw badRequest(e);
        }
    }

    /** Answered as JSON, like the rest of the API, and kept out of the log as an expected input error. */
    private static org.kohsuke.stapler.json.JsonHttpResponse badRequest(BadParameterException e) {
        return new org.kohsuke.stapler.json.JsonHttpResponse(
                new JSONObject().element("error", e.getMessage()).element("parameter", e.parameter), 400);
    }

    /** The period a request asks for, ending now. A value that cannot be used is a {@link BadParameterException}. */
    static Period parsePeriod(String days, String from, String to, String tz, int defaultDays) {
        return Period.of(days, from, to, tz, defaultDays, System.currentTimeMillis());
    }

    /**
     * How many rankings to return. The dashboard asks for its Top N setting, which may be set
     * above the usual cap, and has to get as many rows as it rendered on first load. Below 1, or
     * not a whole number, is a {@link BadParameterException}.
     */
    static int rankingLimit(String limitParam) {
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        int max = Math.max(100, config != null ? config.getDashboardTopN() : 10);
        return DurationFormatter.parseLimit(limitParam, 10, max);
    }

    static String escapeCsv(String value) {
        if (value == null) return "";
        // Prevent CSV injection, full width = + - @ included
        if (startsAFormula(value)) {
            value = "'" + value;
        }
        // A semicolon is a separator too for spreadsheets in many locales, and so is a tab
        if (value.contains(",") || value.contains(";") || value.contains("\t") || value.contains("\"")
                || value.contains("\n") || value.contains("\r")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }

    private static final String FORMULA_START = "=+-@\t\r\n\uFF1D\uFF0B\uFF0D\uFF20";

    /**
     * True when the value starts like a formula, after any leading spaces or control characters
     * too, since a spreadsheet that trims spaces on import reads {@code " =1+1"} as {@code "=1+1"},
     * and one that drops a leading NUL reads the formula after it.
     */
    private static boolean startsAFormula(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (FORMULA_START.indexOf(c) >= 0) {
                return true;
            }
            if (!Character.isWhitespace(c) && !Character.isSpaceChar(c) && !Character.isISOControl(c)) {
                return false;
            }
        }
        return false;
    }

    private static List<RankedPipeline> topVisible(List<RankedPipeline> pipelines, Jenkins jenkins, int limit) {
        return filterVisible(pipelines, jenkins).stream().limit(limit).collect(Collectors.toList());
    }

    /**
     * The ranking rows the current user may see, for the REST and MCP answers and the dashboard's
     * first render alike. A live job the user can read is a plain row. Only a row let through as
     * the kept history of a deleted job is marked deleted. The name cannot tell the two apart,
     * because a branch job's name may hold '@' and even the whole marker.
     */
    static List<RankedPipeline> filterVisible(List<RankedPipeline> pipelines, Jenkins jenkins) {
        List<RankedPipeline> shown = new java.util.ArrayList<>();
        for (RankedPipeline p : pipelines) {
            if (isVisibleItem(jenkins, p.jobName)) {
                shown.add(p);
            } else if (isShownDeletedJob(jenkins, p.jobName)) {
                shown.add(p.asDeleted());
            }
        }
        return shown;
    }

    /** A ranking row links to the job, so the job has to exist and be readable. */
    static boolean isVisibleItem(Jenkins jenkins, String jobName) {
        try {
            return JobVisibility.isReadableJob(jenkins.getItemByFullName(jobName), jobName);
        } catch (org.springframework.security.access.AccessDeniedException e) {
            return false;
        }
    }

    /**
     * The history of a deleted job, with Show Deleted Pipelines in Rankings on, for an
     * administrator. Only history the plugin marked when the job was deleted counts. A name
     * without the marker may be a job that is only missing, not one known to be deleted.
     */
    static boolean isShownDeletedJob(Jenkins jenkins, String jobName) {
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        return config != null && config.isShowDeletedPipelinesInRankings()
                && jenkins.hasPermission(Jenkins.ADMINISTER)
                && jobName.contains(MetricsStore.DELETED_MARKER);
    }

    /**
     * Every tracked job. The job settings, folders included, are already applied through
     * the jobs every calculator is built to cover, so filtering again by the production
     * pattern alone would drop the jobs that only a production folder brings in.
     */
    private static String getPattern() {
        return ".*";
    }

    static JSONObject metricToJson(DoraMetric m) {
        JSONObject j = new JSONObject();
        j.put("name", m.name);
        j.put("value", m.displayValue);
        j.put("band", m.band.label);
        j.put("color", m.band.color);
        // nothing to measure is null, because 0 is a real value for three of the four
        j.put("raw_value", orNull(m.band == DoraCalculator.DoraBand.NONE ? null : m.rawValue));
        return j;
    }

    /**
     * The build failure rate as {@link #metricToJson} gives a metric, with its own name and band
     * N/A, since DORA's bands rate deployments. raw_value is null only when no build finished.
     */
    static JSONObject buildRateToJson(DoraMetric m) {
        JSONObject j = metricToJson(m);
        j.put("name", DoraCalculator.BUILD_FAILURE_RATE);
        j.put("band", DoraCalculator.DoraBand.NONE.label);
        j.put("color", DoraCalculator.DoraBand.NONE.color);
        return j;
    }

    /** A time as {@link #metricToJson} gives it, the median in raw_value, with the mean in mean_ms. */
    static JSONObject timeToJson(DoraMetric m) {
        JSONObject j = metricToJson(m);
        j.put("mean_ms", orNull(m.band == DoraCalculator.DoraBand.NONE ? null : m.meanMs));
        return j;
    }

    static JSONArray rankingsToJson(List<RankedPipeline> rankings) {
        JSONArray arr = new JSONArray();
        for (RankedPipeline r : rankings) {
            JSONObject j = new JSONObject();
            j.put("job", r.jobName);
            j.put("value", r.displayValue);
            j.put("raw_value", r.value);
            j.put("build_count", r.buildCount);
            if (r.isDeleted()) {
                // job is still the recorded name, so it works as trends?job=
                j.put("deleted", true);
                j.put("deleted_at", r.getDeletedAt());
            }
            arr.add(j);
        }
        return arr;
    }
}
