package ai.wanaku.test.forward;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.awaitility.Awaitility;
import io.quarkus.test.junit.QuarkusTest;
import ai.wanaku.test.WanakuTestConstants;
import ai.wanaku.test.base.KnownLimitation;
import ai.wanaku.test.client.RawMcpClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

@QuarkusTest
class McpForwardDeletionITCase extends McpForwardingTestBase {

    private static final String FORWARD = "deletion-boundary-forward";
    private static final String TOOL = "deletion_boundary_tool";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @BeforeEach
    void assumeForwardDeletionSupported() throws Exception {
        assumeThat(isServerRunning()).as("Router must be available").isTrue();
        assumeThat(testNamespaceName).as("Test namespace must be available").isNotNull();

        HttpRequest request = HttpRequest.newBuilder(URI.create(getServerBaseUrl() + "/openapi.json"))
                .timeout(Duration.ofSeconds(10))
                .build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assumeThat(response.statusCode()).as("Router must publish OpenAPI").isNotEqualTo(404);
            assertThat(response.statusCode()).as("OpenAPI response status").isEqualTo(200);
            String deleteDescription = MAPPER.readTree(response.body())
                    .required("paths")
                    .path(WanakuTestConstants.FORWARDS_PATH + "/{name}")
                    .path("delete")
                    .path("description")
                    .asText();
            // Wanaku #2348 added this contract to the server's OpenAPI description.
            assumeThat(deleteDescription)
                    .as("Router must advertise forward deletion admission semantics")
                    .contains("prevents pending tool calls from submitting an upstream HTTP POST");
        }
    }

    @Test
    @KnownLimitation("wanaku#2348")
    void shouldRejectPendingCallEvenAfterSameForwardIsRegisteredAgain() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
                var client = new RawMcpClient(mcpEndpoint());
                var upstream = new Upstream()) {
            client.initialize();
            registerAndDiscover(upstream);
            upstream.pauseOn.set("initialize");
            var pendingCall = executor.submit(() -> call(client, "pending"));

            assertThat(upstream.requestPaused.await(10, TimeUnit.SECONDS))
                    .as("The pending call reached upstream session initialization")
                    .isTrue();
            assertThat(forwardsClient.remove(FORWARD)).isTrue();
            assertThat(call(client, "after-delete")
                            .path("error")
                            .path("message")
                            .asText())
                    .contains("tool not found", TOOL);
            assertThat(upstream.toolCalls.get()).isZero();

            registerAndDiscover(upstream);
            upstream.releaseResponse.countDown();

            JsonNode response = pendingCall.get(10, TimeUnit.SECONDS);
            assertThat(response.path("error").path("message").asText())
                    .contains("forward was deleted before tool dispatch");
            assertThat(upstream.toolCalls.get()).isZero();

            assertSuccessfulCall(call(client, "new-registration"));
            assertThat(upstream.toolCalls.get()).isEqualTo(1);
        }
    }

    @Test
    @KnownLimitation("wanaku#2348")
    void shouldDeleteWhileDispatchedToolCallCanStillComplete() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
                var client = new RawMcpClient(mcpEndpoint());
                var upstream = new Upstream()) {
            client.initialize();
            registerAndDiscover(upstream);
            upstream.pauseOn.set("tools/call");
            var admittedCall = executor.submit(() -> call(client, "admitted"));

            assertThat(upstream.requestPaused.await(10, TimeUnit.SECONDS))
                    .as("The upstream received the tool POST")
                    .isTrue();
            var deletion = executor.submit(() -> forwardsClient.remove(FORWARD));
            assertThat(deletion.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(admittedCall.isDone()).isFalse();
            upstream.releaseResponse.countDown();

            assertSuccessfulCall(admittedCall.get(10, TimeUnit.SECONDS));
            assertThat(call(client, "after-delete")
                            .path("error")
                            .path("message")
                            .asText())
                    .contains("tool not found", TOOL);
            assertThat(upstream.toolCalls.get()).isEqualTo(1);
        }
    }

    private String mcpEndpoint() {
        return getServerMcpBaseUrl() + "/" + testNamespaceName + "/mcp";
    }

    private void registerAndDiscover(Upstream upstream) throws Exception {
        forwardsClient.add(FORWARD, upstream.endpoint(), testNamespaceName);
        try (var discoveryClient = new RawMcpClient(mcpEndpoint())) {
            discoveryClient.initialize();
            Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                var response = discoveryClient.send(
                        """
                        {"jsonrpc":"2.0","id":"discover","method":"tools/list"}
                        """);
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(MAPPER.readTree(response.body()).path("result").path("tools"))
                        .anyMatch(tool -> TOOL.equals(tool.path("name").asText()));
            });
        }
    }

    private static JsonNode call(RawMcpClient client, String id) throws Exception {
        var response = client.send(
                """
                {"jsonrpc":"2.0","id":"%s","method":"tools/call","params":{"name":"%s","arguments":{}}}
                """
                        .formatted(id, TOOL));
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode envelope = MAPPER.readTree(response.body());
        assertThat(envelope.path("id").asText()).isEqualTo(id);
        return envelope;
    }

    private static void assertSuccessfulCall(JsonNode envelope) {
        JsonNode result = envelope.required("result");
        assertThat(result.required("isError").booleanValue()).isFalse();
        assertThat(result.at("/content/0/text").asText()).isEqualTo("upstream completed");
    }

    private static final class Upstream implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        private final AtomicReference<String> pauseOn = new AtomicReference<>();
        private final CountDownLatch requestPaused = new CountDownLatch(1);
        private final CountDownLatch releaseResponse = new CountDownLatch(1);
        private final AtomicInteger toolCalls = new AtomicInteger();

        private Upstream() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(executor);
            server.createContext("/mcp", this::handle);
            server.start();
        }

        private String endpoint() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                if (!"POST".equals(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(405, -1);
                    return;
                }
                JsonNode request = MAPPER.readTree(exchange.getRequestBody());
                String method = request.path("method").asText();
                if ("tools/call".equals(method)) {
                    toolCalls.incrementAndGet();
                }
                String pausedMethod = pauseOn.get();
                if (method.equals(pausedMethod) && pauseOn.compareAndSet(pausedMethod, null)) {
                    requestPaused.countDown();
                    try {
                        if (!releaseResponse.await(25, TimeUnit.SECONDS)) {
                            exchange.sendResponseHeaders(504, -1);
                            return;
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted while holding the MCP response", e);
                    }
                }
                String result =
                        switch (method) {
                            case "initialize" ->
                                """
                            {"protocolVersion":"2025-03-26","capabilities":{"tools":{}},
                             "serverInfo":{"name":"deletion-boundary-fixture","version":"1"}}
                            """;
                            case "tools/list" ->
                                """
                            {"tools":[{"name":"%s","inputSchema":{"type":"object"}}]}
                            """
                                        .formatted(TOOL);
                            case "resources/list" -> "{\"resources\":[]}";
                            case "resources/templates/list" -> "{\"resourceTemplates\":[]}";
                            case "prompts/list" -> "{\"prompts\":[]}";
                            case "tools/call" ->
                                """
                            {"content":[{"type":"text","text":"upstream completed"}],"isError":false}
                            """;
                            default -> null;
                        };
                if (result == null) {
                    exchange.sendResponseHeaders(202, -1);
                    return;
                }
                byte[] body = ("{\"jsonrpc\":\"2.0\",\"id\":" + request.get("id") + ",\"result\":" + result + "}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        }

        @Override
        public void close() {
            releaseResponse.countDown();
            server.stop(0);
            executor.close();
        }
    }
}
