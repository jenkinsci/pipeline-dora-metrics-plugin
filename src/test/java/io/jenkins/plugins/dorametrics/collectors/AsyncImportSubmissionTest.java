package io.jenkins.plugins.dorametrics.collectors;

import org.junit.jupiter.api.Test;

import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AsyncImportSubmissionTest {

    @Test
    void aRejectedSubmissionLeavesTheImportSlotAvailable() {
        try {
            assertThrows(RejectedExecutionException.class, () ->
                    BuildHistoryImporter.startAsync(30, task -> {
                        throw new RejectedExecutionException();
                    }));
            assertFalse(BuildHistoryImporter.isRunning());
            assertTrue(BuildHistoryImporter.reserve(), "a future import can take the slot");
        } finally {
            BuildHistoryImporter.release();
        }
    }
}
