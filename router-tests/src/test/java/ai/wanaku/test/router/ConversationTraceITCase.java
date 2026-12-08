package ai.wanaku.test.router;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import ai.wanaku.test.client.ForwardsClient;
import ai.wanaku.test.client.RawMcpClient;
import ai.wanaku.test.config.TestConfiguration;
import ai.wanaku.test.managers.WanakuServerManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.BooleanNode;

import static org.awaitility.Awaitility.await;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

@Timeout(120)
class ConversationTraceITCase {
    private static final String CONVERSATIONS = "/api/v1/conversations";
    private static final String TRACES = "/api/v1/traces";
    private static final String TRACE_ID = "11111111111111111111111111111111";
    private static final String HTTP_TRACE_ID = "22222222222222222222222222222222";
    private static final String REMOTE_PARENT = "aaaaaaaaaaaaaaaa";
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private TestConfiguration config;
    private WanakuServerManager server;

    @BeforeEach
    void requireManagedServer() {
        assumeThat(Boolean.getBoolean("wanaku.test.server.conversation-trace"))
                .as("The server must support the conversation trace filters")
                .isTrue();
        config = TestConfiguration.fromSystemProperties();
        assumeThat(config.getServerBinaryPath() != null && Files.exists(config.getServerBinaryPath()))
                .as("A managed Wanaku server binary is required")
                .isTrue();
        assumeThat(System.getProperty("wanaku.test.external.mgmt.port"))
                .as("Trace tests need an isolated process-local store")
                .isNull();
    }

    @AfterEach
    void stopServer() {
        try {
            if (server != null) {
                server.stop();
            }
        } finally {
            http.close();
        }
    }

    @Test
    void correlatesMcpRequestsAndReportsFullTotalsOnEachPage() throws Exception {
        startServer(32);
        sendUnsupported("agent-turn", traceparent(TRACE_ID, REMOTE_PARENT), null);
        JsonNode first = awaitTimeline(TRACES + "/" + TRACE_ID, 1).path("spans").get(0);
        assertThat(first.path("parent_span_id").asText()).isEqualTo(REMOTE_PARENT);
        String firstSpanId = first.path("span_id").asText();
        assertThat(firstSpanId).matches("[0-9a-f]{16}");

        sendUnsupported("agent-turn", traceparent(HTTP_TRACE_ID, REMOTE_PARENT), traceparent(TRACE_ID, firstSpanId));
        JsonNode full = awaitTimeline(CONVERSATIONS + "/agent-turn", 2);
        assertThat(full.path("total").asInt()).isEqualTo(2);
        assertThat(full.path("requests_with_remote_parent").asInt()).isEqualTo(2);
        assertThat(full.path("requests_with_retained_parent").asInt()).isEqualTo(1);
        assertThat(full.path("correlation_incomplete")).isEqualTo(BooleanNode.FALSE);
        assertThat(full.toString()).doesNotContain("private-payload");

        JsonNode page = data(CONVERSATIONS + "/agent-turn?offset=1&limit=1");
        assertThat(page.path("spans").size()).isEqualTo(1);
        for (String field : new String[] {"total", "requests", "observed_us", "unobserved_us", "category_totals"}) {
            assertThat(page.path(field)).as(field).isEqualTo(full.path(field));
        }
        JsonNode child = page.path("spans").get(0);
        assertThat(child.path("trace_id").asText()).isEqualTo(TRACE_ID);
        assertThat(child.path("parent_span_id").asText()).isEqualTo(firstSpanId);
        assertThat(child.path("links").size()).isEqualTo(1);
        assertThat(child.at("/links/0/trace_id").asText()).isEqualTo(HTTP_TRACE_ID);
        assertThat(child.at("/links/0/span_id").asText()).isEqualTo(REMOTE_PARENT);
        assertThat(child.path("category").asText()).isEqualTo("mcp_request");
        assertThat(child.path("status").asText()).isEqualTo("error");
        assertThat(child.at("/attributes/http_status").asInt()).isEqualTo(200);
        assertThat(child.path("exclusive_us").asLong(-1))
                .isBetween(0L, child.path("inclusive_us").asLong(-1));
        assertThat(get(TRACES + "/" + HTTP_TRACE_ID).statusCode()).isEqualTo(404);

        JsonNode listed = data(CONVERSATIONS + "?conversation_prefix=agent-&limit=1");
        assertThat(listed.path("total").asInt()).isEqualTo(1);
        assertThat(listed.at("/conversations/0/conversation_id").asText()).isEqualTo("agent-turn");
        assertThat(listed.at("/conversations/0/trace_count").asInt()).isEqualTo(1);
        long latestStart = listed.at("/conversations/0/last_start_unix_us").asLong();
        assertThat(latestStart).isPositive();
        assertThat(data(CONVERSATIONS + "?since_unix_us=" + (latestStart + 1))
                        .path("total")
                        .asInt(-1))
                .isZero();
        assertThat(get(CONVERSATIONS + "?limit=501").statusCode()).isEqualTo(400);
    }

    @Test
    void invalidParentStartsAnIndependentTraceInTheSameConversation() throws Exception {
        startServer(32);
        sendUnsupported("uncorrelated", traceparent("0".repeat(32), REMOTE_PARENT), null);
        sendUnsupported("uncorrelated", null, null);
        JsonNode timeline = awaitTimeline(CONVERSATIONS + "/uncorrelated", 2);
        assertThat(timeline.path("correlation_incomplete")).isEqualTo(BooleanNode.TRUE);
        assertThat(timeline.path("requests_with_remote_parent").asInt(-1)).isZero();
        JsonNode first = timeline.at("/spans/0");
        JsonNode second = timeline.at("/spans/1");
        assertThat(first.hasNonNull("parent_span_id")).isFalse();
        assertThat(second.hasNonNull("parent_span_id")).isFalse();
        assertThat(first.path("trace_id").asText()).matches("[0-9a-f]{32}").isNotEqualTo("0".repeat(32));
        assertThat(second.path("trace_id").asText())
                .matches("[0-9a-f]{32}")
                .isNotEqualTo(first.path("trace_id").asText());
    }

    @Test
    void evictsWholeTracesAndResetsCountersOnClear() throws Exception {
        startServer(2);
        sendUnsupported("old-turn", traceparent(TRACE_ID, REMOTE_PARENT), null);
        sendUnsupported("old-turn", traceparent(TRACE_ID, REMOTE_PARENT), null);
        awaitTimeline(TRACES + "/" + TRACE_ID, 2);

        sendUnsupported("new-turn", traceparent(HTTP_TRACE_ID, REMOTE_PARENT), null);
        JsonNode retained = awaitTimeline(TRACES + "/" + HTTP_TRACE_ID, 1);
        assertThat(retained.at("/retention/evicted_traces").asLong()).isEqualTo(1);
        assertThat(retained.at("/retention/incomplete")).isEqualTo(BooleanNode.TRUE);
        assertThat(get(TRACES + "/" + TRACE_ID).statusCode()).isEqualTo(404);
        assertThat(get(CONVERSATIONS + "/old-turn").statusCode()).isEqualTo(404);

        HttpResponse<String> cleared =
                http.send(managementRequest(TRACES).DELETE().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(cleared.statusCode()).isEqualTo(200);
        assertThat(get(TRACES + "/" + HTTP_TRACE_ID).statusCode()).isEqualTo(404);
        JsonNode empty = data(CONVERSATIONS);
        assertThat(empty.path("total").asInt(-1)).isZero();
        assertThat(empty.at("/retention/evicted_traces").asLong(-1)).isZero();
        assertThat(empty.at("/retention/dropped_spans").asLong(-1)).isZero();
        assertThat(empty.at("/retention/incomplete")).isEqualTo(BooleanNode.FALSE);
    }

    @Test
    void recordsAnUploadRejectedBeforeTheMcpBodyIsRead() throws Exception {
        startServer(32);
        assertUploadStatus("oversized-upload", 64 * 1024 * 1024, "", 413);
        assertUploadTrace("oversized-upload", "rejected", 413);
    }

    @Test
    void recordsATimeoutWhileReadingTheMcpBody() throws Exception {
        startServer(32);
        assertUploadStatus("stalled-upload", 64, "{", 408);
        assertUploadTrace("stalled-upload", "timeout", 408);
    }

    private void assertUploadStatus(String conversation, int contentLength, String body, int status) throws Exception {
        URI mcp = URI.create(server.getMcpBaseUrl());
        try (Socket upload = new Socket()) {
            upload.connect(new InetSocketAddress(mcp.getHost(), mcp.getPort()), 5_000);
            upload.setSoTimeout(5_000);
            // Keep the connection open so a partial upload reaches the server's read timeout.
            String request = "POST /default/mcp HTTP/1.1\r\n"
                    + "Host: localhost\r\n"
                    + "Connection: close\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + contentLength + "\r\n"
                    + "X-Conversation-Id: " + conversation + "\r\n\r\n"
                    + body;
            upload.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            var response =
                    new BufferedReader(new InputStreamReader(upload.getInputStream(), StandardCharsets.US_ASCII));
            assertThat(response.readLine()).startsWith("HTTP/1.1 " + status + " ");
        }
    }

    private void assertUploadTrace(String conversation, String outcome, int status) {
        JsonNode span = awaitTimeline(CONVERSATIONS + "/" + conversation, 1).at("/spans/0");
        assertThat(span.path("category").asText()).isEqualTo("mcp_request");
        assertThat(span.path("status").asText()).isEqualTo(outcome);
        assertThat(span.at("/attributes/http_status").asInt()).isEqualTo(status);
    }

    @Test
    void tracesSuccessfulForwardedToolCall() throws Exception {
        assertForwardedToolOutcome(false, "ok");
    }

    @Test
    void tracesToolErrorOverSuccessfulHttpTransport() throws Exception {
        assertForwardedToolOutcome(true, "error");
    }

    private void assertForwardedToolOutcome(boolean toolError, String expectedStatus) throws Exception {
        startServer(32);
        try (var upstream = new TraceToolUpstream();
                var client = new RawMcpClient(server.getMcpBaseUrl() + "/default/mcp")) {
            upstream.start("conversation-trace");
            new ForwardsClient(server.getBaseUrl(), null).add("trace-upstream", upstream.endpoint(), "default");
            client.initialize();
            // Forward discovery runs asynchronously after registration.
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                var response = client.send(
                        """
                        {"jsonrpc":"2.0","id":1,"method":"tools/list"}
                        """);
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(mapper.readTree(response.body()).at("/result/tools"))
                        .anyMatch(tool ->
                                TraceToolUpstream.TOOL.equals(tool.path("name").asText()));
            });
            var response = client.send(
                    """
                    {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{
                      "name":"%s","arguments":{"fail":%b},"_meta":{"traceparent":"%s"}
                    }}
                    """
                            .formatted(TraceToolUpstream.TOOL, toolError, traceparent(TRACE_ID, REMOTE_PARENT)));
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            JsonNode result = mapper.readTree(response.body()).required("result");
            assertThat(result.required("isError")).isEqualTo(BooleanNode.valueOf(toolError));
            assertThat(result.at("/content/0/text").asText()).isEqualTo(TraceToolUpstream.RESULT_TEXT);

            JsonNode timeline = awaitTimeline(TRACES + "/" + TRACE_ID, 1);
            JsonNode root = spanByCategory(timeline, "mcp_request");
            JsonNode forwarded = spanByCategory(timeline, "forwarded_tool");
            assertThat(root.path("status").asText()).isEqualTo(expectedStatus);
            assertThat(root.at("/attributes/http_status").asInt()).isEqualTo(200);
            assertThat(forwarded.path("status").asText()).isEqualTo(expectedStatus);
            assertThat(forwarded.path("parent_span_id").asText())
                    .isEqualTo(root.required("span_id").asText());
            assertThat(timeline.toString()).doesNotContain(TraceToolUpstream.RESULT_TEXT);
        }
    }

    private static JsonNode spanByCategory(JsonNode timeline, String category) {
        for (JsonNode span : timeline.required("spans")) {
            if (category.equals(span.path("category").asText())) {
                return span;
            }
        }
        throw new AssertionError("Missing " + category + " span: " + timeline);
    }

    private void startServer(int spanBudget) throws Exception {
        server = new WanakuServerManager(config);
        server.enableConversationTracing();
        server.addEnvironmentVariable("WANAKU_TRACE_MAX_SPANS", Integer.toString(spanBudget));
        server.prepare();
        server.start("conversation-trace");
    }

    private void sendUnsupported(String conversation, String httpParent, String mcpParent) throws Exception {
        var body = mapper.createObjectNode().put("jsonrpc", "2.0").put("id", 1).put("method", "unrecognized/method");
        var params = body.putObject("params").put("input", "private-payload");
        if (mcpParent != null) {
            params.putObject("_meta").put("traceparent", mcpParent);
        }
        var request = HttpRequest.newBuilder(URI.create(server.getMcpBaseUrl() + "/default/mcp"))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("X-Conversation-Id", conversation);
        if (httpParent != null) {
            request.header("traceparent", httpParent);
        }
        HttpResponse<String> response = http.send(
                request.POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(mapper.readTree(response.body()).at("/error/code").asInt()).isEqualTo(-32601);
    }

    private static String traceparent(String traceId, String spanId) {
        return "00-" + traceId + "-" + spanId + "-01";
    }

    private JsonNode awaitTimeline(String path, int requests) {
        return await().atMost(Duration.ofSeconds(5))
                .until(
                        () -> {
                            HttpResponse<String> response = get(path);
                            if (response.statusCode() == 404) {
                                return mapper.missingNode();
                            }
                            return data(response);
                        },
                        timeline -> timeline.path("requests").asInt() == requests);
    }

    private JsonNode data(String path) throws Exception {
        return data(get(path));
    }

    private JsonNode data(HttpResponse<String> response) throws Exception {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return mapper.readTree(response.body()).required("data");
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(managementRequest(path).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder managementRequest(String path) {
        return HttpRequest.newBuilder(URI.create(server.getBaseUrl() + path)).timeout(Duration.ofSeconds(5));
    }
}
