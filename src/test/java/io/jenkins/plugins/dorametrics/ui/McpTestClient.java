package io.jenkins.plugins.dorametrics.ui;

import net.sf.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A small MCP client for the tests: JSON-RPC over the two HTTP transports of the MCP Server
 * plugin, SSE and Streamable HTTP, signed in with an API token in the Authorization header as
 * an agent would be. Written against the wire protocol so the tests do not depend on the
 * plugin's own test helpers or on a version of the MCP Java SDK.
 */
final class McpTestClient implements AutoCloseable {

    enum Transport { SSE, STREAMABLE }

    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final Transport transport;
    private final URI base;
    private final String authorization;
    private final AtomicInteger ids = new AtomicInteger();

    private InputStream sseBody;
    private final BlockingQueue<Event> sseEvents = new LinkedBlockingQueue<>();
    private URI messageUri;

    private String sessionId;
    private String protocolVersion;

    private record Event(String name, String data) {
    }

    /** Put on the queue when the SSE stream ends. */
    private static final Event END = new Event("", "");
    private volatile IOException sseFailure;

    /** What a tool call answered: the error flag and the text of its first content item. */
    record ToolResult(boolean isError, String text) {

        /**
         * The tool's own JSON. Before 0.104 the MCP Server plugin sends it as the whole text,
         * from 0.104 on it wraps it as {@code {"status", "message", "result"}}.
         */
        JSONObject data() {
            JSONObject json = JSONObject.fromObject(text);
            return json.has("status") && json.has("result") ? json.getJSONObject("result") : json;
        }
    }

    private McpTestClient(Transport transport, URI base, String authorization) {
        this.transport = transport;
        this.base = base;
        this.authorization = authorization;
    }

    /** Connects and initializes a session, as {@code user} with {@code token}, or anonymously when user is null. */
    static McpTestClient open(Transport transport, URL jenkins, String user, String token) throws Exception {
        // Jenkins ignores an Authorization header that is not Basic, so the caller stays anonymous.
        // A request that carries one is not asked for a crumb, so it reaches the tools.
        String authorization = user == null ? "Bearer anonymous" : "Basic " + Base64.getEncoder()
                .encodeToString((user + ":" + token).getBytes(StandardCharsets.UTF_8));
        McpTestClient client = new McpTestClient(transport, jenkins.toURI(), authorization);
        try {
            if (transport == Transport.SSE) {
                client.openSse();
            }
            JSONObject init = client.request("initialize", new JSONObject()
                    .element("protocolVersion", "2025-03-26")
                    .element("capabilities", new JSONObject())
                    .element("clientInfo", new JSONObject().element("name", "dora-metrics-tests").element("version", "1")));
            client.protocolVersion = init.getJSONObject("result").getString("protocolVersion");
            client.notify("notifications/initialized");
            return client;
        } catch (Exception | AssertionError e) {
            client.close();
            throw e;
        }
    }

    JSONObject listTools() throws Exception {
        return result(request("tools/list", new JSONObject()));
    }

    ToolResult call(String tool, JSONObject arguments) throws Exception {
        return call(tool, arguments, null);
    }

    /** The whole JSON-RPC response to a tools/call, an error included. */
    JSONObject callResponse(String tool, JSONObject arguments) throws Exception {
        return request("tools/call", new JSONObject().element("name", tool).element("arguments", arguments));
    }

    /** A tools/call, with {@code meta} sent as the request's {@code _meta} when not null. */
    ToolResult call(String tool, JSONObject arguments, JSONObject meta) throws Exception {
        JSONObject params = new JSONObject().element("name", tool).element("arguments", arguments);
        if (meta != null) {
            params.element("_meta", meta);
        }
        JSONObject result = result(request("tools/call", params));
        return new ToolResult(result.optBoolean("isError", false),
                result.getJSONArray("content").getJSONObject(0).getString("text"));
    }

    private static JSONObject result(JSONObject response) {
        if (response.has("error")) {
            throw new AssertionError("JSON-RPC error: " + response.get("error"));
        }
        return response.getJSONObject("result");
    }

    private void openSse() throws Exception {
        HttpResponse<InputStream> response = http.send(
                request(base.resolve("mcp-server/sse")).header("Accept", "text/event-stream").GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200) {
            response.body().close();
            throw new IOException("GET mcp-server/sse answered " + response.statusCode());
        }
        sseBody = response.body();
        Thread reader = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(sseBody, StandardCharsets.UTF_8))) {
                for (Event event; (event = nextEvent(in)) != null; ) {
                    sseEvents.add(event);
                }
            } catch (IOException e) {
                sseFailure = e;
            } finally {
                sseEvents.add(END);
            }
        }, "mcp-test-sse");
        reader.setDaemon(true);
        reader.start();
        Event endpoint = takeSseEvent();
        if (!"endpoint".equals(endpoint.name())) {
            throw new IOException("expected the endpoint event first, got " + endpoint);
        }
        // relative to the Jenkins URL, as the MCP Java SDK client resolves it
        messageUri = base.resolve(endpoint.data());
    }

    private Event takeSseEvent() throws Exception {
        Event event = sseEvents.poll(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        if (event == null) {
            throw new IOException("no SSE event within " + TIMEOUT);
        }
        if (event == END) {
            sseEvents.add(END);
            throw new IOException("the SSE stream ended", sseFailure);
        }
        return event;
    }

    /** The next server-sent event, or null at the end of the stream. */
    private static Event nextEvent(BufferedReader in) throws IOException {
        String name = "message";
        StringBuilder data = null;
        for (String line; (line = in.readLine()) != null; ) {
            if (line.isEmpty()) {
                if (data != null) {
                    return new Event(name, data.toString());
                }
                name = "message";
            } else if (line.startsWith("event:")) {
                name = line.substring("event:".length()).trim();
            } else if (line.startsWith("data:")) {
                data = data == null ? new StringBuilder() : data.append('\n');
                data.append(line.substring("data:".length()).trim());
            }
        }
        return data != null ? new Event(name, data.toString()) : null;
    }

    private JSONObject request(String method, JSONObject params) throws Exception {
        int id = ids.incrementAndGet();
        JSONObject message = new JSONObject().element("jsonrpc", "2.0").element("id", id)
                .element("method", method).element("params", params);
        if (transport == Transport.SSE) {
            post(messageUri, message);
            while (true) {
                Event event = takeSseEvent();
                if ("message".equals(event.name())) {
                    JSONObject response = JSONObject.fromObject(event.data());
                    if (response.optInt("id", -1) == id) {
                        return response;
                    }
                }
            }
        }
        // the request timeout ends at the headers, so the body read gets its own
        try {
            return http.sendAsync(streamable().POST(body(message)).build(), HttpResponse.BodyHandlers.ofInputStream())
                    .thenApply(response -> {
                        try {
                            return answer(response, method, id);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    })
                    .get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof UncheckedIOException io ? io.getCause() : e;
        }
    }

    /** The answer with this id in a Streamable HTTP response, as JSON or as server-sent events. */
    private JSONObject answer(HttpResponse<InputStream> response, String method, int id) throws IOException {
        if (sessionId == null) {
            sessionId = response.headers().firstValue("Mcp-Session-Id").orElse(null);
        }
        try (BufferedReader in = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            if (response.statusCode() != 200) {
                throw new IOException("POST mcp-server/mcp " + method + " answered " + response.statusCode());
            }
            if (!response.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream")) {
                StringBuilder json = new StringBuilder();
                for (String line; (line = in.readLine()) != null; ) {
                    json.append(line).append('\n');
                }
                return JSONObject.fromObject(json.toString());
            }
            for (Event event; (event = nextEvent(in)) != null; ) {
                JSONObject candidate = JSONObject.fromObject(event.data());
                if (candidate.optInt("id", -1) == id) {
                    return candidate;
                }
            }
            throw new IOException("the stream ended without an answer to " + method);
        }
    }

    private void notify(String method) throws Exception {
        JSONObject message = new JSONObject().element("jsonrpc", "2.0").element("method", method);
        if (transport == Transport.SSE) {
            post(messageUri, message);
            return;
        }
        HttpResponse<String> response = http.send(streamable().POST(body(message)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IOException("POST mcp-server/mcp " + method + " answered " + response.statusCode());
        }
    }

    private void post(URI uri, JSONObject message) throws Exception {
        HttpResponse<String> response = http.send(request(uri)
                .header("Content-Type", "application/json").POST(body(message)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IOException("POST " + uri.getPath() + " answered " + response.statusCode() + ": " + response.body());
        }
    }

    private HttpRequest.Builder streamable() {
        HttpRequest.Builder builder = request(base.resolve("mcp-server/mcp"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream");
        if (sessionId != null) {
            builder.header("Mcp-Session-Id", sessionId);
        }
        if (protocolVersion != null) {
            builder.header("MCP-Protocol-Version", protocolVersion);
        }
        return builder;
    }

    private HttpRequest.Builder request(URI uri) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri).timeout(TIMEOUT);
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        return builder;
    }

    private static HttpRequest.BodyPublisher body(JSONObject message) {
        return HttpRequest.BodyPublishers.ofString(message.toString(), StandardCharsets.UTF_8);
    }

    @Override
    public void close() throws IOException {
        if (sseBody != null) {
            sseBody.close();
        }
    }
}
