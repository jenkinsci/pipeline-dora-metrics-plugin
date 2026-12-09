package io.jenkins.plugins.dorametrics.collectors;

import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Run;
import hudson.model.User;
import hudson.scm.ChangeLogParser;
import hudson.scm.ChangeLogSet;
import hudson.scm.RepositoryBrowser;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.FakeChangeLogSCM;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A build's commits are stored by id and time, which is all lead time needs. Author names are not kept. */
@WithJenkins
class CommitAuthorsNotRecordedTest {

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
        MetricsStore.setInstance(null);
    }

    @Test
    void aCommitIsStoredWithoutItsAuthor() throws Exception {
        long at = System.currentTimeMillis() - 3_600_000L;
        buildWith("named", new CommitsSCM().commit("c1", at, "Test Author"));

        assertEquals(1, count("SELECT COUNT(*) FROM commits"), "the commit is there");
        assertEquals(at, count("SELECT timestamp FROM commits WHERE commit_sha = 'c1'"), "with its time");
        assertEquals(0, count("SELECT COUNT(author) FROM commits"), "and no author name");
    }

    @Test
    void anEntryWhoseAuthorCannotBeReadKeepsTheEntriesAfterIt() throws Exception {
        long at = System.currentTimeMillis() - 3_600_000L;
        AtomicBoolean lookupFails = new AtomicBoolean();
        FreeStyleBuild run = buildWith("unreadable-author", new CommitsSCM()
                .commit("c1", at, "Test Author")
                .commitWhoseAuthorFails("c2", at + 1000, lookupFails)
                .commit("c3", at + 2000, "Second Author"));

        // core reads the authors itself as the build ends, so the lookup fails only from here on,
        // as it can when history is imported again
        lookupFails.set(true);
        assertEquals(BuildRecorder.Outcome.RECORDED, BuildRecorder.record(run));

        assertEquals(3, count("SELECT COUNT(*) FROM commits"), "every commit of the build is stored");
        assertEquals(1, count("SELECT COUNT(*) FROM builds WHERE job_name = 'unreadable-author'"));
    }

    private FreeStyleBuild buildWith(String jobName, CommitsSCM scm) throws Exception {
        FreeStyleProject job = j.createFreeStyleProject(jobName);
        job.setScm(scm);
        return j.buildAndAssertSuccess(job);
    }

    private long count(String sql) throws Exception {
        String db = new File(j.jenkins.getRootDir(), "pipeline-dora-metrics/metrics.db").getAbsolutePath();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** A change log whose entries carry a commit id and a time, as git's do. */
    private static final class CommitsSCM extends FakeChangeLogSCM {
        private final transient List<FakeChangeLogSCM.EntryImpl> commits = new ArrayList<>();

        CommitsSCM commit(String id, long timestamp, String author) {
            commits.add(new Commit(id, timestamp).withAuthor(author));
            return this;
        }

        CommitsSCM commitWhoseAuthorFails(String id, long timestamp, AtomicBoolean fails) {
            commits.add(new Commit(id, timestamp) {
                @Override
                public User getAuthor() {
                    if (fails.get()) {
                        throw new IllegalStateException("author lookup failing for a test");
                    }
                    return super.getAuthor();
                }
            }.withAuthor("Third Author"));
            return this;
        }

        @Override
        public ChangeLogParser createChangeLogParser() {
            List<FakeChangeLogSCM.EntryImpl> entries = commits;
            return new ChangeLogParser() {
                @Override
                public ChangeLogSet<? extends ChangeLogSet.Entry> parse(Run build, RepositoryBrowser<?> browser,
                                                                       File changelogFile) {
                    return new FakeChangeLogSCM.FakeChangeLogSet(build, entries);
                }
            };
        }
    }

    private static class Commit extends FakeChangeLogSCM.EntryImpl {
        private final String id;
        private final long timestamp;

        Commit(String id, long timestamp) {
            this.id = id;
            this.timestamp = timestamp;
        }

        @Override
        public String getCommitId() {
            return id;
        }

        @Override
        public long getTimestamp() {
            return timestamp;
        }
    }
}
