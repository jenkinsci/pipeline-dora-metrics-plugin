package io.jenkins.plugins.dorametrics;

import hudson.Extension;
import hudson.util.FormValidation;
import io.jenkins.plugins.dorametrics.store.GuardedPattern;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.StoreUnavailableException;
import jenkins.model.Jenkins;
import jenkins.model.GlobalConfiguration;
import net.sf.json.JSONObject;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.verb.POST;

import java.util.List;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Global configuration for the Pipeline DORA Metrics plugin.
 */
@Extension
public class DoraGlobalConfiguration extends GlobalConfiguration {

    private static final Logger LOGGER = Logger.getLogger(DoraGlobalConfiguration.class.getName());

    /**
     * Production Stage Pattern when none is set, or when the one set is not a valid regex. It matches
     * a name that says deploy, promote, rollout or ship and also prod, production, prd or live, in any
     * order and any case. It leaves out pre-production, non-production, prod-like and prod mirror,
     * undeploy, pre-deploy and post-deploy, the steps that approve, plan, verify, roll back, register
     * or notify, and product. A name that says release but not deploy does not count, since a step
     * such as Build Production Release builds rather than deploys.
     */
    public static final String DEFAULT_STAGE_PATTERN = "(?is)(?!.*(pre|non)[-_ .]?prod)(?!.*prod(uction)?[-_ ]?(like|mirror))(?!.*\\b(un|pre|post)[-_ ]?deploy)(?!.*\\b(approv|plan\\b|verif|roll[-_ ]?back|registr|notif))(?=.*(deploy|promot|roll[-_ ]?out|\\bship\\b))(?=.*(prod(?!uct(?!ion|ie))|\\bprd\\b|\\blive\\b)).*";
    /** How many matching stage names the check of Production Stage Pattern lists. */
    private static final int STAGES_LISTED = 5;

    private String productionJobPattern = ".*";
    private String excludedJobPattern = "";
    private String productionBranchPattern = "main|master";
    private String productionFolders = "";
    /** Not used. Transient, so a saved value is still read without an old data warning and is not written back. */
    @Deprecated
    private transient String productionJobLabel;
    private boolean trackAllBranches = true;
    /** Checked, only builds that ran a stage matching productionStagePattern are deployments. */
    private boolean deploymentsFromProductionStage;
    private String productionStagePattern = DEFAULT_STAGE_PATTERN;
    private boolean ignoreDisabledPipelines = false;
    private int retentionDays = 365;
    private int historyImportDays = 30;
    /** Set once the first import has run, so a restart does not scan again. */
    private boolean historyImportDone = false;
    private int dashboardTopN = 10;
    private boolean showDeletedPipelinesInRankings = false;

    // External storage export
    private boolean exportEnabled = false;
    private int exportIntervalHours = 24;
    private io.jenkins.plugins.dorametrics.export.ExportStorageConfig exportStorage;

    // DORA band thresholds
    private double dfEliteThreshold = 1.0;
    private double dfHighThreshold = 0.142;
    private double dfMediumThreshold = 0.033;
    // Lead time bands from the 2024 DORA report: Elite under a day, High under a week,
    // Medium under a month, Low beyond that.
    private long ltEliteSeconds = 86400;     // 1 day
    private long ltHighSeconds = 604800;     // 1 week
    private long ltMediumSeconds = 2592000;  // 30 days
    private long mttrEliteSeconds = 3600;
    private long mttrHighSeconds = 86400;
    private long mttrMediumSeconds = 604800;
    private double cfrElitePercent = 5.0;
    private double cfrHighPercent = 10.0;
    private double cfrMediumPercent = 15.0;

    /** The most seconds a time threshold can hold and still be counted in milliseconds. */
    private static final long MAX_THRESHOLD_SECONDS = Long.MAX_VALUE / 1000;

    // Pre-compiled patterns for performance
    private transient Pattern compiledProductionPattern;
    private transient Pattern compiledExcludedPattern;

    public DoraGlobalConfiguration() {
        load();
        moveOldLeadTimeDefaults();
        compilePatterns();
    }

    /**
     * Earlier versions shipped lead time bands one step stricter than DORA's (an hour, a day,
     * a week), and saving the System page writes every field, so most installs have them saved.
     * Saved values that are exactly those old defaults move to the current ones. Anything else
     * was chosen by someone and stays.
     */
    private void moveOldLeadTimeDefaults() {
        if (ltEliteSeconds == 3600 && ltHighSeconds == 86400 && ltMediumSeconds == 604800) {
            ltEliteSeconds = 86400;
            ltHighSeconds = 604800;
            ltMediumSeconds = 2592000;
        }
    }

    /**
     * A hand-edited file, or one saved before the setters checked, can hold a threshold the bands
     * cannot use or a pattern that is not a regex. Each one read goes through its setter, which
     * replaces it and logs a warning.
     */
    @Override
    public synchronized void load() {
        super.load();
        setDfEliteThreshold(getDfEliteThreshold());
        setDfHighThreshold(getDfHighThreshold());
        setDfMediumThreshold(getDfMediumThreshold());
        setLtEliteSeconds(getLtEliteSeconds());
        setLtHighSeconds(getLtHighSeconds());
        setLtMediumSeconds(getLtMediumSeconds());
        setMttrEliteSeconds(getMttrEliteSeconds());
        setMttrHighSeconds(getMttrHighSeconds());
        setMttrMediumSeconds(getMttrMediumSeconds());
        setCfrElitePercent(getCfrElitePercent());
        setCfrHighPercent(getCfrHighPercent());
        setCfrMediumPercent(getCfrMediumPercent());
        setProductionJobPattern(productionJobPattern);
        setExcludedJobPattern(excludedJobPattern);
        setProductionBranchPattern(productionBranchPattern);
        setProductionStagePattern(productionStagePattern);
    }

    public static DoraGlobalConfiguration get() {
        return GlobalConfiguration.all().get(DoraGlobalConfiguration.class);
    }

    @SuppressWarnings("unused") // called from Jelly
    public java.util.List<hudson.model.Descriptor<io.jenkins.plugins.dorametrics.export.ExportStorageConfig>> getExportStorageDescriptors() {
        return jenkins.model.Jenkins.get().getDescriptorList(io.jenkins.plugins.dorametrics.export.ExportStorageConfig.class);
    }

    @Override
    public boolean configure(StaplerRequest2 req, JSONObject json) throws FormException {
        this.productionJobPattern = validateRegex("Production Job Pattern", json.optString("productionJobPattern", ".*"), ".*");
        this.excludedJobPattern = validateRegex("Excluded Job Pattern", json.optString("excludedJobPattern", ""), "");
        this.productionBranchPattern = validateRegex("Production Branch Pattern",
                json.optString("productionBranchPattern", "main|master"), "main|master");
        this.productionFolders = json.optString("productionFolders", "");
        this.trackAllBranches = json.optBoolean("trackAllBranches", true);
        setDeploymentsFromProductionStage(json.optBoolean("deploymentsFromProductionStage", false));
        // the form leaves the pattern out while the box is unchecked, and the pattern saved stays
        if (json.has("productionStagePattern")) {
            setProductionStagePattern(json.optString("productionStagePattern", DEFAULT_STAGE_PATTERN));
        }
        this.ignoreDisabledPipelines = json.optBoolean("ignoreDisabledPipelines", false);
        this.retentionDays = Math.max(1, json.optInt("retentionDays", 365));
        this.historyImportDays = Math.max(1, json.optInt("historyImportDays", 30));
        this.dashboardTopN = Math.max(1, json.optInt("dashboardTopN", 10));
        this.showDeletedPipelinesInRankings = json.optBoolean("showDeletedPipelinesInRankings", false);

        this.exportEnabled = json.optBoolean("exportEnabled", false);
        this.exportIntervalHours = Math.max(1, json.optInt("exportIntervalHours", 24));
        if (json.has("exportStorage")) {
            this.exportStorage = req.bindJSON(io.jenkins.plugins.dorametrics.export.ExportStorageConfig.class, json.getJSONObject("exportStorage"));
        }

        setDfEliteThreshold(number(json, "dfEliteThreshold", 1.0));
        setDfHighThreshold(number(json, "dfHighThreshold", 0.142));
        setDfMediumThreshold(number(json, "dfMediumThreshold", 0.033));
        setLtEliteSeconds(seconds(json, "ltEliteSeconds", 86400));
        setLtHighSeconds(seconds(json, "ltHighSeconds", 604800));
        setLtMediumSeconds(seconds(json, "ltMediumSeconds", 2592000));
        setMttrEliteSeconds(seconds(json, "mttrEliteSeconds", 3600));
        setMttrHighSeconds(seconds(json, "mttrHighSeconds", 86400));
        setMttrMediumSeconds(seconds(json, "mttrMediumSeconds", 604800));
        setCfrElitePercent(number(json, "cfrElitePercent", 5.0));
        setCfrHighPercent(number(json, "cfrHighPercent", 10.0));
        setCfrMediumPercent(number(json, "cfrMediumPercent", 15.0));

        compilePatterns();
        save();
        useStagePattern();
        return true;
    }

    /**
     * A threshold as the form posts it, read with the parse the checks use. Text that is not a
     * number gives the default. NaN and infinity go on to the setter, which replaces them.
     */
    private static double number(JSONObject json, String key, double fallback) {
        String text = json.optString(key, "");
        if (text.trim().isEmpty()) return fallback;
        Double value = parse(text);
        if (value == null) {
            replaced(key, text.trim(), "is not a number", fallback);
            return fallback;
        }
        return value;
    }

    /**
     * A time threshold as the form posts it. NaN and infinity give the default here, as a long
     * cannot hold them. A value too large for a long becomes the long maximum, which the setter caps.
     */
    private static long seconds(JSONObject json, String key, long fallback) {
        String text = json.optString(key, "");
        if (text.trim().isEmpty()) return fallback;
        Long value = wholeSeconds(text);
        if (value == null) {
            replaced(key, text.trim(), "is not a number", fallback);
            return fallback;
        }
        return value;
    }

    /**
     * Seconds as the save stores them, for the save and the check alike. A whole number is read
     * exactly, as a double cannot hold every value up to the maximum. Anything else goes through
     * the parse the checks use, and a fraction is dropped. Null when it is not a finite number.
     */
    private static Long wholeSeconds(String text) {
        if (text == null) return null;
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            Double value = parse(text);
            return value == null || !Double.isFinite(value) ? null : value.longValue();
        }
    }

    /**
     * The rule for a band threshold, whichever way it comes in. A band compares with it, and
     * NaN compares false, so a threshold that is not a number gives the default. Below 0 gives
     * 0, and above the maximum gives the maximum.
     */
    private static double threshold(String key, double value, double fallback, double max) {
        if (!Double.isFinite(value)) {
            replaced(key, value, "is not a number", fallback);
            return fallback;
        }
        if (value < 0) {
            replaced(key, value, "is below 0", 0);
            return 0;
        }
        if (value > max) {
            replaced(key, value, "is above the maximum", max);
            return max;
        }
        return value;
    }

    /** The same rule for a time threshold, whose maximum is the most that can be counted in milliseconds. */
    private static long threshold(String key, long value) {
        if (value < 0) {
            replaced(key, value, "is below 0", 0);
            return 0;
        }
        if (value > MAX_THRESHOLD_SECONDS) {
            replaced(key, value, "is above the maximum", MAX_THRESHOLD_SECONDS);
            return MAX_THRESHOLD_SECONDS;
        }
        return value;
    }

    private static void replaced(String key, Object value, String why, Object used) {
        LOGGER.warning("DORA band threshold " + key + " " + value + " " + why + ", " + used + " is used instead");
    }

    /** The pattern, or the fallback with a warning that names the setting when it is not a valid regex. */
    private static String validateRegex(String setting, String pattern, String fallback) {
        if (pattern == null || pattern.isEmpty()) return fallback;
        try {
            Pattern.compile(pattern);
            return pattern;
        } catch (PatternSyntaxException e) {
            LOGGER.warning(setting + " " + pattern + " is not a valid regular expression, "
                    + (fallback.isEmpty() ? "nothing" : fallback) + " is used instead: " + e.getDescription());
            return fallback;
        }
    }

    private void compilePatterns() {
        try {
            compiledProductionPattern = (productionJobPattern != null && !productionJobPattern.isEmpty())
                    ? Pattern.compile(productionJobPattern) : null;
        } catch (PatternSyntaxException e) {
            compiledProductionPattern = null;
        }
        try {
            compiledExcludedPattern = (excludedJobPattern != null && !excludedJobPattern.isEmpty())
                    ? Pattern.compile(excludedJobPattern) : null;
        } catch (PatternSyntaxException e) {
            compiledExcludedPattern = null;
        }
    }

    // --- Form validation (simple input checks, no data access) ---

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckProductionJobPattern(@QueryParameter String value) {
        return validateRegexField(value, ".*");
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckExcludedJobPattern(@QueryParameter String value) {
        return validateRegexField(value, "nothing");
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckProductionBranchPattern(@QueryParameter String value) {
        return validateRegexField(value, "main|master");
    }

    /**
     * Checks the syntax for anyone who can see the form. While Count Deployments From a Production
     * Stage is unchecked the pattern is not in use, so that is all. Otherwise an administrator is also told which
     * recorded stages the pattern matches, since a stage name is build data of any job.
     */
    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]") // the names need Overall/Administer, checked below
    public FormValidation doCheckProductionStagePattern(@QueryParameter String value,
                                                        @QueryParameter boolean deploymentsFromProductionStage) {
        FormValidation syntax = validateRegexField(value, DEFAULT_STAGE_PATTERN);
        String repeats = syntax.kind == FormValidation.Kind.OK && value != null && !value.isEmpty()
                ? GuardedPattern.repetitionProblem(value) : null;
        if (repeats != null) {
            return FormValidation.error(Character.toUpperCase(repeats.charAt(0)) + repeats.substring(1) + ", "
                    + DEFAULT_STAGE_PATTERN + " would be used instead.");
        }
        if (!deploymentsFromProductionStage || syntax.kind != FormValidation.Kind.OK
                || !Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
            return syntax;
        }
        String pattern = value == null || value.isEmpty() ? DEFAULT_STAGE_PATTERN : value;
        MetricsStore store = MetricsStore.getInstance();
        MetricsStore.StageNameCheck check;
        try {
            check = StageNameCheckThread.check(store, pattern);
        } catch (StoreUnavailableException e) {
            return FormValidation.warning("The recorded stages cannot be read right now.");
        }
        if (check == null) {
            return FormValidation.warning("A check of the pattern is still running, try again shortly.");
        }
        String notes = (check.complete ? "" : " Some recorded stage names are not checked yet.")
                + (store.isStagePatternStuck(pattern) ? " " + STUCK : "");
        if (check.names.isEmpty()) {
            return FormValidation.warning("Matches no recorded stage yet." + notes);
        }
        return notes.isEmpty() ? FormValidation.ok(matchingStagesText(check.names))
                : FormValidation.warning(matchingStagesText(check.names) + notes);
    }

    /** What the check adds when the background check found the pattern stuck on one name. */
    static final String STUCK = "This pattern took more than 10 seconds on one stage name, so the figures stay pending."
            + " Set a simpler one.";

    /** "Matches the recorded stages A, B and C.", naming the first few and counting the rest. */
    static String matchingStagesText(List<String> names) {
        if (names.size() == 1) {
            return "Matches the recorded stage " + names.get(0) + ".";
        }
        List<String> listed = names.subList(0, Math.min(STAGES_LISTED, names.size()));
        int more = names.size() - listed.size();
        return "Matches the recorded stages "
                + (more > 0
                        ? String.join(", ", listed) + " and " + more + " more"
                        : String.join(", ", listed.subList(0, listed.size() - 1)) + " and " + listed.get(listed.size() - 1))
                + ".";
    }

    /**
     * Saving a pattern that is not a valid regex keeps the default instead, so say it
     * before the save rather than leave the change to vanish.
     */
    private static FormValidation validateRegexField(String value, String fallback) {
        if (value == null || value.isEmpty()) return FormValidation.ok();
        try {
            Pattern.compile(value);
            return FormValidation.ok();
        } catch (PatternSyntaxException e) {
            return FormValidation.error("Not a valid regular expression, " + fallback
                    + " would be used instead: " + e.getDescription());
        }
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckRetentionDays(@QueryParameter String value) {
        return validatePositiveInt(value, "Retention days");
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckHistoryImportDays(@QueryParameter String value) {
        return validatePositiveInt(value, "Build history import days");
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckDashboardTopN(@QueryParameter String value) {
        return validatePositiveInt(value, "Dashboard Top N");
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckExportIntervalHours(@QueryParameter String value) {
        return validatePositiveInt(value, "Export interval");
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckCfrElitePercent(@QueryParameter String value) {
        return validatePercent(value);
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckCfrHighPercent(@QueryParameter String value,
                                                @QueryParameter String cfrElitePercent,
                                                @QueryParameter String cfrMediumPercent) {
        FormValidation percent = validatePercent(value);
        if (percent.kind != FormValidation.Kind.OK) return percent;
        return lowerIsBetter(value, cfrElitePercent, cfrMediumPercent, "Change Fail Rate");
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckDfEliteThreshold(@QueryParameter String value) {
        return validateThreshold(value);
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckDfHighThreshold(@QueryParameter String value,
                                                 @QueryParameter String dfEliteThreshold,
                                                 @QueryParameter String dfMediumThreshold) {
        FormValidation threshold = validateThreshold(value);
        Double high = parse(value), elite = parse(dfEliteThreshold), medium = parse(dfMediumThreshold);
        if (threshold.kind != FormValidation.Kind.OK || high == null) return threshold;
        if ((elite != null && elite < high) || (medium != null && high < medium)) {
            return FormValidation.warning("Deployment Frequency bands go from most to fewest deploys a day: Elite, then High, then Medium.");
        }
        return FormValidation.ok();
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckDfMediumThreshold(@QueryParameter String value) {
        return validateThreshold(value);
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckLtEliteSeconds(@QueryParameter String value) {
        return validateSeconds(value);
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckLtHighSeconds(@QueryParameter String value,
                                               @QueryParameter String ltEliteSeconds,
                                               @QueryParameter String ltMediumSeconds) {
        FormValidation seconds = validateSeconds(value);
        if (seconds.kind != FormValidation.Kind.OK) return seconds;
        return lowerIsBetter(value, ltEliteSeconds, ltMediumSeconds, "Change Lead Time");
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckLtMediumSeconds(@QueryParameter String value) {
        return validateSeconds(value);
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckMttrEliteSeconds(@QueryParameter String value) {
        return validateSeconds(value);
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckMttrHighSeconds(@QueryParameter String value,
                                                 @QueryParameter String mttrEliteSeconds,
                                                 @QueryParameter String mttrMediumSeconds) {
        FormValidation seconds = validateSeconds(value);
        if (seconds.kind != FormValidation.Kind.OK) return seconds;
        return lowerIsBetter(value, mttrEliteSeconds, mttrMediumSeconds, "Failed Deployment Recovery Time");
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckMttrMediumSeconds(@QueryParameter String value) {
        return validateSeconds(value);
    }

    /** A number the bands can compare with, and not negative. An empty field keeps the default. */
    private static FormValidation validateThreshold(String value) {
        Double v = parse(value);
        if (v == null) return value == null || value.isEmpty() ? FormValidation.ok() : FormValidation.error("Must be a number");
        if (!Double.isFinite(v)) return FormValidation.error("Must be a number");
        if (v < 0) return FormValidation.error("Must not be negative");
        return FormValidation.ok();
    }

    /** As {@link #validateThreshold}, and no more seconds than can be counted in milliseconds. */
    private static FormValidation validateSeconds(String value) {
        FormValidation threshold = validateThreshold(value);
        Long seconds = threshold.kind == FormValidation.Kind.OK ? wholeSeconds(value) : null;
        if (seconds != null && seconds > MAX_THRESHOLD_SECONDS) {
            return FormValidation.error("Must be at most " + MAX_THRESHOLD_SECONDS);
        }
        return threshold;
    }

    /** For a metric where less is better, the High band has to sit between Elite and Medium. */
    private static FormValidation lowerIsBetter(String value, String eliteValue, String mediumValue, String metric) {
        Double high = parse(value), elite = parse(eliteValue), medium = parse(mediumValue);
        if (high == null) return value == null || value.isEmpty() ? FormValidation.ok() : FormValidation.error("Must be a number");
        if (high < 0) return FormValidation.error("Must not be negative");
        if ((elite != null && elite > high) || (medium != null && high > medium)) {
            return FormValidation.warning(metric + " bands go from lowest to highest: Elite, then High, then Medium.");
        }
        return FormValidation.ok();
    }

    private static Double parse(String value) {
        if (value == null || value.trim().isEmpty()) return null;
        try {
            return Double.parseDouble(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckCfrMediumPercent(@QueryParameter String value) {
        return validatePercent(value);
    }

    private static FormValidation validatePositiveInt(String value, String fieldName) {
        if (value == null || value.isEmpty()) return FormValidation.ok();
        try {
            int v = Integer.parseInt(value);
            if (v < 1) return FormValidation.error(fieldName + " must be at least 1");
            return FormValidation.ok();
        } catch (NumberFormatException e) {
            return FormValidation.error(fieldName + " must be a whole number");
        }
    }

    private static FormValidation validatePercent(String value) {
        if (value == null || value.isEmpty()) return FormValidation.ok();
        try {
            double v = Double.parseDouble(value);
            if (!Double.isFinite(v)) return FormValidation.error("Must be a number");
            if (v < 0 || v > 100) return FormValidation.error("Must be between 0 and 100");
            return FormValidation.ok();
        } catch (NumberFormatException e) {
            return FormValidation.error("Must be a number");
        }
    }

    /**
     * Check if a job should be tracked based on all filter criteria.
     * Uses pre-compiled patterns for performance.
     */
    public boolean shouldTrackJob(String fullJobName) {
        if (fullJobName == null) return false;

        if (compiledExcludedPattern == null && excludedJobPattern != null && !excludedJobPattern.isEmpty()) {
            compilePatterns();
        }

        if (compiledExcludedPattern != null && compiledExcludedPattern.matcher(fullJobName).matches()) {
            return false;
        }

        if (productionFolders != null && !productionFolders.isEmpty()) {
            String[] folders = productionFolders.split(",");
            for (String folder : folders) {
                if (fullJobName.startsWith(folder.trim() + "/")) {
                    return true;
                }
            }
        }

        if (compiledProductionPattern == null && productionJobPattern != null && !productionJobPattern.isEmpty()) {
            compilePatterns();
        }

        if (compiledProductionPattern != null) {
            return compiledProductionPattern.matcher(fullJobName).matches();
        }

        return true;
    }

    // --- Getters/Setters ---

    public String getProductionJobPattern() { return productionJobPattern; }
    public void setProductionJobPattern(String v) {
        this.productionJobPattern = validateRegex("Production Job Pattern", v, ".*");
        compilePatterns();
    }

    public String getExcludedJobPattern() { return excludedJobPattern; }
    public void setExcludedJobPattern(String v) {
        this.excludedJobPattern = validateRegex("Excluded Job Pattern", v, "");
        compilePatterns();
    }

    public String getProductionBranchPattern() { return productionBranchPattern; }
    /** Empty counts every branch, so it is kept rather than replaced by the default. */
    public void setProductionBranchPattern(String v) {
        this.productionBranchPattern = v == null || v.isEmpty() ? v
                : validateRegex("Production Branch Pattern", v, "main|master");
    }

    public String getProductionFolders() { return productionFolders; }
    public void setProductionFolders(String v) { this.productionFolders = v; }

    /**
     * Not used. Configuration as code knows a property only through its getter, and by default
     * rejects a key it does not know or one whose setter is deprecated, so YAML that still sets
     * this one keeps loading through the pair. A null value leaves it out of an export.
     */
    @Deprecated
    public String getProductionJobLabel() { return null; }

    /** Ignores the value. Not annotated deprecated, see {@link #getProductionJobLabel()}. */
    public void setProductionJobLabel(String v) { }

    public boolean isTrackAllBranches() { return trackAllBranches; }
    public void setTrackAllBranches(boolean v) { this.trackAllBranches = v; }

    /** Checked, Production Stage Pattern decides what a deployment is. Unchecked, every successful build of a tracked job is one. */
    public boolean isDeploymentsFromProductionStage() { return deploymentsFromProductionStage; }
    public void setDeploymentsFromProductionStage(boolean v) {
        this.deploymentsFromProductionStage = v;
        useStagePattern();
    }

    /**
     * Hands the pattern in use to the store, which checks the stage names against it in the
     * background. Every change of the box or the pattern comes through here: the form, a script
     * and Configuration as Code all call the setters.
     */
    private void useStagePattern() {
        MetricsStore store = MetricsStore.existingInstance();
        if (store != null) {
            store.useStagePattern(stagePatternInUse(this));
        }
    }

    /**
     * Production Stage Pattern when only builds that ran a stage matching it are deployments, or
     * null when every successful build of a tracked job is one, as it is by default and without
     * settings. Every count of deployments asks this.
     */
    public static String stagePatternInUse(DoraGlobalConfiguration config) {
        return config != null && config.deploymentsFromProductionStage ? config.productionStagePattern : null;
    }

    /** Always a valid regex. */
    public String getProductionStagePattern() { return productionStagePattern; }

    /**
     * Empty means the default. A pattern that is not a valid regex, or that repeats more than
     * {@link GuardedPattern#MAX_REPETITION} times, as Configuration as Code or a hand-edited file
     * can hold, is replaced by the default with a warning, so the dashboard, the REST API and the
     * MCP tools keep working and show the pattern in use.
     */
    public void setProductionStagePattern(String v) {
        setPattern(v);
        useStagePattern();
    }

    private void setPattern(String v) {
        if (v == null || v.isEmpty()) {
            this.productionStagePattern = DEFAULT_STAGE_PATTERN;
            return;
        }
        try {
            Pattern.compile(v);
            String repeats = GuardedPattern.repetitionProblem(v);
            if (repeats != null) {
                LOGGER.warning("Production Stage Pattern " + v + " " + repeats + ", " + DEFAULT_STAGE_PATTERN + " is used instead.");
                this.productionStagePattern = DEFAULT_STAGE_PATTERN;
                return;
            }
            this.productionStagePattern = v;
        } catch (PatternSyntaxException e) {
            LOGGER.warning("Production Stage Pattern " + v + " is not a valid regular expression, "
                    + DEFAULT_STAGE_PATTERN + " is used instead: " + e.getDescription());
            this.productionStagePattern = DEFAULT_STAGE_PATTERN;
        }
    }

    public boolean isIgnoreDisabledPipelines() { return ignoreDisabledPipelines; }
    public void setIgnoreDisabledPipelines(boolean v) { this.ignoreDisabledPipelines = v; }

    /**
     * At least one day. The form already enforces it, but Configuration as Code and a hand-edited
     * config file reach the field without the form, and a retention of zero or less would have
     * the next cleanup delete every stored build.
     */
    public int getRetentionDays() { return Math.max(1, retentionDays); }
    public void setRetentionDays(int v) { this.retentionDays = Math.max(1, v); }

    public int getHistoryImportDays() { return historyImportDays; }
    public void setHistoryImportDays(int v) { this.historyImportDays = Math.max(1, v); }

    public boolean isHistoryImportDone() { return historyImportDone; }

    /**
     * Records that the first import has run. Deliberately not a setter: a bean setter
     * makes this a configurable property, so an exported JCasC file would carry
     * historyImportDone and a copy of it would stop a fresh instance ever importing.
     */
    public void markHistoryImportDone() { this.historyImportDone = true; save(); }

    /** At least one, also for a value saved before the setter clamped it. */
    public int getDashboardTopN() { return Math.max(1, dashboardTopN); }
    /** At least one, as the form already makes it. Configuration as code reaches the setter without the form. */
    public void setDashboardTopN(int v) { this.dashboardTopN = Math.max(1, v); }

    public boolean isShowDeletedPipelinesInRankings() { return showDeletedPipelinesInRankings; }
    public void setShowDeletedPipelinesInRankings(boolean v) { this.showDeletedPipelinesInRankings = v; }

    public boolean isExportEnabled() { return exportEnabled; }
    public void setExportEnabled(boolean v) { this.exportEnabled = v; }

    public int getExportIntervalHours() { return exportIntervalHours; }
    public void setExportIntervalHours(int v) { this.exportIntervalHours = v; }

    public io.jenkins.plugins.dorametrics.export.ExportStorageConfig getExportStorage() { return exportStorage; }
    public void setExportStorage(io.jenkins.plugins.dorametrics.export.ExportStorageConfig v) { this.exportStorage = v; }

    // Each threshold setter applies the threshold rule, so Configuration as Code stores what the form would.
    public double getDfEliteThreshold() { return dfEliteThreshold; }
    public void setDfEliteThreshold(double v) { this.dfEliteThreshold = threshold("dfEliteThreshold", v, 1.0, Double.MAX_VALUE); }
    public double getDfHighThreshold() { return dfHighThreshold; }
    public void setDfHighThreshold(double v) { this.dfHighThreshold = threshold("dfHighThreshold", v, 0.142, Double.MAX_VALUE); }
    public double getDfMediumThreshold() { return dfMediumThreshold; }
    public void setDfMediumThreshold(double v) { this.dfMediumThreshold = threshold("dfMediumThreshold", v, 0.033, Double.MAX_VALUE); }
    public long getLtEliteSeconds() { return ltEliteSeconds; }
    public void setLtEliteSeconds(long v) { this.ltEliteSeconds = threshold("ltEliteSeconds", v); }
    public long getLtHighSeconds() { return ltHighSeconds; }
    public void setLtHighSeconds(long v) { this.ltHighSeconds = threshold("ltHighSeconds", v); }
    public long getLtMediumSeconds() { return ltMediumSeconds; }
    public void setLtMediumSeconds(long v) { this.ltMediumSeconds = threshold("ltMediumSeconds", v); }
    public long getMttrEliteSeconds() { return mttrEliteSeconds; }
    public void setMttrEliteSeconds(long v) { this.mttrEliteSeconds = threshold("mttrEliteSeconds", v); }
    public long getMttrHighSeconds() { return mttrHighSeconds; }
    public void setMttrHighSeconds(long v) { this.mttrHighSeconds = threshold("mttrHighSeconds", v); }
    public long getMttrMediumSeconds() { return mttrMediumSeconds; }
    public void setMttrMediumSeconds(long v) { this.mttrMediumSeconds = threshold("mttrMediumSeconds", v); }
    public double getCfrElitePercent() { return cfrElitePercent; }
    public void setCfrElitePercent(double v) { this.cfrElitePercent = threshold("cfrElitePercent", v, 5.0, 100); }
    public double getCfrHighPercent() { return cfrHighPercent; }
    public void setCfrHighPercent(double v) { this.cfrHighPercent = threshold("cfrHighPercent", v, 10.0, 100); }
    public double getCfrMediumPercent() { return cfrMediumPercent; }
    public void setCfrMediumPercent(double v) { this.cfrMediumPercent = threshold("cfrMediumPercent", v, 15.0, 100); }
}
