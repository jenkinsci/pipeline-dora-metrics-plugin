package io.jenkins.plugins.dorametrics.store;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Commit author names are not stored, and any already in the database are cleared each time the
 * store opens. The column itself stays.
 */
class CommitAuthorsClearedTest {

    private static final long HOUR = 3_600_000L;

    @TempDir
    Path dir;

    private final List<MetricsStore> opened = new ArrayList<>();
    private final long now = System.currentTimeMillis();

    @AfterEach
    void close() {
        opened.forEach(MetricsStore::close);
    }

    private MetricsStore open() {
        MetricsStore store = new MetricsStore(url());
        opened.add(store);
        return store;
    }

    private String url() {
        return "jdbc:sqlite:" + dir.resolve("metrics.db");
    }

    /** A store holding one build whose two commits carry author names, written the way older releases did. */
    private MetricsStore storeWithNamedCommits() throws SQLException {
        MetricsStore store = open();
        long id = store.insertBuild("app", 1, now - 2 * HOUR, 10 * 60_000L, "SUCCESS", "SCM", "main");
        insertNamedCommit(id, "c1", "Test Author", now - 5 * HOUR);
        insertNamedCommit(id, "c2", "Second Author", now - 3 * HOUR);
        assertEquals(2, query("SELECT COUNT(author) FROM commits"), "the names are there to begin with");
        return store;
    }

    @Test
    void openingTheStoreClearsStoredAuthorNames() throws SQLException {
        storeWithNamedCommits().close();

        open();

        assertEquals(0, query("SELECT COUNT(author) FROM commits"), "no author name is left");
        assertEquals(2, query("SELECT COUNT(*) FROM commits"), "the commits themselves stay");
    }

    @Test
    void leadTimeIsTheSameOnceTheNamesAreCleared() throws SQLException {
        MetricsStore before = storeWithNamedCommits();
        double withNames = before.avgLeadTimeMs(now - 24 * HOUR, now, ".*");
        before.close();

        double withoutNames = open().avgLeadTimeMs(now - 24 * HOUR, now, ".*");

        assertTrue(withNames > 0, "the build has a lead time");
        assertEquals(withNames, withoutNames);
    }

    @Test
    void theAuthorColumnStays() throws SQLException {
        open();

        assertEquals(1, query("SELECT COUNT(*) FROM pragma_table_info('commits') WHERE name = 'author'"),
                "older releases insert commits with an author, so without this column every build with commits"
                        + " fails to record after a downgrade");
    }

    @Test
    @SuppressWarnings("deprecation")
    void theFormsThatTakeAnAuthorIgnoreIt() throws SQLException {
        MetricsStore store = open();
        long id = store.insertBuild("app", 1, now - 2 * HOUR, 60_000L, "SUCCESS", "SCM", "main");
        store.insertCommit(id, "c1", "Test Author", now - 3 * HOUR);
        store.recordBuild("app", 2, now - HOUR, 60_000L, "SUCCESS", "SCM", "main", Collections.emptyList(),
                List.of(new MetricsStore.CommitRow("c2", "Test Author", now - 2 * HOUR)));

        assertEquals(2, query("SELECT COUNT(*) FROM commits"), "both commits are stored");
        assertEquals(0, query("SELECT COUNT(author) FROM commits"), "without an author");
    }

    private void insertNamedCommit(long buildId, String sha, String author, long timestamp) throws SQLException {
        try (Connection c = DriverManager.getConnection(url());
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO commits (build_id, commit_sha, author, timestamp) VALUES (?, ?, ?, ?)")) {
            ps.setLong(1, buildId);
            ps.setString(2, sha);
            ps.setString(3, author);
            ps.setLong(4, timestamp);
            ps.executeUpdate();
        }
    }

    private long query(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(url());
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
