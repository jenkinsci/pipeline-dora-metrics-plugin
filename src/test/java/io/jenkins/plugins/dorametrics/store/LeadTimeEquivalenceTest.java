package io.jenkins.plugins.dorametrics.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lead time gives exactly the rows release 72 gives, on stores full of edge cases, for random
 * windows, job patterns, jobs in scope and production branches. More stores with
 * -Ddora.leadtime.stores=N.
 */
class LeadTimeEquivalenceTest {

    private static final int STORES = Integer.getInteger("dora.leadtime.stores", 60);
    private static final int QUERIES = 100;

    @TempDir
    Path dir;

    @Test
    void leadTimesAreTheSameAsRelease72() throws Exception {
        long compared = 0;
        long withRows = 0;
        long rows = 0;
        List<String> differences = new ArrayList<>();
        for (int seed = 1; seed <= STORES; seed++) {
            Random r = new Random(seed);
            Path db = dir.resolve("lead-" + seed + ".db");
            MetricsStore store = LeadTimeStores.random(db, r);
            try {
                for (int q = 0; q < QUERIES; q++) {
                    LeadTimeStores.Query query = LeadTimeStores.Query.random(r);
                    List<long[]> expected = LeadTimeStores.leadTimes72(LeadTimeStores.url(db), query.from(), query.to(),
                            query.jobPattern(), query.scope(), query.branchPattern());
                    List<long[]> actual = store.leadTimes(query.from(), query.to(), query.jobPattern(), query.scope(),
                            query.branchPattern());
                    double average = store.avgLeadTimeMs(query.from(), query.to(), query.jobPattern(), query.scope(),
                            query.branchPattern());
                    compared++;
                    rows += expected.size();
                    if (!expected.isEmpty()) withRows++;
                    if (!LeadTimeStores.key(expected).equals(LeadTimeStores.key(actual))
                            || LeadTimeStores.average(expected) != average) {
                        differences.add("seed " + seed + " " + query + "\n  72:  " + LeadTimeStores.key(expected)
                                + "\n  now: " + LeadTimeStores.key(actual) + " average " + average);
                    }
                }
            } finally {
                store.close();
            }
            Files.deleteIfExists(db);
        }
        System.out.printf("lead time: %d stores, %d queries compared, %d with lead times, %d lead times, %d different%n",
                STORES, compared, withRows, rows, differences.size());
        assertTrue(differences.isEmpty(), differences.size() + " differ, first: "
                + differences.subList(0, Math.min(3, differences.size())));
        assertEquals((long) STORES * QUERIES, compared);
        assertTrue(withRows > compared / 4, "most queries should find lead times, found " + withRows);
    }
}
