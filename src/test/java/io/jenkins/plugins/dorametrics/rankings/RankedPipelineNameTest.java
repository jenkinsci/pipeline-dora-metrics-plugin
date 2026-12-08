package io.jenkins.plugins.dorametrics.rankings;

import io.jenkins.plugins.dorametrics.rankings.PipelineRanker.RankedPipeline;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The name and deletion time a ranking row shows. A row is a deleted job's history only when the
 * visibility filter let it through as one, so the deleted rows here are made the same way.
 */
class RankedPipelineNameTest {

    private static RankedPipeline live(String recordedName) {
        return new RankedPipeline(recordedName, 1, "1s", 1);
    }

    private static RankedPipeline deleted(String recordedName) {
        return live(recordedName).asDeleted();
    }

    @Test
    void aLiveJobKeepsItsWholeNameAndHasNoDeletionTime() {
        // branch-api leaves '@' in a branch job's name, so a live name may even hold the marker
        for (String name : new String[] {"team/app", "mb/user@feature", "mb/keep@deleted-1600000000000"}) {
            RankedPipeline row = live(name);
            assertFalse(row.isDeleted(), name);
            assertEquals(name, row.getName());
            assertEquals(0, row.getDeletedAt(), name);
        }
    }

    @Test
    void aNameWithAnAtSignIsCutAtTheWholeMarker() {
        RankedPipeline row = deleted("mb/user@feature@deleted-1796266080000");
        assertTrue(row.isDeleted());
        assertEquals("mb/user@feature", row.getName());
        assertEquals(1796266080000L, row.getDeletedAt());
    }

    @Test
    void aJobDeletedBeforeItsFoldersKeepsItsOwnTime() {
        // each folder deleted later adds its own marker behind the job's
        RankedPipeline twoMarkers = deleted("f/app@deleted-1000@deleted-2000");
        assertEquals("f/app", twoMarkers.getName());
        assertEquals(1000, twoMarkers.getDeletedAt());

        RankedPipeline threeLevels = deleted("a/b/c@deleted-1000@deleted-2000@deleted-3000");
        assertEquals("a/b/c", threeLevels.getName());
        assertEquals(1000, threeLevels.getDeletedAt());
    }

    @Test
    void aJobDeletedTwiceIsTwoRowsUnderOneNameWithTheirOwnTimes() {
        RankedPipeline first = deleted("mb/feature-b@deleted-1796266080000");
        RankedPipeline second = deleted("mb/feature-b@deleted-1796288730000");
        assertEquals("mb/feature-b", first.getName());
        assertEquals("mb/feature-b", second.getName());
        assertEquals(1796266080000L, first.getDeletedAt());
        assertEquals(1796288730000L, second.getDeletedAt());
    }

    @Test
    void withoutTheScriptTheTagGivesTheTimeInUtcToTheMinute() {
        assertEquals("deleted 2026-12-03 02:48 UTC", deleted("mb/feature-b@deleted-1796266080000").getDeletedLabel());
        assertEquals("deleted 2026-12-03 09:05 UTC", deleted("mb/feature-b@deleted-1796288730000").getDeletedLabel());
        // no time to read behind the marker
        assertEquals("deleted", deleted("mb/x@deleted-later").getDeletedLabel());
    }
}
