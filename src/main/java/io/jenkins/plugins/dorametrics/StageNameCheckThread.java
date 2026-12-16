package io.jenkins.plugins.dorametrics;

import io.jenkins.plugins.dorametrics.store.MetricsStore;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs the check of Production Stage Pattern the settings form asks for on a thread of its own,
 * one check at a time, so a pattern that takes long on a name never holds a request thread. The
 * form waits a little while for the answer and no longer.
 */
final class StageNameCheckThread {

    /** How long the form waits for the check. */
    private static final long WAIT_MS = 2000;

    private static final ThreadPoolExecutor THREAD = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), task -> {
                Thread t = new Thread(task, "Pipeline DORA Metrics pattern check");
                t.setDaemon(true);
                return t;
            });

    static {
        THREAD.allowCoreThreadTimeOut(true);
    }

    private static Future<MetricsStore.StageNameCheck> running;

    private StageNameCheckThread() {
    }

    /**
     * What {@link MetricsStore#checkStageNames} finds for {@code pattern}, or null when an earlier
     * check is still running or this one is still running after the wait.
     */
    static MetricsStore.StageNameCheck check(MetricsStore store, String pattern) {
        Future<MetricsStore.StageNameCheck> mine;
        synchronized (StageNameCheckThread.class) {
            if (running != null && !running.isDone()) {
                return null;
            }
            mine = THREAD.submit(() -> store.checkStageNames(pattern));
            running = mine;
        }
        try {
            return mine.get(WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException) {
                throw (RuntimeException) e.getCause();
            }
            throw new IllegalStateException(e.getCause());
        }
    }
}
