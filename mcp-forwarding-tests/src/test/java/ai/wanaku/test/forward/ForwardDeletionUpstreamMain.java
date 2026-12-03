package ai.wanaku.test.forward;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/** Standalone stateless MCP fixture with a one-shot response barrier. */
public final class ForwardDeletionUpstreamMain {
    static final String TOOL = "deletion_boundary_tool";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AtomicReference<String> pauseOn = new AtomicReference<>();
    private final CountDownLatch requestPaused = new CountDownLatch(1);
    private final CountDownLatch releaseResponse = new CountDownLatch(1);
    private final AtomicInteger toolCalls = new AtomicInteger();

    private ForwardDeletionUpstreamMain() {}

    public static void main(String[] args) throws IOException {
        var fixture = new ForwardDeletionUpstreamMain();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(args[0])), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/mcp", fixture::handleMcp);
        server.createContext("/health", exchange -> respond(exchange, "ready"));
        server.createContext("/control/pause", exchange -> {
            fixture.pauseOn.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, "armed");
        });
        server.createContext(
                "/control/await-paused",
                exchange -> respond(exchange, Boolean.toString(await(fixture.requestPaused, 10))));
        server.createContext("/control/release", exchange -> {
            fixture.releaseResponse.countDown();
            respond(exchange, "released");
        });
        server.createContext(
                "/control/tool-calls", exchange -> respond(exchange, Integer.toString(fixture.toolCalls.get())));
        server.start();
    }

    private static void respond(HttpExchange exchange, String body) throws IOException {
        try (exchange) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private static boolean await(CountDownLatch latch, int timeoutSeconds) throws IOException {
        try {
            return latch.await(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for the MCP response barrier", e);
        }
    }

    private void handleMcp(HttpExchange exchange) throws IOException {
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
                if (!await(releaseResponse, 25)) {
                    exchange.sendResponseHeaders(504, -1);
                    return;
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
}
