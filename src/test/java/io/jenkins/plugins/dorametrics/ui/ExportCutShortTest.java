package io.jenkins.plugins.dorametrics.ui;

import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.StoreUnavailableException;
import io.jenkins.plugins.dorametrics.store.TestStores;
import net.sf.json.JSONException;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.Locale;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The export reads its builds three at a time here. One whose read fails on a later page stops
 * after the pages before it. Once the answer is under way it cannot become an error, so a JSON
 * export is left unclosed and does not parse, and a CSV export ends after its last complete row.
 * One that fails on its first page has sent nothing yet and answers 503, as every other read of
 * the API does, and never as an empty period.
 */
@WithJenkins
class ExportCutShortTest {

    private static final long HOUR = 3_600_000L;

    private JenkinsRule j;
    private long now;

    @TempDir
    Path dir;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
        now = System.currentTimeMillis();
    }

    /** Five builds, the one at {@code unreadable} with text too long to read. */
    private void store(int unreadable) {
        MetricsStore writer = TestStores.at(dir);
        for (int i = 1; i <= 5; i++) {
            writer.insertBuild("app", i, now - (10 - i) * HOUR, 1000, "SUCCESS", "SCM",
                    i == unreadable ? "b".repeat(2000) : "main");
        }
        writer.close();
        MetricsStore.setInstance(TestStores.pagedBy(TestStores.readingTextUpTo(dir, 1000), 3));
    }

    /** A response as it came over the connection: its status line and headers, the body that arrived, and whether it all did. */
    private record Raw(String head, String body, boolean ended) {}

    private Raw get(String path) throws IOException {
        URL url = j.getURL();
        try (Socket socket = new Socket(url.getHost(), url.getPort())) {
            socket.setSoTimeout(30_000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET " + url.getPath() + path + " HTTP/1.1\r\nHost: " + url.getHost() + ":" + url.getPort()
                    + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = socket.getInputStream();
            String head = readUntil(in, "\r\n\r\n");
            for (String line : head.split("\r\n")) {
                if (line.toLowerCase(Locale.ROOT).startsWith("content-length:")) {
                    int length = Integer.parseInt(line.substring("content-length:".length()).trim());
                    byte[] body = in.readNBytes(length);
                    return new Raw(head, new String(body, StandardCharsets.UTF_8), body.length == length);
                }
            }
            assertTrue(head.toLowerCase(Locale.ROOT).contains("transfer-encoding: chunked"), head);
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            for (int chunks = 0; chunks < 100_000; chunks++) {
                String size = readUntil(in, "\r\n");
                if (size == null || size.isEmpty()) {
                    return new Raw(head, body.toString(StandardCharsets.UTF_8), false);
                }
                int length = Integer.parseInt(size.trim(), 16);
                if (length == 0) {
                    return new Raw(head, body.toString(StandardCharsets.UTF_8), true);
                }
                byte[] chunk = in.readNBytes(length);
                body.write(chunk);
                if (chunk.length < length || readUntil(in, "\r\n") == null) {
                    return new Raw(head, body.toString(StandardCharsets.UTF_8), false);
                }
            }
            throw new AssertionError("too many chunks");
        }
    }

    /** The text up to {@code end}, or null when the connection closed first. */
    private static String readUntil(InputStream in, String end) throws IOException {
        ByteArrayOutputStream read = new ByteArrayOutputStream();
        for (int b = in.read(); b >= 0; b = in.read()) {
            read.write(b);
            String text = read.toString(StandardCharsets.ISO_8859_1);
            if (text.endsWith(end)) {
                return text.substring(0, text.length() - end.length());
            }
        }
        return null;
    }

    private HttpResponse<String> javaClient(String path) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(j.getURL() + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void aJsonExportThatCannotBeReadToTheEndDoesNotParse() throws Exception {
        store(4);
        try (LogRecorder logs = new LogRecorder().record(DoraApiAction.class, Level.WARNING).capture(10)) {
            Raw raw = get("dora-api/export?days=1");
            assertTrue(raw.head().startsWith("HTTP/1.1 200"), raw.head());
            assertTrue(raw.ended(), "the response itself ends normally");
            assertTrue(raw.body().startsWith("{\"period_days\":1,\"time_zone\":\"" + ZoneId.systemDefault().getId()
                            + "\",\"total_builds\":5,\"builds\":[{\"job\":\"app\",\"build\":1,"),
                    raw.body());
            assertEquals(3, raw.body().split("\"job\":").length - 1, raw.body());
            assertTrue(raw.body().endsWith("\"branch\":\"main\"}"), raw.body());
            assertThrows(JSONException.class, () -> JSONObject.fromObject(raw.body()));
            HttpResponse<String> client = javaClient("dora-api/export?days=1");
            assertEquals(200, client.statusCode());
            assertEquals(raw.body(), client.body());
            assertTrue(logs.getMessages().contains("The export was cut short after 3 builds, reading them failed"),
                    logs.getMessages().toString());
        }
    }

    @Test
    void aCsvExportThatCannotBeReadToTheEndStopsAfterItsLastCompleteRow() throws Exception {
        store(4);
        try (LogRecorder logs = new LogRecorder().record(DoraApiAction.class, Level.WARNING).capture(10)) {
            Raw raw = get("dora-api/export?days=1&format=csv");
            assertTrue(raw.head().startsWith("HTTP/1.1 200"), raw.head());
            assertTrue(raw.ended(), "the response itself ends normally");
            assertEquals("job_name,build_number,timestamp,duration_ms,result,trigger_type,branch\n"
                    + "app,1," + (now - 9 * HOUR) + ",1000,SUCCESS,SCM,main\n"
                    + "app,2," + (now - 8 * HOUR) + ",1000,SUCCESS,SCM,main\n"
                    + "app,3," + (now - 7 * HOUR) + ",1000,SUCCESS,SCM,main\n", raw.body());
            assertEquals(raw.body(), javaClient("dora-api/export?days=1&format=csv").body());
            assertTrue(logs.getMessages().contains("The export was cut short after 3 builds, reading them failed"),
                    logs.getMessages().toString());
        }
    }

    @Test
    void anExportThatCannotReadItsFirstBuildAnswers503() throws Exception {
        assertUnavailable(1);
    }

    @Test
    void anExportThatCannotReadItsFirstPageSendsNoBuildOfIt() throws Exception {
        assertUnavailable(2);
    }

    private void assertUnavailable(int unreadable) throws Exception {
        store(unreadable);
        LogRecorder logs = new LogRecorder().record(DoraApiAction.class, Level.WARNING)
                .record(MetricsStore.class, Level.WARNING).capture(10);
        String unavailable = new JSONObject().element("error", StoreUnavailableException.MESSAGE).toString();
        for (String format : new String[] {"", "&format=csv"}) {
            Raw raw = get("dora-api/export?days=1" + format);
            assertTrue(raw.head().startsWith("HTTP/1.1 503"), raw.head());
            assertTrue(raw.head().toLowerCase(Locale.ROOT).contains("content-type: application/json"), raw.head());
            assertFalse(raw.head().toLowerCase(Locale.ROOT).contains("content-disposition"), raw.head());
            assertTrue(raw.ended());
            assertEquals(unavailable, raw.body(), "no empty period and no SQLite text");
            assertEquals(503, javaClient("dora-api/export?days=1" + format).statusCode());
        }
        // the store says why, once for the outage, and only in the log
        assertTrue(logs.getMessages().stream().anyMatch(m -> m.startsWith("Pipeline DORA Metrics: cannot read the database at")),
                logs.getMessages().toString());
        assertFalse(logs.getMessages().contains("Failed to query all builds"), logs.getMessages().toString());
        logs.close();
    }
}
