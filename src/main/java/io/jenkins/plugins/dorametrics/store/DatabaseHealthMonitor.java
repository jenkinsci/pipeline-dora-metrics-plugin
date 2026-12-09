package io.jenkins.plugins.dorametrics.store;

import hudson.Extension;
import hudson.Util;
import hudson.model.AdministrativeMonitor;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.collectors.BuildHistoryImporter;
import jenkins.model.Jenkins;
import org.kohsuke.stapler.HttpResponse;
import org.kohsuke.stapler.HttpResponses;
import org.kohsuke.stapler.verb.POST;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Tells administrators when the metrics database cannot be read or written, and afterwards how
 * many builds were not recorded meanwhile. It cannot be dismissed while the database fails, since a
 * dismissed monitor would stay quiet for every later failure too; it goes away by itself once the
 * database works and the missing builds are imported, or an administrator clears them. Like
 * {@link NetworkStorageMonitor} it only looks at a store that is already open, and only at what
 * the store holds in memory, so showing Manage Jenkins never waits on the database.
 */
@Extension
public class DatabaseHealthMonitor extends AdministrativeMonitor {

    @Override
    public String getDisplayName() {
        return "Pipeline DORA Metrics database failures";
    }

    @Override
    public boolean isActivated() {
        StoreHealth health = health();
        return health != null && (health.isFailing() || health.buildsNotRecorded() > 0);
    }

    /** Shown while the database fails even if it was dismissed before. */
    @Override
    public boolean isEnabled() {
        return isFailing() || super.isEnabled();
    }

    public boolean isFailing() {
        StoreHealth health = health();
        return health != null && health.isFailing();
    }

    /** What fails, to follow "cannot": "read", "write to" or "read or write to". */
    public String getFailure() {
        StoreHealth health = health();
        boolean reads = health != null && health.readOutage() != null;
        boolean writes = health != null && health.writeOutage() != null;
        return reads && writes ? "read or write to" : writes ? "write to" : "read";
    }

    /** How long the database has been failing, such as "3 min 5 sec". */
    public String getFailingFor() {
        StoreHealth health = health();
        long since = Long.MAX_VALUE;
        for (StoreHealth.Outage outage : outages(health)) {
            since = Math.min(since, outage.since);
        }
        return since == Long.MAX_VALUE ? "" : Util.getTimeSpanString(Math.max(0, System.currentTimeMillis() - since));
    }

    /** The last error of each side that fails, once each. */
    public String getError() {
        List<String> errors = new ArrayList<>();
        for (StoreHealth.Outage outage : outages(health())) {
            if (!errors.contains(outage.message)) {
                errors.add(outage.message);
            }
        }
        return String.join("; ", errors);
    }

    public int getBuildsNotRecorded() {
        StoreHealth health = health();
        return health != null ? health.buildsNotRecorded() : 0;
    }

    /** "1 build was" or "N builds were". */
    public String getBuildsNotRecordedText() {
        int builds = getBuildsNotRecorded();
        return builds == 1 ? "1 build was" : builds + " builds were";
    }

    /** How long ago the first build that was not recorded finished, such as "2 hr 5 min". */
    public String getNotRecordedFor() {
        StoreHealth health = health();
        StoreHealth.NotRecorded missed = health != null ? health.notRecorded() : null;
        return missed == null ? "" : Util.getTimeSpanString(Math.max(0, System.currentTimeMillis() - missed.since));
    }

    public String getDatabasePath() {
        MetricsStore store = MetricsStore.existingInstance();
        File file = store != null ? store.getDatabaseFile() : null;
        return file != null ? file.getPath() : "metrics.db";
    }

    /** How far back Import history looks, in days. */
    public int getImportDays() {
        return BuildHistoryImporter.resolveDays(DoraGlobalConfiguration.get());
    }

    /**
     * Clears the builds not recorded once an administrator has dealt with them. Leaves the monitor
     * as it is while the database still fails, and never disables it, so a later failure shows again.
     */
    @POST
    public HttpResponse doClear() {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        StoreHealth health = health();
        if (health != null) {
            health.clearNotRecorded();
        }
        return HttpResponses.redirectViaContextPath("/manage");
    }

    private static StoreHealth health() {
        MetricsStore store = MetricsStore.existingInstance();
        return store != null ? store.health() : null;
    }

    private static List<StoreHealth.Outage> outages(StoreHealth health) {
        List<StoreHealth.Outage> outages = new ArrayList<>();
        if (health != null) {
            StoreHealth.Outage writes = health.writeOutage();
            StoreHealth.Outage reads = health.readOutage();
            if (writes != null) {
                outages.add(writes);
            }
            if (reads != null) {
                outages.add(reads);
            }
        }
        return outages;
    }
}
