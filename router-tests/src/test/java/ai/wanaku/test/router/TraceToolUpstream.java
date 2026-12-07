package ai.wanaku.test.router;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** Stateless MCP upstream that returns a tool result over HTTP 200 for both outcomes. */
final class TraceToolUpstream implements AutoCloseable {
    static final String TOOL = "trace_outcome_tool";
    static final String RESULT_TEXT = "private-upstream-result";
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpServer server;

    TraceToolUpstream() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", this::handleMcp);
        server.start();
    }

    String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
    }

    private void handleMcp(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            JsonNode request = mapper.readTree(exchange.getRequestBody());
            String result =
                    switch (request.path("method").asText()) {
                        case "initialize" ->
                            """
                        {"protocolVersion":"2025-03-26","capabilities":{"tools":{}},
                         "serverInfo":{"name":"trace-outcome-fixture","version":"1"}}
                        """;
                        case "tools/list" ->
                            """
                        {"tools":[{"name":"%s","inputSchema":{"type":"object","properties":{"fail":{"type":"boolean"}}}}]}
                        """
                                    .formatted(TOOL);
                        case "resources/list" -> "{\"resources\":[]}";
                        case "resources/templates/list" -> "{\"resourceTemplates\":[]}";
                        case "prompts/list" -> "{\"prompts\":[]}";
                        case "tools/call" ->
                            """
                        {"content":[{"type":"text","text":"%s"}],"isError":%b}
                        """
                                    .formatted(
                                            RESULT_TEXT,
                                            request.at("/params/arguments/fail").asBoolean());
                        default -> null;
                    };
            if (result == null) {
                exchange.sendResponseHeaders(202, -1);
                return;
            }
            byte[] body = ("{\"jsonrpc\":\"2.0\",\"id\":" + request.required("id") + ",\"result\":" + result + "}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
