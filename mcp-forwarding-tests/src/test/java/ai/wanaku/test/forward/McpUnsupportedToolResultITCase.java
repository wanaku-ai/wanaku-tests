package ai.wanaku.test.forward;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.awaitility.Awaitility;
import io.quarkus.test.junit.QuarkusTest;
import ai.wanaku.test.client.RawMcpClient;
import ai.wanaku.test.utils.PortUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

@QuarkusTest
class McpUnsupportedToolResultITCase extends McpForwardingTestBase {

    @Test
    void shouldRejectUnsupportedToolResultWithoutDroppingContent() throws Exception {
        assumeThat(isServerRunning()).as("Router must be available").isTrue();
        assumeThat(testNamespaceName).as("Test namespace must be available").isNotNull();

        ObjectMapper mapper = new ObjectMapper();
        AtomicInteger toolCalls = new AtomicInteger();
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", PortUtils.findAvailablePort()), 0);
        upstream.createContext("/mcp", exchange -> {
            try (exchange) {
                JsonNode request = mapper.readTree(exchange.getRequestBody());
                if ("tools/call".equals(request.path("method").asText())) {
                    toolCalls.incrementAndGet();
                }
                String result =
                        switch (request.path("method").asText()) {
                            case "initialize" ->
                                """
                            {"protocolVersion":"2025-03-26","capabilities":{"tools":{},"resources":{},"prompts":{}},
                             "serverInfo":{"name":"tool-result-fixture","version":"1"}}
                            """;
                            case "tools/list" ->
                                """
                            {"tools":[{"name":"unsupported_result","inputSchema":{"type":"object"}}]}
                            """;
                            case "resources/list" -> "{\"resources\":[]}";
                            case "resources/templates/list" -> "{\"resourceTemplates\":[]}";
                            case "prompts/list" -> "{\"prompts\":[]}";
                            case "tools/call" ->
                                """
                            {"content":[{"type":"text","text":"valid content"},{"type":"unknown_future_type"}]}
                            """;
                            default -> null;
                        };
                if (result == null) {
                    exchange.sendResponseHeaders(202, -1);
                    return;
                }
                byte[] response = ("{\"jsonrpc\":\"2.0\",\"id\":" + request.get("id") + ",\"result\":" + result + "}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        upstream.start();
        String endpoint = getServerMcpBaseUrl() + "/" + testNamespaceName + "/mcp";
        try (RawMcpClient client = new RawMcpClient(endpoint)) {
            forwardsClient.add(
                    "unsupported-result-fwd",
                    "http://127.0.0.1:" + upstream.getAddress().getPort() + "/mcp",
                    testNamespaceName);
            client.initialize();
            Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                var listing = client.send(
                        """
                        {"jsonrpc":"2.0","id":"discover","method":"tools/list"}
                        """);
                assertThat(listing.statusCode()).isEqualTo(200);
                assertThat(mapper.readTree(listing.body()).path("result").path("tools"))
                        .anyMatch(tool -> tool.path("name").asText().equals("unsupported_result"));
            });
            var response = client.send(
                    """
                    {"jsonrpc":"2.0","id":"unsupported-result","method":"tools/call",
                     "params":{"name":"unsupported_result","arguments":{}}}
                    """);

            assertThat(toolCalls.get()).isEqualTo(1);
            assertThat(response.statusCode()).isEqualTo(200);
            JsonNode envelope = mapper.readTree(response.body());
            assertThat(envelope.path("id").asText()).isEqualTo("unsupported-result");
            assertThat(envelope.has("result")).isFalse();
            JsonNode error = envelope.path("error");
            assertThat(error.path("code").asInt()).isEqualTo(-32603);
            assertThat(error.path("message").asText())
                    .contains("tools/call failed", "tool=unsupported_result")
                    .endsWith(
                            "unsupported MCP tool result: the result is malformed or contains an unsupported content type");
        } finally {
            upstream.stop(0);
        }
    }
}
