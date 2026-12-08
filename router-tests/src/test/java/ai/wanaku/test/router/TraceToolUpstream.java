package ai.wanaku.test.router;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import ai.wanaku.test.managers.ProcessManager;
import ai.wanaku.test.utils.HealthCheckUtils;
import ai.wanaku.test.utils.PortUtils;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** Stateless MCP upstream that returns a tool result over HTTP 200 for both outcomes. */
public final class TraceToolUpstream extends ProcessManager implements AutoCloseable {
    static final String TOOL = "trace_outcome_tool";
    static final String RESULT_TEXT = "private-upstream-result";
    private final int port = PortUtils.findAvailablePort();
    private final String baseUrl = "http://127.0.0.1:" + port;

    @Override
    protected String getProcessName() {
        return "trace-tool-upstream";
    }

    @Override
    protected Path getExecutablePath() {
        return Path.of(System.getProperty("java.home"), "bin", "java");
    }

    @Override
    protected List<String> getProcessArguments() {
        return List.of(Integer.toString(port));
    }

    @Override
    protected List<String> buildCommand() {
        String classpath = Stream.of(Main.class, ObjectMapper.class, JsonFactory.class, JsonProperty.class)
                .map(TraceToolUpstream::classLocation)
                .distinct()
                .collect(Collectors.joining(File.pathSeparator));
        return List.of(
                getExecutablePath().toString(),
                "-cp",
                classpath,
                Main.class.getName(),
                getProcessArguments().getFirst());
    }

    private static String classLocation(Class<?> type) {
        try {
            return Path.of(type.getProtectionDomain()
                            .getCodeSource()
                            .getLocation()
                            .toURI())
                    .toString();
        } catch (URISyntaxException e) {
            throw new IllegalStateException("Cannot locate " + type.getName(), e);
        }
    }

    @Override
    protected void configureDataIsolation() {
        // The fixture keeps all request state in memory.
    }

    @Override
    protected boolean performHealthCheck() {
        return HealthCheckUtils.waitForHealthy(baseUrl + "/health", Duration.ofSeconds(10));
    }

    String endpoint() {
        return baseUrl + "/mcp";
    }

    @Override
    public void close() {
        stop();
    }

    public static final class Main {
        private static final ObjectMapper MAPPER = new ObjectMapper();

        public static void main(String[] args) throws IOException {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(args[0])), 0);
            server.createContext("/mcp", Main::handleMcp);
            server.createContext("/health", exchange -> {
                try (exchange) {
                    exchange.sendResponseHeaders(200, -1);
                }
            });
            server.start();
        }

        private static void handleMcp(HttpExchange exchange) throws IOException {
            try (exchange) {
                if (!"POST".equals(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(405, -1);
                    return;
                }
                JsonNode request = MAPPER.readTree(exchange.getRequestBody());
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
                                                request.at("/params/arguments/fail")
                                                        .asBoolean());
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
    }
}
