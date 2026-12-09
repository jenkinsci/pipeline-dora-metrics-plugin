package io.jenkins.plugins.dorametrics.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whoever can write metrics.db can add a trigger or a view to it. SQLite then refuses them the
 * plugin's REGEXP, so no pattern of theirs runs in Jenkins, while the plugin's own queries keep it.
 */
class PlantedSchemaTest {

    private static final long HOUR = 3_600_000L;

    @TempDir
    Path dir;

    @Test
    void aPlantedTriggerCannotCallRegexp() throws Exception {
        MetricsStore store = TestStores.at(dir);
        long now = System.currentTimeMillis();
        assertTrue(store.insertBuild("app", 1, now - 3 * HOUR, 10, "SUCCESS", "SCM", "main") > 0);
        assertTrue(store.insertBuild("api", 1, now - 2 * HOUR, 10, "SUCCESS", "SCM", "release-1") > 0);
        assertTrue(store.insertBuild("web", 1, now - 2 * HOUR, 10, "SUCCESS", "SCM", "main") > 0);

        try (Connection c = DriverManager.getConnection(url()); Statement s = c.createStatement()) {
            s.execute("CREATE TRIGGER planted AFTER INSERT ON builds BEGIN"
                    + " UPDATE builds SET result = 'PLANTED' WHERE id = NEW.id AND NEW.job_name REGEXP 'a.*'; END");
        }

        assertEquals(-1, store.insertBuild("app", 2, now - HOUR, 10, "SUCCESS", "SCM", "main"),
                "the write that would run the trigger is refused");
        StoreHealth.Outage outage = store.health().writeOutage();
        assertNotNull(outage);
        assertTrue(outage.message.toLowerCase(Locale.ROOT).contains("unsafe use of regexp()"), outage.message);
        assertEquals(0, count("SELECT COUNT(*) FROM builds WHERE result = 'PLANTED'"));
        assertEquals(3, count("SELECT COUNT(*) FROM builds"));

        // the plugin's own patterns on job and branch still go through REGEXP
        assertEquals(2, store.countTotalBuilds(0, now, "a.*", Set.of(), null));
        assertEquals(1, store.countTotalBuilds(0, now, ".*", Set.of(), "release-.*"));
        assertEquals(1, store.countTotalBuilds(0, now, "a.*", Set.of(), "main"));
    }

    private int count(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(url());
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getInt(1) : -1;
        }
    }

    private String url() {
        return "jdbc:sqlite:" + dir.resolve("metrics.db");
    }
}
