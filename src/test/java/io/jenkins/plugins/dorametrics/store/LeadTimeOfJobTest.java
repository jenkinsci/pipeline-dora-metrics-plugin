package io.jenkins.plugins.dorametrics.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lead time read by job name, as the job tab and single-job trends read it, gives the rows
 * release 72 gives for a pattern of exactly that name, and none when the pattern or the scope
 * leaves the job out. More stores with -Ddora.leadtime.stores=N.
 */
class LeadTimeOfJobTest {

    private static final int STORES = Integer.getInteger("dora.leadtime.stores", 60);
    private static final int QUERIES = 100;

    @TempDir
    Path dir;

    @Test
    void aJobReadByNameGetsTheSameLeadTimesAsRelease72() throws Exception {
        long compared = 0;
        long withRows = 0;
        List<String> differences = new ArrayList<>();
        for (int seed = 1; seed <= STORES; seed++) {
            Random r = new Random(seed);
            Path db = dir.resolve("job-" + seed + ".db");
            MetricsStore store = LeadTimeStores.random(db, r);
            try {
                for (int q = 0; q < QUERIES; q++) {
                    LeadTimeStores.Query query = LeadTimeStores.Query.random(r);
                    String job = LeadTimeStores.JOBS[r.nextInt(LeadTimeStores.JOBS.length)];
                    // the job tab and single-job trends pass the quoted name, anything else passes too
                    String pattern = r.nextBoolean() ? "^" + Pattern.quote(job) + "$" : query.jobPattern();
                    List<long[]> expected = matches(pattern, job)
                            ? LeadTimeStores.leadTimes72(LeadTimeStores.url(db), query.from(), query.to(),
                                    "^" + Pattern.quote(job) + "$", query.scope(), query.branchPattern())
                            : List.of();
                    List<long[]> actual = store.leadTimesOfJob(job, query.from(), query.to(), pattern,
                            query.scope(), query.branchPattern());
                    compared++;
                    if (!expected.isEmpty()) withRows++;
                    if (!LeadTimeStores.key(expected).equals(LeadTimeStores.key(actual))) {
                        differences.add("seed " + seed + " job " + job + " pattern " + pattern + " " + query + "\n  72:  "
                                + LeadTimeStores.key(expected) + "\n  now: " + LeadTimeStores.key(actual));
                    }
                }
            } finally {
                store.close();
            }
            Files.deleteIfExists(db);
        }
        System.out.printf("lead time by name: %d stores, %d queries compared, %d with lead times, %d different%n",
                STORES, compared, withRows, differences.size());
        assertTrue(differences.isEmpty(), differences.size() + " differ, first: "
                + differences.subList(0, Math.min(3, differences.size())));
        assertEquals((long) STORES * QUERIES, compared);
        assertTrue(withRows > compared / 10, "enough queries should find lead times, found " + withRows);
    }

    /** Whether the pattern a caller passes alongside the name lets that job through. */
    private static boolean matches(String jobPattern, String job) {
        if (jobPattern == null || ".*".equals(jobPattern)) return true;
        try {
            return Pattern.compile(jobPattern).matcher(job).matches();
        } catch (PatternSyntaxException e) {
            return false;
        }
    }
}
