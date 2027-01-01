package ai.wanaku.test.governance;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;

/**
 * Local upstream for the MCP, A2A and inference listeners. It records the headers of each governed
 * request, so a test can check which headers leave Wanaku. Discovery requests are not recorded.
 */
final class IdentityUpstream implements AutoCloseable {
    static final String TOOL = "echo";
    static final String MCP_PATH = "/mcp";
    static final String AGENT_PATH = "/rpc";

    /** Header names are in lower case. */
    record Request(String path, Map<String, String> headers) {}

    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final List<Request> governedRequests = new CopyOnWriteArrayList<>();

    IdentityUpstream() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            try (exchange) {
                JsonNode request = GovernanceTestBase.MAPPER.readTree(exchange.getRequestBody());
                String path = exchange.getRequestURI().getPath();
                String method = request.path("method").asText();
                boolean governed = !path.equals(MCP_PATH) || method.equals("tools/call");
                if (governed && "POST".equals(exchange.getRequestMethod())) {
                    governedRequests.add(new Request(
                            path,
                            exchange.getRequestHeaders().entrySet().stream()
                                    .collect(Collectors.toMap(
                                            header -> header.getKey().toLowerCase(Locale.ROOT),
                                            header -> String.join(",", header.getValue())))));
                }
                if (!request.has("id") && path.equals(MCP_PATH)) {
                    exchange.sendResponseHeaders(method.isEmpty() ? 405 : 202, -1);
                    return;
                }
                byte[] response = ("{\"jsonrpc\":\"2.0\",\"id\":" + request.get("id") + ",\"result\":" + result(method)
                                + "}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
    }

    private static String result(String method) {
        return switch (method) {
            case "initialize" ->
                """
                {"protocolVersion":"2025-03-26","capabilities":{"tools":{}},
                 "serverInfo":{"name":"identity-upstream","version":"1"}}
                """;
            case "tools/list" ->
                """
                {"tools":[{"name":"echo","description":"Identity fixture","inputSchema":{"type":"object"}}]}
                """;
            case "resources/list" -> "{\"resources\":[]}";
            case "resources/templates/list" -> "{\"resourceTemplates\":[]}";
            case "prompts/list" -> "{\"prompts\":[]}";
            default -> "{\"content\":[{\"type\":\"text\",\"text\":\"done\"}]}";
        };
    }

    String authority() {
        return "127.0.0.1:" + server.getAddress().getPort();
    }

    String url(String path) {
        return "http://" + authority() + path;
    }

    List<Request> governedRequests() {
        return List.copyOf(governedRequests);
    }

    @Override
    public void close() {
        server.stop(0);
        executor.close();
    }
}
