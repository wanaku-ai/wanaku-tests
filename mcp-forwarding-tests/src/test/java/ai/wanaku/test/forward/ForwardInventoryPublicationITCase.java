package ai.wanaku.test.forward;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;
import io.quarkus.test.junit.QuarkusTest;
import ai.wanaku.test.client.ForwardsClient.ForwardExistsException;
import ai.wanaku.test.client.ForwardsClient.ForwardsClientException;
import ai.wanaku.test.client.RawMcpClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

@QuarkusTest
class ForwardInventoryPublicationITCase extends McpForwardingTestBase {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String FORWARD = "inventory-publication";
    private static final String PROBE_TOOL = "inventory-probe";
    private static final List<String> CAPABILITY_KINDS = List.of("tools", "resources", "prompts");

    enum ReplacementOutcome {
        PUBLISHED,
        DISCOVERY_FAILED,
        DELETED_DURING_DISCOVERY
    }

    @ParameterizedTest(name = "Concurrent readers during forward replacement: {0}")
    @EnumSource(ReplacementOutcome.class)
    void shouldPublishOnlyCompleteForwardInventories(ReplacementOutcome outcome) throws Exception {
        assumeThat(isServerRunning()).as("Router must be available").isTrue();
        assumeThat(testNamespaceName).as("Test namespace must be available").isNotNull();

        CountDownLatch discoveryStarted = new CountDownLatch(1);
        CountDownLatch finishDiscovery = new CountDownLatch(1);
        HttpServer previous = startUpstream("previous", null, null, false);
        try {
            HttpServer replacement = startUpstream(
                    "replacement", discoveryStarted, finishDiscovery, outcome == ReplacementOutcome.DISCOVERY_FAILED);
            try (var executor = Executors.newVirtualThreadPerTaskExecutor();
                    var reader = new RawMcpClient(getServerMcpBaseUrl() + "/" + testNamespaceName + "/mcp")) {
                forwardsClient.add(FORWARD, address(previous), testNamespaceName);
                reader.initialize();
                assertForward(address(previous));
                assertInventory(reader, "previous");

                var publication = executor.submit(
                        () -> forwardsClient.add(FORWARD, address(replacement), testNamespaceName, true));
                try {
                    assertThat(discoveryStarted.await(10, TimeUnit.SECONDS))
                            .as("replacement reached prompt discovery")
                            .isTrue();
                    assertForward(address(previous));
                    assertInventory(reader, "previous");
                    assertThat(callProbe(reader)).isEqualTo("previous");

                    if (outcome == ReplacementOutcome.DELETED_DURING_DISCOVERY) {
                        assertThat(forwardsClient.remove(FORWARD)).isTrue();
                        assertInventory(reader, "absent");
                    }
                    if (outcome == ReplacementOutcome.PUBLISHED) {
                        observePublication(executor, publication, finishDiscovery);
                    }
                } finally {
                    finishDiscovery.countDown();
                }

                switch (outcome) {
                    case PUBLISHED -> {
                        publication.get(30, TimeUnit.SECONDS);
                        assertForward(address(replacement));
                        assertInventory(reader, "replacement");
                        assertThat(callProbe(reader)).isEqualTo("replacement");
                    }
                    case DISCOVERY_FAILED -> {
                        assertDiscoveryFailed(publication);
                        assertForward(address(previous));
                        assertInventory(reader, "previous");
                        assertThat(callProbe(reader)).isEqualTo("previous");
                    }
                    case DELETED_DURING_DISCOVERY -> {
                        assertThatThrownBy(() -> publication.get(30, TimeUnit.SECONDS))
                                .isInstanceOf(ExecutionException.class)
                                .hasCauseInstanceOf(ForwardExistsException.class);
                        assertThat(forwardsClient.exists(FORWARD)).isFalse();
                        assertInventory(reader, "absent");
                    }
                }
            } finally {
                replacement.stop(0);
            }
        } finally {
            previous.stop(0);
        }
    }

    private void assertForward(String expectedAddress) {
        assertThat(forwardsClient.list().stream()
                        .filter(forward -> FORWARD.equals(forward.path("name").asText())))
                .singleElement()
                .satisfies(forward -> {
                    assertThat(forward.path("address").asText()).isEqualTo(expectedAddress);
                    assertThat(forward.path("available").asBoolean()).isTrue();
                });
    }

    private static void assertDiscoveryFailed(Future<?> publication) {
        assertThatThrownBy(() -> publication.get(30, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isInstanceOf(ForwardsClientException.class)
                .hasMessageContaining("Failed to add forward: 502");
    }

    private void observePublication(ExecutorService executor, Future<?> publication, CountDownLatch finishDiscovery)
            throws Exception {
        CountDownLatch readersReady = new CountDownLatch(CAPABILITY_KINDS.size());
        List<Future<Void>> observations = new ArrayList<>();
        for (int index = 0; index < CAPABILITY_KINDS.size(); index++) {
            int firstKind = index;
            observations.add(executor.submit(() -> {
                try (var reader = new RawMcpClient(getServerMcpBaseUrl() + "/" + testNamespaceName + "/mcp")) {
                    reader.initialize();
                    assertThat(callProbe(reader)).isEqualTo("previous");
                    readersReady.countDown();
                    boolean replacementSeen = false;
                    do {
                        for (int offset = 0; offset < CAPABILITY_KINDS.size(); offset++) {
                            String kind = CAPABILITY_KINDS.get((firstKind + offset) % CAPABILITY_KINDS.size());
                            List<String> inventory = readInventory(reader, kind);
                            String generation =
                                    inventory.equals(names("replacement", kind)) ? "replacement" : "previous";
                            assertThat(inventory).as("%s inventory", kind).isEqualTo(names(generation, kind));
                            replacementSeen = assertPublicationOrder(replacementSeen, generation, kind);
                            replacementSeen = assertPublicationOrder(replacementSeen, callProbe(reader), "tool call");
                        }
                    } while (!publication.isDone());
                }
                return null;
            }));
        }
        assertThat(readersReady.await(10, TimeUnit.SECONDS))
                .as("publication readers are ready")
                .isTrue();
        finishDiscovery.countDown();
        for (Future<Void> observation : observations) {
            observation.get(35, TimeUnit.SECONDS);
        }
    }

    private static boolean assertPublicationOrder(boolean replacementSeen, String generation, String operation) {
        // Separate requests can straddle publication in the previous-to-replacement direction.
        assertThat(generation)
                .as("%s after observing replacement: %s", operation, replacementSeen)
                .isIn(replacementSeen ? List.of("replacement") : List.of("previous", "replacement"));
        return "replacement".equals(generation);
    }

    private static void assertInventory(RawMcpClient reader, String generation) throws Exception {
        for (String kind : CAPABILITY_KINDS) {
            assertThat(readInventory(reader, kind)).as("%s inventory", kind).isEqualTo(names(generation, kind));
        }
    }

    private static List<String> readInventory(RawMcpClient reader, String kind) throws Exception {
        var response = reader.send(
                """
                    {"jsonrpc":"2.0","id":"inventory","method":"%s/list"}
                    """
                        .formatted(kind));
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode entries = MAPPER.readTree(response.body()).path("result").path(kind);
        assertThat(entries.isArray()).as("%s list response", kind).isTrue();
        return StreamSupport.stream(entries.spliterator(), false)
                .map(entry -> entry.path("name").asText())
                .filter(name -> name.startsWith("inventory-"))
                .sorted()
                .toList();
    }

    private static String callProbe(RawMcpClient reader) throws Exception {
        var response = reader.send(
                """
                {"jsonrpc":"2.0","id":"route","method":"tools/call",
                 "params":{"name":"%s","arguments":{}}}
                """
                        .formatted(PROBE_TOOL));
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode envelope = MAPPER.readTree(response.body());
        assertThat(envelope.at("/result/content/0/text").isTextual())
                .as("tool call response: %s", envelope)
                .isTrue();
        return envelope.at("/result/content/0/text").asText();
    }

    private static List<String> names(String generation, String kind) {
        if ("absent".equals(generation)) {
            return List.of();
        }
        List<String> inventory = new ArrayList<>();
        IntStream.range(0, 64)
                .mapToObj(index -> "inventory-" + generation + "-" + index)
                .forEach(inventory::add);
        if ("tools".equals(kind)) {
            inventory.add(PROBE_TOOL);
        }
        return inventory.stream().sorted().toList();
    }

    private static String address(HttpServer upstream) {
        return "http://127.0.0.1:" + upstream.getAddress().getPort() + "/mcp";
    }

    private static HttpServer startUpstream(
            String generation, CountDownLatch discoveryStarted, CountDownLatch finishDiscovery, boolean failDiscovery)
            throws IOException {
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/mcp", exchange -> {
            try (exchange) {
                JsonNode request = MAPPER.readTree(exchange.getRequestBody());
                String method = request.path("method").asText();
                if ("notifications/initialized".equals(method)) {
                    exchange.sendResponseHeaders(202, -1);
                    return;
                }
                if ("prompts/list".equals(method) && discoveryStarted != null) {
                    discoveryStarted.countDown();
                    try {
                        if (!finishDiscovery.await(25, TimeUnit.SECONDS)) {
                            exchange.sendResponseHeaders(504, -1);
                            return;
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        exchange.sendResponseHeaders(503, -1);
                        return;
                    }
                }

                var response = MAPPER.createObjectNode().put("jsonrpc", "2.0");
                response.set("id", request.get("id"));
                if (failDiscovery && "prompts/list".equals(method)) {
                    response.putObject("error").put("code", -32603).put("message", "Prompt discovery failed");
                } else {
                    var result = response.putObject("result");
                    switch (method) {
                        case "initialize" -> {
                            result.put(
                                    "protocolVersion",
                                    request.path("params")
                                            .path("protocolVersion")
                                            .asText());
                            result.putObject("serverInfo")
                                    .put("name", generation)
                                    .put("version", "1");
                            var capabilities = result.putObject("capabilities");
                            CAPABILITY_KINDS.forEach(capabilities::putObject);
                        }
                        case "resources/templates/list" -> result.putArray("resourceTemplates");
                        case "tools/call" ->
                            result.putArray("content")
                                    .addObject()
                                    .put("type", "text")
                                    .put("text", generation);
                        case "tools/list", "resources/list", "prompts/list" -> {
                            String kind = method.substring(0, method.indexOf('/'));
                            var entries = result.putArray(kind);
                            for (String name : names(generation, kind)) {
                                var entry = entries.addObject().put("name", name);
                                if ("tools".equals(kind)) {
                                    entry.putObject("inputSchema").put("type", "object");
                                } else if ("resources".equals(kind)) {
                                    entry.put("uri", "test://" + name);
                                }
                            }
                        }
                        default -> {
                            exchange.sendResponseHeaders(400, -1);
                            return;
                        }
                    }
                }
                byte[] body = response.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        upstream.start();
        return upstream;
    }
}
