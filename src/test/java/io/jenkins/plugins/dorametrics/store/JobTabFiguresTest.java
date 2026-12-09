package io.jenkins.plugins.dorametrics.store;

import io.jenkins.plugins.dorametrics.dora.DoraCalculator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A calculator for one job, which reads that job by its name, gives every figure the same
 * calculator gives when only the pattern of that name narrows what it reads, as the job tab's
 * calculator did.
 */
class JobTabFiguresTest {

    private static final int STORES = 20;
    private static final int QUERIES = 30;

    @TempDir
    Path dir;

    private static String metric(DoraCalculator.DoraMetric m) {
        return m.name + " " + m.displayValue + " " + m.band + " " + m.rawValue;
    }

    private static List<String> figures(DoraCalculator calc, LeadTimeStores.Query q, String pattern) {
        List<String> out = new ArrayList<>();
        out.add(metric(calc.deploymentFrequency(q.from(), q.to(), pattern)));
        out.add(metric(calc.leadTimeForChanges(q.from(), q.to(), pattern)));
        out.add(metric(calc.meanTimeToRestore(q.from(), q.to(), pattern)));
        out.add(metric(calc.changeFailureRate(q.from(), q.to(), pattern)));
        calc.dailyMetrics(q.from(), q.to(), pattern, ZoneOffset.UTC).forEach((day, d) -> out.add(day + " "
                + d.deployments() + " " + d.changeFailureRate() + " " + d.leadTimeMs() + " " + d.restoreTimeMs()));
        return out;
    }

    @Test
    void theJobTabsFiguresAreTheSameReadByName() throws Exception {
        int compared = 0;
        int withLeadTime = 0;
        for (int seed = 1; seed <= STORES; seed++) {
            Random r = new Random(seed);
            Path db = dir.resolve("tab-" + seed + ".db");
            MetricsStore store = LeadTimeStores.random(db, r);
            try {
                for (int q = 0; q < QUERIES; q++) {
                    LeadTimeStores.Query query = LeadTimeStores.Query.random(r);
                    if (query.from() > query.to() || query.to() - query.from() > 400L * 86_400_000L) {
                        continue;
                    }
                    String job = LeadTimeStores.JOBS[r.nextInt(LeadTimeStores.JOBS.length)];
                    String pattern = "^" + Pattern.quote(job) + "$";
                    List<String> byPattern = figures(new DoraCalculator(store, null, Set.of()), query, pattern);
                    List<String> byName = figures(new DoraCalculator(store, null, Set.of()).forJob(job), query, pattern);
                    assertEquals(byPattern, byName, "seed " + seed + " job " + job + " " + query);
                    compared++;
                    if (!byName.get(1).endsWith(" 0.0")) {
                        withLeadTime++;
                    }
                }
            } finally {
                store.close();
            }
            Files.deleteIfExists(db);
        }
        System.out.printf("job tab figures: %d windows compared, %d with a lead time%n", compared, withLeadTime);
        assertTrue(compared > STORES * QUERIES / 2, "windows compared: " + compared);
        assertTrue(withLeadTime > compared / 10, "windows with a lead time: " + withLeadTime);
    }
}
