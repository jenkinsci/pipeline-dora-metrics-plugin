package io.jenkins.plugins.dorametrics;

import hudson.Extension;
import hudson.util.FormValidation;
import jenkins.model.GlobalConfiguration;
import net.sf.json.JSONObject;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.verb.POST;

import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Global configuration for the Pipeline DORA Metrics plugin.
 */
@Extension
public class DoraGlobalConfiguration extends GlobalConfiguration {

    private static final Logger LOGGER = Logger.getLogger(DoraGlobalConfiguration.class.getName());

    private String productionJobPattern = ".*";
    private String excludedJobPattern = "";
    private String productionBranchPattern = "main|master";
    private String productionFolders = "";
    /** Not used. Transient, so a saved value is still read without an old data warning and is not written back. */
    @Deprecated
    private transient String productionJobLabel;
    private boolean trackAllBranches = true;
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

    public static DoraGlobalConfiguration get() {
        return GlobalConfiguration.all().get(DoraGlobalConfiguration.class);
    }

    @SuppressWarnings("unused") // called from Jelly
    public java.util.List<hudson.model.Descriptor<io.jenkins.plugins.dorametrics.export.ExportStorageConfig>> getExportStorageDescriptors() {
        return jenkins.model.Jenkins.get().getDescriptorList(io.jenkins.plugins.dorametrics.export.ExportStorageConfig.class);
    }

    @Override
    public boolean configure(StaplerRequest2 req, JSONObject json) throws FormException {
        this.productionJobPattern = validateRegex(json.optString("productionJobPattern", ".*"), ".*");
        this.excludedJobPattern = validateRegex(json.optString("excludedJobPattern", ""), "");
        this.productionBranchPattern = validateRegex(json.optString("productionBranchPattern", "main|master"), "main|master");
        this.productionFolders = json.optString("productionFolders", "");
        this.trackAllBranches = json.optBoolean("trackAllBranches", true);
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

        this.dfEliteThreshold = Math.max(0, json.optDouble("dfEliteThreshold", 1.0));
        this.dfHighThreshold = Math.max(0, json.optDouble("dfHighThreshold", 0.142));
        this.dfMediumThreshold = Math.max(0, json.optDouble("dfMediumThreshold", 0.033));
        this.ltEliteSeconds = Math.max(0, json.optLong("ltEliteSeconds", 86400));
        this.ltHighSeconds = Math.max(0, json.optLong("ltHighSeconds", 604800));
        this.ltMediumSeconds = Math.max(0, json.optLong("ltMediumSeconds", 2592000));
        this.mttrEliteSeconds = Math.max(0, json.optLong("mttrEliteSeconds", 3600));
        this.mttrHighSeconds = Math.max(0, json.optLong("mttrHighSeconds", 86400));
        this.mttrMediumSeconds = Math.max(0, json.optLong("mttrMediumSeconds", 604800));
        this.cfrElitePercent = Math.max(0, Math.min(100, json.optDouble("cfrElitePercent", 5.0)));
        this.cfrHighPercent = Math.max(0, Math.min(100, json.optDouble("cfrHighPercent", 10.0)));
        this.cfrMediumPercent = Math.max(0, Math.min(100, json.optDouble("cfrMediumPercent", 15.0)));

        compilePatterns();
        save();
        return true;
    }

    private String validateRegex(String pattern, String fallback) {
        if (pattern == null || pattern.isEmpty()) return fallback;
        try {
            Pattern.compile(pattern);
            return pattern;
        } catch (PatternSyntaxException e) {
            LOGGER.log(Level.WARNING, "Invalid regex pattern: " + pattern, e);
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
        return lowerIsBetter(value, cfrElitePercent, cfrMediumPercent, "Change failure rate");
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckDfHighThreshold(@QueryParameter String value,
                                                 @QueryParameter String dfEliteThreshold,
                                                 @QueryParameter String dfMediumThreshold) {
        Double high = parse(value), elite = parse(dfEliteThreshold), medium = parse(dfMediumThreshold);
        if (high == null) return value == null || value.isEmpty() ? FormValidation.ok() : FormValidation.error("Must be a number");
        if (high < 0) return FormValidation.error("Must not be negative");
        if ((elite != null && elite < high) || (medium != null && high < medium)) {
            return FormValidation.warning("Deploy frequency bands go from most to fewest deploys a day: Elite, then High, then Medium.");
        }
        return FormValidation.ok();
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckLtHighSeconds(@QueryParameter String value,
                                               @QueryParameter String ltEliteSeconds,
                                               @QueryParameter String ltMediumSeconds) {
        return lowerIsBetter(value, ltEliteSeconds, ltMediumSeconds, "Lead time");
    }

    @POST
    @SuppressWarnings("lgtm[jenkins/no-permission-check]")
    public FormValidation doCheckMttrHighSeconds(@QueryParameter String value,
                                                 @QueryParameter String mttrEliteSeconds,
                                                 @QueryParameter String mttrMediumSeconds) {
        return lowerIsBetter(value, mttrEliteSeconds, mttrMediumSeconds, "MTTR");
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
    public void setProductionJobPattern(String v) { this.productionJobPattern = v; compilePatterns(); }

    public String getExcludedJobPattern() { return excludedJobPattern; }
    public void setExcludedJobPattern(String v) { this.excludedJobPattern = v; compilePatterns(); }

    public String getProductionBranchPattern() { return productionBranchPattern; }
    public void setProductionBranchPattern(String v) { this.productionBranchPattern = v; }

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

    public double getDfEliteThreshold() { return dfEliteThreshold; }
    public void setDfEliteThreshold(double v) { this.dfEliteThreshold = v; }
    public double getDfHighThreshold() { return dfHighThreshold; }
    public void setDfHighThreshold(double v) { this.dfHighThreshold = v; }
    public double getDfMediumThreshold() { return dfMediumThreshold; }
    public void setDfMediumThreshold(double v) { this.dfMediumThreshold = v; }
    public long getLtEliteSeconds() { return ltEliteSeconds; }
    public void setLtEliteSeconds(long v) { this.ltEliteSeconds = v; }
    public long getLtHighSeconds() { return ltHighSeconds; }
    public void setLtHighSeconds(long v) { this.ltHighSeconds = v; }
    public long getLtMediumSeconds() { return ltMediumSeconds; }
    public void setLtMediumSeconds(long v) { this.ltMediumSeconds = v; }
    public long getMttrEliteSeconds() { return mttrEliteSeconds; }
    public void setMttrEliteSeconds(long v) { this.mttrEliteSeconds = v; }
    public long getMttrHighSeconds() { return mttrHighSeconds; }
    public void setMttrHighSeconds(long v) { this.mttrHighSeconds = v; }
    public long getMttrMediumSeconds() { return mttrMediumSeconds; }
    public void setMttrMediumSeconds(long v) { this.mttrMediumSeconds = v; }
    public double getCfrElitePercent() { return cfrElitePercent; }
    public void setCfrElitePercent(double v) { this.cfrElitePercent = v; }
    public double getCfrHighPercent() { return cfrHighPercent; }
    public void setCfrHighPercent(double v) { this.cfrHighPercent = v; }
    public double getCfrMediumPercent() { return cfrMediumPercent; }
    public void setCfrMediumPercent(double v) { this.cfrMediumPercent = v; }
}
