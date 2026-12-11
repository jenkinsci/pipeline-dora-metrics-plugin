package io.jenkins.plugins.dorametrics.collectors;

import hudson.ExtensionList;
import hudson.Launcher;
import hudson.init.Terminator;
import hudson.model.AbstractBuild;
import hudson.model.AbstractProject;
import hudson.model.BuildListener;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.model.listeners.RunListener;
import hudson.tasks.BuildStepDescriptor;
import hudson.tasks.BuildStepMonitor;
import hudson.tasks.Publisher;
import hudson.tasks.Recorder;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A build never stays running because its metrics cannot be written: Jenkins counts a build as
 * running until the completion listeners return, and the next build of a job without concurrent
 * builds waits for that.
 */
@WithJenkins
class RecordingQueueTest {

    private JenkinsRule j;
    private Consumer<Run<?, ?>> original;
    private LogRecorder logs;
    private final CountDownLatch release = new CountDownLatch(1);
    private final List<String> started = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
        MetricsStore.setInstance(null);
        original = RecordingQueue.recorder;
        logs = new LogRecorder().record(RecordingQueue.class, Level.WARNING).capture(20);
    }

    @AfterEach
    void tearDown() {
        release.countDown();
        RecordingQueue.recorder = original;
        System.clearProperty(RecordingQueue.WAIT_PROPERTY);
        System.clearProperty(RecordingQueue.CAPACITY_PROPERTY);
        logs.close();
    }

    /** A recorder that hangs like a write on stalled storage, until the test lets it go. */
    private void recorderThatHangs() {
        RecordingQueue.recorder = run -> {
            started.add(run.getFullDisplayName());
            try {
                release.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
    }

    private void awaitStarted(int count) throws InterruptedException {
        for (int i = 0; i < 100 && started.size() < count; i++) {
            Thread.sleep(100);
        }
    }

    @Test
    void aStuckWriteDoesNotKeepTheBuildRunning() throws Exception {
        System.setProperty(RecordingQueue.WAIT_PROPERTY, "1");
        recorderThatHangs();
        FreeStyleProject app = j.createFreeStyleProject("app");

        assertTimeoutPreemptively(Duration.ofSeconds(60), () -> {
            FreeStyleBuild first = j.buildAndAssertSuccess(app);
            FreeStyleBuild second = j.buildAndAssertSuccess(app);
            assertFalse(first.isBuilding());
            assertFalse(second.isBuilding());
        });
        assertEquals(List.of("app #1"), started, "the second build waits in line behind the stuck write");

        release.countDown();
        awaitStarted(2);
        assertEquals(List.of("app #1", "app #2"), started, "both are written once the storage answers");
    }

    /**
     * How long each build's own thread spent from its last post-build step to this listener, which
     * runs after the one that waits for the write: that wait plus the completion listeners around it.
     * Not the time the build sat in the queue or ran, which a loaded machine stretches. Both ends come
     * from {@link System#nanoTime}, the clock the timed wait counts on, so the figure is never shorter
     * than the wait. The wall clock can be, as the system slews it to correct the time.
     */
    @TestExtension({"onceTheWriterIsBehindBuildsStopWaiting", "oneSlowWriteCostsOneBuildTheWaitNotEveryBuild"})
    public static class WaitAfterTheBuild extends RunListener<Run<?, ?>> {
        final Map<Integer, Long> workDoneNanos = new ConcurrentHashMap<>();
        final Map<Integer, Long> waitedMs = new ConcurrentHashMap<>();

        @Override
        public void onCompleted(Run<?, ?> run, TaskListener listener) {
            long now = System.nanoTime();
            Long workDone = workDoneNanos.get(run.getNumber());
            if (workDone != null) {
                waitedMs.put(run.getNumber(), TimeUnit.NANOSECONDS.toMillis(now - workDone));
            }
        }
    }

    /**
     * Notes when the build's own work is done. A post-build step runs after Jenkins ends the build's
     * processes, which walks every process on the machine, and just before the completion listeners.
     */
    public static class WorkDone extends Recorder {
        @Override
        public boolean perform(AbstractBuild<?, ?> build, Launcher launcher, BuildListener listener) {
            RunListener.all().get(WaitAfterTheBuild.class).workDoneNanos.put(build.getNumber(), System.nanoTime());
            return true;
        }

        @Override
        public BuildStepMonitor getRequiredMonitorService() {
            return BuildStepMonitor.NONE;
        }

        @TestExtension({"onceTheWriterIsBehindBuildsStopWaiting", "oneSlowWriteCostsOneBuildTheWaitNotEveryBuild"})
        public static class DescriptorImpl extends BuildStepDescriptor<Publisher> {
            @Override
            public boolean isApplicable(Class<? extends AbstractProject> jobType) {
                return true;
            }
        }
    }

    /**
     * The timer, once it is known to run after the listener that waits, as listeners of one ordinal go
     * by class name, with the step that starts it added to {@code project}.
     */
    private static WaitAfterTheBuild waitTimer(FreeStyleProject project) throws IOException {
        ExtensionList<RunListener> listeners = RunListener.all();
        WaitAfterTheBuild timer = listeners.get(WaitAfterTheBuild.class);
        assertTrue(listeners.indexOf(listeners.get(BuildDataCollector.class)) < listeners.indexOf(timer),
                "the timer runs after the listener that waits for the write: " + listeners);
        project.getPublishersList().add(new WorkDone());
        return timer;
    }

    private static long waited(WaitAfterTheBuild timer, int build) {
        Long ms = timer.waitedMs.get(build);
        assertNotNull(ms, "build " + build + " ran its post-build step and reached the completion listeners");
        return ms;
    }

    @Test
    void onceTheWriterIsBehindBuildsStopWaiting() throws Exception {
        System.setProperty(RecordingQueue.WAIT_PROPERTY, "8");
        recorderThatHangs();
        FreeStyleProject app = j.createFreeStyleProject("app");
        WaitAfterTheBuild timer = waitTimer(app);

        j.buildAndAssertSuccess(app);
        long first = waited(timer, 1);
        j.buildAndAssertSuccess(app);
        long second = waited(timer, 2);

        assertTrue(first >= 8000, "the first build waits for its write, " + first + "ms");
        assertTrue(second < 8000, "the second does not wait behind a write that is already late, " + second + "ms");
        assertTrue(logs.getMessages().stream().anyMatch(m -> m.contains("app #1") && m.contains("longer than 8s")),
                String.valueOf(logs.getMessages()));
    }

    @Test
    void oneSlowWriteCostsOneBuildTheWaitNotEveryBuild() throws Exception {
        // writes that each finish, just slowly, as when another process holds the database
        System.setProperty(RecordingQueue.WAIT_PROPERTY, "2");
        RecordingQueue.recorder = run -> {
            started.add(run.getFullDisplayName());
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        FreeStyleProject app = j.createFreeStyleProject("app");
        WaitAfterTheBuild timer = waitTimer(app);
        j.buildAndAssertSuccess(app);
        long first = waited(timer, 1);
        awaitStarted(1);
        Thread.sleep(1500);
        j.buildAndAssertSuccess(app);
        long second = waited(timer, 2);

        assertTrue(first >= 2000, "the first build waits out its write, " + first + "ms");
        assertTrue(second < 2000, "the next one does not wait again, " + second + "ms");
        assertEquals(1, logs.getMessages().stream().filter(m -> m.contains("took longer than")).count(),
                String.valueOf(logs.getMessages()));
    }

    @Test
    void aFullQueueSkipsTheBuildAndSaysSo() throws Exception {
        System.setProperty(RecordingQueue.WAIT_PROPERTY, "0");
        System.setProperty(RecordingQueue.CAPACITY_PROPERTY, "1");
        recorderThatHangs();
        FreeStyleProject app = j.createFreeStyleProject("app");

        j.buildAndAssertSuccess(app);
        awaitStarted(1);
        j.buildAndAssertSuccess(app);
        j.buildAndAssertSuccess(app);

        assertTrue(logs.getMessages().stream().anyMatch(m -> m.contains("app #3") && m.contains("not recorded")),
                String.valueOf(logs.getMessages()));
        release.countDown();
        awaitStarted(2);
        assertEquals(List.of("app #1", "app #2"), started);
    }

    @Test
    void aStuckWriteWarnsOnceNotForEveryBuild() throws Exception {
        System.setProperty(RecordingQueue.WAIT_PROPERTY, "1");
        recorderThatHangs();
        FreeStyleProject app = j.createFreeStyleProject("app");
        for (int i = 0; i < 4; i++) {
            j.buildAndAssertSuccess(app);
        }
        long warnings = logs.getMessages().stream().filter(m -> m.contains("took longer than")).count();
        assertEquals(1, warnings, String.valueOf(logs.getMessages()));
    }

    @Test
    void excludedJobsAreNotQueued() throws Exception {
        DoraGlobalConfiguration.get().setExcludedJobPattern("app");
        recorderThatHangs();
        FreeStyleProject app = j.createFreeStyleProject("app");
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> j.buildAndAssertSuccess(app));
        assertEquals(List.of(), started);
    }

    @Test
    void stoppingDoesNotHangOnAStuckWrite() throws Exception {
        System.setProperty(RecordingQueue.WAIT_PROPERTY, "0");
        recorderThatHangs();
        FreeStyleProject app = j.createFreeStyleProject("app");
        j.buildAndAssertSuccess(app);
        awaitStarted(1);
        // the drain gives up after 10 s and the store does not wait on the stuck write
        assertTimeoutPreemptively(Duration.ofSeconds(30), RecordingQueue::shutdown);
        RecordingQueue.start();
    }

    @Test
    void jenkinsCanCallTheShutdownHook() throws Exception {
        // Jenkins calls a @Terminator reflectively and fails with IllegalAccessException on a non-public class
        Method shutdown = RecordingQueue.class.getMethod("shutdown");
        assertTrue(shutdown.isAnnotationPresent(Terminator.class));
        assertTrue(Modifier.isPublic(RecordingQueue.class.getModifiers()));
        assertTrue(Modifier.isStatic(shutdown.getModifiers()));
        Method start = RecordingQueue.class.getMethod("start");
        assertTrue(start.isAnnotationPresent(hudson.init.Initializer.class));
        assertTrue(Modifier.isStatic(start.getModifiers()));
    }

    @Test
    void shuttingDownWritesWhatIsQueuedAndClosesTheStore() throws Exception {
        recorderThatHangs();
        System.setProperty(RecordingQueue.WAIT_PROPERTY, "0");
        FreeStyleProject app = j.createFreeStyleProject("app");
        j.buildAndAssertSuccess(app);
        j.buildAndAssertSuccess(app);
        awaitStarted(1);
        release.countDown();
        RecordingQueue.shutdown();
        RecordingQueue.start();
        assertEquals(List.of("app #1", "app #2"), started, "both queued builds are written before it stops");
    }

    @Test
    void onHealthyStorageTheBuildIsStoredWhenItFinishes() throws Exception {
        FreeStyleProject app = j.createFreeStyleProject("app");
        j.buildAndAssertSuccess(app);
        assertEquals(1, MetricsStore.getInstance().getBuilds("app", 0, Long.MAX_VALUE).size());
    }
}
