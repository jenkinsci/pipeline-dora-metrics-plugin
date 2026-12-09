package io.jenkins.plugins.dorametrics.export;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A snapshot sent as it is read reaches the endpoint as the same request its text made. */
@WithJenkins
class SnapshotFileUploadTest {

    private static final String SNAPSHOT = "{\n  \"builds\": [\"é😀\", \"a,b\"]\n}".repeat(10_000);

    private JenkinsRule j;
    private HttpServer server;
    private final List<String> requests = new ArrayList<>();
    private final List<byte[]> bodies = new ArrayList<>();

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        j = rule;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            byte[] body = ex.getRequestBody().readAllBytes();
            synchronized (requests) {
                requests.add(ex.getRequestMethod() + " " + ex.getRequestURI() + " type="
                        + ex.getRequestHeaders().getFirst("Content-Type") + " length="
                        + ex.getRequestHeaders().getFirst("Content-Length") + " auth="
                        + ex.getRequestHeaders().getFirst("Authorization"));
                bodies.add(body);
            }
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private static ExportStorageConfig.Snapshot snapshot() {
        byte[] bytes = SNAPSHOT.getBytes(StandardCharsets.UTF_8);
        return new ExportStorageConfig.Snapshot() {
            @Override
            public long length() {
                return bytes.length;
            }

            @Override
            public InputStream open() {
                return new ByteArrayInputStream(bytes);
            }
        };
    }

    @Test
    void anHttpEndpointGetsTheSnapshotAsItGotTheText() throws Exception {
        HttpExportConfig http = new HttpExportConfig();
        http.setUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/snapshots");
        http.upload(SNAPSHOT, "snapshot.json");
        http.upload(snapshot(), "snapshot.json");
        assertEquals(2, requests.size());
        assertEquals(requests.get(0), requests.get(1));
        assertEquals("POST /snapshots type=application/json length="
                + SNAPSHOT.getBytes(StandardCharsets.UTF_8).length + " auth=null", requests.get(1));
        assertArrayEquals(bodies.get(0), bodies.get(1));
        assertArrayEquals(SNAPSHOT.getBytes(StandardCharsets.UTF_8), bodies.get(1));
    }

    @Test
    void aStorageTypeThatOnlyTakesTextGetsTheSnapshotsText() throws Exception {
        List<String> uploaded = new ArrayList<>();
        ExportStorageConfig textOnly = new ExportStorageConfig() {
            @Override public String getStorageType() { return "Text only"; }
            @Override public String getCredentialsId() { return null; }

            @Override
            public void upload(String data, String fileName) {
                uploaded.addAll(Arrays.asList(data, fileName));
            }
        };
        textOnly.upload(snapshot(), "dora-metrics/snapshot.json");
        assertEquals(List.of(SNAPSHOT, "dora-metrics/snapshot.json"), uploaded);
    }
}
