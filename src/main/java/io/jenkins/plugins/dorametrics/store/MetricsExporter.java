package io.jenkins.plugins.dorametrics.store;

import io.jenkins.plugins.dorametrics.JobVisibility;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.export.ExportStorageConfig;
import io.jenkins.plugins.dorametrics.store.MetricsStore.BuildRecord;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;

import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Objects;
import java.util.TimeZone;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import static io.jenkins.plugins.dorametrics.util.JsonValues.orNull;

/**
 * Builds metrics snapshots and delegates upload to the configured storage backend.
 * Upload logic lives in each ExportStorageConfig implementation, not here.
 */
public class MetricsExporter {

    private static final Logger LOGGER = Logger.getLogger(MetricsExporter.class.getName());

    static final String SNAPSHOT_PREFIX = "dora-export-";
    static final String SNAPSHOT_SUFFIX = ".json.part";
    /** The names {@link #createSnapshot} gives: digits between that prefix and suffix. */
    private static final Pattern SNAPSHOT_NAME =
            Pattern.compile(Pattern.quote(SNAPSHOT_PREFIX) + "[0-9]+" + Pattern.quote(SNAPSHOT_SUFFIX));
    /** The snapshot files of the exports running now. Guards creating them and removing leftovers. */
    private static final Set<Path> IN_USE = new HashSet<>();
    private static final SecureRandom NAMES = new SecureRandom();
    private static final Set<OpenOption> CREATE = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);

    /**
     * Exports the builds that finished after {@code afterMs} and up to {@code untilMs}, to a
     * file named after the moment of the export so that no export overwrites another.
     * Throws when the export did not go through, so the caller can try the same window again.
     *
     * @return how many builds were exported; 0 when nothing finished in the window
     */
    public static int exportFinishedBetween(long afterMs, long untilMs) throws Exception {
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        ExportStorageConfig storageConfig = config != null ? config.getExportStorage() : null;
        if (storageConfig == null) {
            throw new IllegalStateException("Export enabled but no storage configured");
        }
        MetricsStore store = MetricsStore.getInstance();
        // written to a file as the builds are read and sent from there, so a long window is never held in memory
        SnapshotFile snapshot = createSnapshot(store);
        try (snapshot) {
            int builds;
            try (Writer out = new BufferedWriter(new OutputStreamWriter(new ChannelOutput(snapshot.channel),
                    StandardCharsets.UTF_8))) {
                builds = writeSnapshot(store, afterMs, untilMs, JobVisibility.excludedForEveryone(config, store), out);
            }
            if (builds == 0) {
                LOGGER.fine("No builds finished since the last export, nothing to send");
                return 0;
            }
            snapshot.written();
            storageConfig.upload(snapshot, fileName(untilMs));
            LOGGER.info("Exported snapshot: " + builds + " builds to " + storageConfig.getStorageType());
            return builds;
        } finally {
            try {
                Files.deleteIfExists(snapshot.path);
            } finally {
                synchronized (IN_USE) {
                    IN_USE.remove(snapshot.path);
                }
            }
        }
    }

    /**
     * A new file next to the database, or in the temporary directory for a store opened without a
     * file. It is created owner only and never through a link, and kept open: it is written, read
     * back and sent through that one channel and never opened by name again, so whoever can write
     * the directory cannot make the upload read another file.
     */
    private static SnapshotFile createSnapshot(MetricsStore store) throws IOException {
        File db = store.getDatabaseFile();
        File parent = db != null ? db.getParentFile() : null;
        Path dir = parent != null && parent.isDirectory() ? parent.toPath()
                : Path.of(System.getProperty("java.io.tmpdir"));
        synchronized (IN_USE) {
            for (int attempt = 0; ; attempt++) {
                Path file = dir.resolve(SNAPSHOT_PREFIX + Long.toUnsignedString(NAMES.nextLong()) + SNAPSHOT_SUFFIX)
                        .toAbsolutePath().normalize();
                FileChannel channel;
                try {
                    channel = file.getFileSystem().supportedFileAttributeViews().contains("posix")
                            ? FileChannel.open(file, CREATE, PosixFilePermissions.asFileAttribute(
                                    PosixFilePermissions.fromString("rw-------")))
                            : FileChannel.open(file, CREATE);
                } catch (FileAlreadyExistsException e) {
                    if (attempt < 100) {
                        continue;
                    }
                    throw e;
                }
                IN_USE.add(file);
                return new SnapshotFile(file, channel);
            }
        }
    }

    /** The snapshot's file, open from its creation, and what of it was written. */
    private static final class SnapshotFile implements ExportStorageConfig.Snapshot, Closeable {
        final Path path;
        final FileChannel channel;
        private long length;

        SnapshotFile(Path path, FileChannel channel) {
            this.path = path;
            this.channel = channel;
        }

        /** Fixes what is sent: the bytes written so far. */
        void written() throws IOException {
            length = channel.position();
        }

        @Override
        public long length() {
            return length;
        }

        @Override
        public InputStream open() {
            return new ChannelInput(channel, length);
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }

    /** Writes to the snapshot's channel, which stays open when this is closed. */
    private static final class ChannelOutput extends OutputStream {
        private final FileChannel channel;

        ChannelOutput(FileChannel channel) {
            this.channel = channel;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            ByteBuffer buffer = ByteBuffer.wrap(b, off, len);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
        }
    }

    /**
     * Reads the snapshot's channel from the first byte up to its length, at positions of its own,
     * so every reader starts at the beginning. The channel stays open when this is closed.
     */
    private static final class ChannelInput extends InputStream {
        private final FileChannel channel;
        private final long end;
        private long position;

        ChannelInput(FileChannel channel, long end) {
            this.channel = channel;
            this.end = end;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) {
                return 0;
            }
            if (position >= end) {
                return -1;
            }
            int n = channel.read(ByteBuffer.wrap(b, off, (int) Math.min(len, end - position)), position);
            if (n < 0) {
                return -1;
            }
            position += n;
            return n;
        }
    }

    /**
     * Removes the snapshot files that exports left in {@code dir} when they never got to delete
     * them, as when the controller was stopped during one. Only regular files named as this class
     * names them, directly in that directory, and never the file of an export running now.
     */
    static void removeLeftovers(Path dir) {
        synchronized (IN_USE) {
            try (DirectoryStream<Path> files = Files.newDirectoryStream(dir)) {
                for (Path file : files) {
                    Path path = file.toAbsolutePath().normalize();
                    Path name = path.getFileName();
                    if (name == null || !SNAPSHOT_NAME.matcher(name.toString()).matches() || IN_USE.contains(path)
                            || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                        continue;
                    }
                    try {
                        long size = Files.size(path);
                        Files.delete(path);
                        LOGGER.info("Removed " + path + ", " + size + " bytes a cloud export left unfinished");
                    } catch (IOException e) {
                        LOGGER.log(Level.WARNING, "Could not remove " + path + ", left by a cloud export", e);
                    }
                }
            } catch (IOException | DirectoryIteratorException e) {
                LOGGER.log(Level.WARNING, "Could not look for files left by cloud exports in " + dir, e);
            }
        }
    }

    /**
     * Writes the snapshot of the builds that finished in the window as they are read, the same
     * text {@link #buildSnapshot} makes of them, and returns how many there were. Writes nothing
     * when there were none. Throws when the read fails, so a window is never sent in part, nor
     * taken for one without builds.
     */
    static int writeSnapshot(MetricsStore store, long afterMs, long untilMs, Set<String> excludedJobs, Writer out)
            throws SQLException, IOException {
        long[] counts = {0, 0};
        store.streamBuildsFinishedBetween(afterMs, untilMs, excludedJobs, new MetricsStore.BuildSink() {
            @Override
            public void start(long total) throws IOException {
                counts[0] = total;
                if (total > 0) {
                    out.write("{\n  \"exported_at\": " + untilMs + ",\n  \"total_builds\": " + total + ",\n  \"builds\": ");
                }
            }

            @Override
            public void build(BuildRecord b, List<MetricsStore.StageRecord> stages) throws IOException {
                // as toString(2) prints the whole snapshot: a single build on the line of the
                // array, more than one each on a line of its own
                if (counts[0] == 1) {
                    out.write("[" + snapshotJson(b, stages).toString(2, 2) + "]");
                } else {
                    out.write(counts[1] == 0 ? "  [\n    " : ",\n    ");
                    out.write(snapshotJson(b, stages).toString(2, 4));
                }
                counts[1]++;
            }
        });
        if (counts[1] != counts[0]) {
            throw new IllegalStateException("Read " + counts[1] + " builds for an export of " + counts[0]);
        }
        if (counts[1] > 1) {
            out.write("\n  ]");
        }
        if (counts[1] > 0) {
            out.write("\n}");
        }
        return (int) counts[1];
    }

    static String fileName(long exportedAtMs) {
        SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd");
        SimpleDateFormat stamp = new SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'");
        day.setTimeZone(TimeZone.getTimeZone("UTC"));
        stamp.setTimeZone(TimeZone.getTimeZone("UTC"));
        Date at = new Date(exportedAtMs);
        return "dora-metrics/" + day.format(at) + "/snapshot-" + stamp.format(at) + ".json";
    }

    /**
     * Export a full dump for testing/debugging.
     */
    public static String exportFullDump(int days) {
        MetricsStore store = MetricsStore.getInstance();
        long now = System.currentTimeMillis();
        long fromMs = now - ((long) days * 86400_000);
        List<BuildRecord> builds = store.getAllBuilds(fromMs, now,
                JobVisibility.excludedForEveryone(DoraGlobalConfiguration.get(), store));
        return buildSnapshot(builds, store, now);
    }

    static String buildSnapshot(List<BuildRecord> builds, MetricsStore store, long timestamp) {
        JSONObject snapshot = new JSONObject();
        snapshot.put("exported_at", timestamp);
        snapshot.put("total_builds", builds.size());

        JSONArray buildsArr = new JSONArray();
        java.util.Map<Long, List<MetricsStore.StageRecord>> stagesByBuild = store.getStagesByBuild(
                builds.stream().map(b -> b.id).collect(java.util.stream.Collectors.toList()));
        for (BuildRecord b : builds) {
            buildsArr.add(snapshotJson(b, stagesByBuild.getOrDefault(b.id, java.util.Collections.emptyList())));
        }
        snapshot.put("builds", buildsArr);
        return snapshot.toString(2);
    }

    private static JSONObject snapshotJson(BuildRecord b, List<MetricsStore.StageRecord> stages) {
        JSONObject bj = new JSONObject();
        bj.put("job", b.jobName);
        bj.put("build", b.buildNumber);
        bj.put("timestamp", b.timestamp);
        bj.put("duration_ms", b.durationMs);
        bj.put("result", b.result);
        bj.put("trigger", orNull(b.triggerType));
        bj.put("branch", orNull(b.branch));

        JSONArray stagesArr = new JSONArray();
        for (MetricsStore.StageRecord s : stages) {
            JSONObject sj = new JSONObject();
            sj.put("name", s.stageName);
            sj.put("duration_ms", s.durationMs);
            sj.put("result", s.result);
            stagesArr.add(sj);
        }
        bj.put("stages", stagesArr);
        return bj;
    }
}
