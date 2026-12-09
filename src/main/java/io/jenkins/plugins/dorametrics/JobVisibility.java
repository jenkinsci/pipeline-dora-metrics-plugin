package io.jenkins.plugins.dorametrics;

import hudson.model.Item;
import hudson.model.Items;
import hudson.model.Job;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.dorametrics.store.JobScope;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import jenkins.model.Jenkins;
import org.kohsuke.stapler.Stapler;
import org.kohsuke.stapler.StaplerRequest2;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Decides which recorded pipelines the current user may see. Build data is
 * stored by job name, outside the Jenkins item tree, so every read has to apply
 * the job's own Item/Read permission: Overall/Read alone says nothing about
 * what a user may see inside a folder or a restricted job.
 */
public final class JobVisibility {

    private static final String READABLE_CACHE = JobVisibility.class.getName() + ".readable.";
    private static final String EXCLUDED_CACHE = JobVisibility.class.getName() + ".excluded";

    private JobVisibility() {
    }

    /**
     * Whether the current user may see data recorded for this job. Administrators
     * see everything, including jobs that no longer exist. Everyone else needs
     * Item/Read on a job that still exists, so a missing job and a job the user
     * may not read look the same.
     */
    public static boolean canRead(String jobFullName) {
        if (jobFullName == null) {
            return false;
        }
        Jenkins jenkins = Jenkins.getInstanceOrNull();
        if (jenkins == null) {
            return true;
        }
        if (jenkins.hasPermission(Jenkins.ADMINISTER)) {
            return true;
        }
        try {
            return isReadableJob(jenkins.getItemByFullName(jobFullName), jobFullName);
        } catch (AccessDeniedException e) {
            // Item/Discover without Item/Read
            return false;
        }
    }

    /** True when the item found for a recorded name is a job with exactly that name. */
    public static boolean isRecordedJob(Item item, String recordedName) {
        return item instanceof Job && recordedName.equals(item.getFullName());
    }

    /**
     * A job with exactly the recorded name that the current user may read.
     * {@code getItemByFullName} matches names case-insensitively, and it checks
     * Item/Read on the folders above the job but leaves the job itself to its
     * folder, which need not check it.
     */
    public static boolean isReadableJob(Item item, String recordedName) {
        return isRecordedJob(item, recordedName) && item.hasPermission(Item.READ);
    }

    /**
     * Full names of the jobs the current user may read. This is core's own walk, which keeps a
     * job only when the user has Item/Read on it and goes only into folders the user may read,
     * as the job lists of Jenkins do. Worked out once per request and user, because one
     * dashboard page asks for it many times. A job created, renamed or deleted after that is not
     * on it, so its builds are left out until the next request.
     */
    private static Set<String> readableByCurrentUser(Jenkins jenkins) {
        StaplerRequest2 req = Stapler.getCurrentRequest2();
        String key = READABLE_CACHE + Jenkins.getAuthentication2().getName();
        if (req != null) {
            Object cached = req.getAttribute(key);
            if (cached instanceof Set) {
                @SuppressWarnings("unchecked")
                Set<String> readable = (Set<String>) cached;
                return readable;
            }
        }
        Set<String> readable = new HashSet<>();
        for (Job<?, ?> job : Items.getAllItems(jenkins, Job.class)) {
            readable.add(job.getFullName());
        }
        readable = Collections.unmodifiableSet(readable);
        if (req != null) {
            req.setAttribute(key, readable);
        }
        return readable;
    }

    /**
     * Everything the job settings leave out for everyone: jobs the job filters do not
     * track, and disabled pipelines when that option is on.
     */
    public static Set<String> excludedForEveryone(DoraGlobalConfiguration config, MetricsStore store) {
        // One dashboard page builds a calculator or ranker for every card and list, so work
        // this out once per request, as with the jobs the user may read.
        StaplerRequest2 req = Stapler.getCurrentRequest2();
        if (req != null) {
            Object cached = req.getAttribute(EXCLUDED_CACHE);
            if (cached instanceof Set) {
                @SuppressWarnings("unchecked")
                Set<String> excluded = (Set<String>) cached;
                return excluded;
            }
        }
        Set<String> untracked = JobFilter.untracked(config, store);
        Set<String> disabled = DisabledPipelines.names(config, store);
        Set<String> all = new HashSet<>(untracked);
        all.addAll(disabled);
        Set<String> excluded = Collections.unmodifiableSet(all);
        if (req != null) {
            req.setAttribute(EXCLUDED_CACHE, excluded);
        }
        return excluded;
    }

    /**
     * The jobs the current user is shown. An administrator sees every job the job settings
     * track, recorded jobs that no longer exist included. Anyone else sees only those of the
     * jobs they may read that the settings track, and any other recorded name is left out.
     */
    public static JobScope scopeForCurrentUser(DoraGlobalConfiguration config, MetricsStore store) {
        Set<String> excluded = excludedForEveryone(config, store);
        Jenkins jenkins = Jenkins.getInstanceOrNull();
        if (jenkins == null || jenkins.hasPermission(Jenkins.ADMINISTER)) {
            return JobScope.excluding(excluded);
        }
        Set<String> shown = new HashSet<>(readableByCurrentUser(jenkins));
        shown.removeAll(excluded);
        return JobScope.only(shown);
    }

    /**
     * Asks again whether the user of a request may read each job, for a read that goes on after
     * {@link JobVisibility#scopeForCurrentUser} was worked out, such as an export read in pages.
     * A job the user may not read, renamed or moved to one of the user's job names in the
     * meantime, would otherwise show its builds under that name. An administrator may read every
     * job and is not asked again.
     */
    public static final class Recheck {

        /** Null for a user who may read every job. */
        private final Authentication user;

        private Recheck(Authentication user) {
            this.user = user;
        }

        /** For the user of the current request, so it is made on that request's thread. */
        public static Recheck forCurrentUser() {
            Jenkins jenkins = Jenkins.getInstanceOrNull();
            if (jenkins == null || jenkins.hasPermission(Jenkins.ADMINISTER)) {
                return new Recheck(null);
            }
            return new Recheck(Jenkins.getAuthentication2());
        }

        /**
         * A check for one page of a read. It asks {@link JobVisibility#canRead} as the request's
         * user once per job name and keeps the answer, so a job renamed or moved after that is
         * seen by the check made for the next page.
         */
        public Predicate<String> forPage() {
            if (user == null) {
                return name -> true;
            }
            Map<String, Boolean> answers = new HashMap<>();
            return name -> answers.computeIfAbsent(name, this::canReadAsUser);
        }

        private boolean canReadAsUser(String jobFullName) {
            try (ACLContext ignored = ACL.as2(user)) {
                return canRead(jobFullName);
            }
        }
    }
}
