package io.jenkins.plugins.dorametrics.ui;

import hudson.Extension;
import hudson.model.ManagementLink;

/**
 * Adds a DORA Metrics entry to the Manage Jenkins page.
 */
@Extension
public class DoraDashboardLink extends ManagementLink {

    @Override
    public String getIconFileName() {
        return "symbol-bar-chart-outline plugin-ionicons-api";
    }

    @Override
    public String getDisplayName() {
        return "DORA Metrics";
    }

    @Override
    public String getUrlName() {
        return "dora-metrics";
    }

    @Override
    public String getDescription() {
        return "View DORA metrics, pipeline analytics, rankings, and performance trends.";
    }

    @Override
    public Category getCategory() {
        return Category.STATUS;
    }
}
