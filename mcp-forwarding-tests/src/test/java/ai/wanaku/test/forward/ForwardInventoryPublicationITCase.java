package ai.wanaku.test.forward;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;
import io.quarkus.test.junit.QuarkusTest;
import ai.wanaku.test.WanakuTestConstants;
import ai.wanaku.test.client.ForwardsClient;
import ai.wanaku.test.client.ForwardsClient.ForwardExistsException;
import ai.wanaku.test.client.ForwardsClient.ForwardsClientException;
import ai.wanaku.test.client.NamespaceClient;
import ai.wanaku.test.client.RawMcpClient;
import ai.wanaku.test.managers.WanakuServerManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

@QuarkusTest
class ForwardInventoryPublicationITCase extends McpForwardingTestBase {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String FORWARD = "inventory-publication";
    private static final String PROBE_TOOL = "inventory-probe";
    private static final List<String> CAPABILITY_KINDS = List.of("tools", "resources", "prompts");

    private final CountDownLatch discoveryStarted = new CountDownLatch(1);
    private final CountDownLatch finishDiscovery = new CountDownLatch(1);
    private ExecutorService executor;
    private HttpServer previous;
    private HttpServer replacement;
    private RawMcpClient reader;

    @BeforeEach
    void publishInitialInventory() throws Exception {
        assumeThat(isServerRunning()).as("Router must be available").isTrue();
        assumeThat(testNamespaceName).as("Test namespace must be available").isNotNull();

        executor = Executors.newVirtualThreadPerTaskExecutor();
        previous = startUpstream("previous", null, null, false);
        forwardsClient.add(FORWARD, address(previous), testNamespaceName);
        reader = new RawMcpClient(mcpEndpoint());
        reader.initialize();
        assertPublishedInventory("previous", previous);
    }

    @AfterEach
    void stopUpstreamsAndReaders() {
        finishDiscovery.countDown();
        try {
            if (executor != null) {
                executor.close();
            }
            if (reader != null) {
                reader.close();
            }
        } finally {
            if (replacement != null) {
                replacement.stop(0);
            }
            if (previous != null) {
                previous.stop(0);
            }
        }
    }

    @Test
    void shouldAdvertiseNamespaceEndpointWithoutChangingRouting() throws Exception {
        assumeThat(System.getProperty("wanaku.test.external.mgmt.port"))
                .as("Requires a managed server")
                .isNull();
        var server = new WanakuServerManager(
                config.toBuilder().persistenceEnabled(false).build()) {
            @Override
            protected void configureEnvironment(Map<String, String> environment) {
                super.configureEnvironment(environment);
                environment.remove("WANAKU_MCP_PUBLIC_URL");
            }
        };
        try {
            server.prepare();
            server.start("fallback-mcp-url");
            String base = "http://127.0.0.1:" + server.getHttpPort();
            new NamespaceClient(base, null).create(testNamespaceName);
            var forwards = new ForwardsClient(base, null);
            forwards.add(FORWARD, address(previous), testNamespaceName);

            String endpoint = "127.0.0.1:8081/" + testNamespaceName + "/mcp";
            assertListedToolUri(base, "https", "https://" + endpoint);
            assertListedToolUri(base, null, "http://" + endpoint);

            assertThat(forwards.list())
                    .filteredOn(entry -> FORWARD.equals(entry.path("name").asText()))
                    .extracting(entry -> entry.path("address").asText())
                    .containsExactly(address(previous));
            try (var client = new RawMcpClient(server.getMcpBaseUrl() + "/" + testNamespaceName + "/mcp")) {
                client.initialize();
                assertThat(callProbe(client)).isEqualTo("previous");
            }
        } finally {
            server.stop();
        }
    }

    @Test
    void shouldPreferPublicMcpBaseForDefaultNamespace() throws Exception {
        assumeThat(System.getProperty("wanaku.test.external.mgmt.port"))
                .as("Requires a managed server")
                .isNull();
        String publicBase = "https://gateway.example:9443/proxy";
        var server = new WanakuServerManager(
                config.toBuilder().persistenceEnabled(false).build());
        try {
            server.prepare();
            server.addEnvironmentVariable("WANAKU_MCP_PUBLIC_URL", publicBase);
            server.start("public-mcp-url");
            var forwards = new ForwardsClient(server.getBaseUrl(), null);
            forwards.add(FORWARD, address(previous), "default");
            assertListedToolUri(server.getBaseUrl(), "http", publicBase + "/default/mcp");
        } finally {
            server.stop();
        }
    }

    private void assertListedToolUri(String base, String proto, String expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + WanakuTestConstants.TOOLS_PATH))
                .timeout(Duration.ofSeconds(15));
        if (proto != null) {
            request.header("X-Forwarded-Proto", proto);
        }
        try (HttpClient http = HttpClient.newHttpClient()) {
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            JsonNode tools = MAPPER.readTree(response.body()).path("data");
            assertThat(StreamSupport.stream(tools.spliterator(), false)
                            .filter(tool ->
                                    FORWARD.equals(tool.path("forwardId").asText()))
                            .filter(tool ->
                                    "conversion-tool".equals(tool.path("name").asText()))
                            .map(tool -> tool.path("uri").asText()))
                    .containsExactly(expected);
        }
    }

    @Test
    void shouldPublishConvertedToolsResourcesAndTemplates() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            var tools = convertedEntries(http, WanakuTestConstants.TOOLS_PATH);
            assertThat(tools).extracting(entry -> entry.path("name").asText()).containsExactly("conversion-tool");
            JsonNode tool = tools.getFirst();
            assertThat(tool.at("/inputSchema/type").asText()).isEqualTo("object");
            assertThat(tool.path("title").asText()).isEqualTo("Discovery tool");

            var resources = convertedEntries(http, WanakuTestConstants.RESOURCES_PATH);
            assertThat(resources)
                    .extracting(entry -> entry.path("name").asText())
                    .containsExactly("conversion-document", "conversion-template");
            JsonNode document = resources.getFirst();
            assertThat(document.path("location").asText()).isEqualTo("test://document");
            assertThat(document.path("mimeType").asText()).isEqualTo("text/plain");
            assertThat(document.path("labels").has("wanaku.is_template")).isFalse();
            JsonNode template = resources.getLast();
            assertThat(template.path("location").asText()).isEqualTo("test://documents/{id}");
            assertThat(template.path("description").asText()).isEqualTo("Document by ID");
            assertThat(template.path("labels").path("wanaku.is_template").asText())
                    .isEqualTo("true");
        }
    }

    private List<JsonNode> convertedEntries(HttpClient http, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(getServerBaseUrl() + path))
                .timeout(Duration.ofSeconds(15))
                .build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        JsonNode entries = MAPPER.readTree(response.body()).path("data");
        assertThat(entries.isArray()).isTrue();
        List<JsonNode> owned = StreamSupport.stream(entries.spliterator(), false)
                .filter(entry -> FORWARD.equals(entry.path("forwardId").asText()))
                .toList();
        assertThat(owned)
                .allSatisfy(entry -> assertThat(entry.path("name").asText()).isNotBlank());
        List<JsonNode> converted = owned.stream()
                .filter(entry -> entry.path("name").asText().startsWith("conversion-"))
                .sorted(Comparator.comparing(entry -> entry.path("name").asText()))
                .toList();
        assertThat(converted).allSatisfy(entry -> {
            assertThat(entry.path("namespace").asText()).isEqualTo(testNamespaceName);
            assertThat(entry.path("enabled").asBoolean()).isTrue();
        });
        return converted;
    }

    @Test
    void shouldPublishOnlyCompleteForwardInventories() throws Exception {
        // Pause discovery so readers can verify the old inventory. Then release it while they list
        // all three capability kinds and invoke a shared tool. Once a reader sees the replacement,
        // its later requests must all see that generation.
        Future<?> publication = pauseReplacement(false);
        assertPublishedInventory("previous", previous);

        observePublication(publication);

        publication.get(30, TimeUnit.SECONDS);
        assertPublishedInventory("replacement", replacement);
    }

    @Test
    void shouldKeepPreviousInventoryWhenReplacementDiscoveryFails() throws Exception {
        Future<?> publication = pauseReplacement(true);
        assertPublishedInventory("previous", previous);
        finishDiscovery.countDown();

        assertThatThrownBy(() -> publication.get(30, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause()
                .isInstanceOf(ForwardsClientException.class)
                .hasMessageContaining("Failed to add forward: 502");
        assertPublishedInventory("previous", previous);
    }

    @Test
    void shouldDiscardReplacementWhenForwardIsDeletedDuringDiscovery() throws Exception {
        Future<?> publication = pauseReplacement(false);
        assertPublishedInventory("previous", previous);
        assertThat(forwardsClient.remove(FORWARD)).isTrue();
        assertInventory(reader, "absent");
        finishDiscovery.countDown();

        assertThatThrownBy(() -> publication.get(30, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(ForwardExistsException.class);
        assertThat(forwardsClient.exists(FORWARD)).isFalse();
        assertInventory(reader, "absent");
    }

    @Test
    void shouldKeepOriginalOwnerWhenAnotherForwardDiscoversTheSameNames() throws Exception {
        String competingForward = "inventory-competitor";
        forwardsClient.add(competingForward, address(previous), testNamespaceName);

        JsonNode competitor = publishedForward(competingForward);
        assertThat(competitor.path("statusMessage").asText())
                .contains("tool " + PROBE_TOOL, "resource inventory-previous-0", "prompt inventory-previous-0");
        assertPublishedInventory("previous", previous);

        assertThat(forwardsClient.remove(competingForward)).isTrue();
        assertPublishedInventory("previous", previous);
    }

    private Future<?> pauseReplacement(boolean failDiscovery) throws Exception {
        replacement = startUpstream("replacement", discoveryStarted, finishDiscovery, failDiscovery);
        String replacementAddress = address(replacement);
        Future<?> publication =
                executor.submit(() -> forwardsClient.add(FORWARD, replacementAddress, testNamespaceName, true));
        assertThat(discoveryStarted.await(10, TimeUnit.SECONDS))
                .as("replacement reached prompt discovery")
                .isTrue();
        return publication;
    }

    private String mcpEndpoint() {
        return getServerMcpBaseUrl() + "/" + testNamespaceName + "/mcp";
    }

    private void assertPublishedInventory(String generation, HttpServer upstream) throws Exception {
        JsonNode forward = publishedForward(FORWARD);
        assertThat(forward.path("address").asText()).isEqualTo(address(upstream));
        assertInventory(reader, generation);
        assertThat(callProbe(reader)).isEqualTo(generation);
    }

    private JsonNode publishedForward(String name) {
        List<JsonNode> matches = forwardsClient.list().stream()
                .filter(forward -> name.equals(forward.path("name").asText()))
                .toList();
        assertThat(matches).as("forward %s", name).hasSize(1);
        JsonNode forward = matches.getFirst();
        assertThat(forward.path("available").asBoolean())
                .as("forward %s is available", name)
                .isTrue();
        return forward;
    }

    private void observePublication(Future<?> publication) throws Exception {
        CountDownLatch readersReady = new CountDownLatch(CAPABILITY_KINDS.size());
        List<Future<Void>> observations = new ArrayList<>();
        for (int index = 0; index < CAPABILITY_KINDS.size(); index++) {
            int firstKind = index;
            observations.add(executor.submit(() -> {
                try (var reader = new RawMcpClient(mcpEndpoint())) {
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
                        case "resources/templates/list" -> {
                            var templates = result.putArray("resourceTemplates");
                            templates
                                    .addObject()
                                    .put("name", "conversion-template")
                                    .put("uriTemplate", "test://documents/{id}")
                                    .put("description", "Document by ID");
                            templates
                                    .addObject()
                                    .put("name", "conversion-invalid-template")
                                    .put("uriTemplate", "");
                        }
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
                            if ("tools".equals(kind)) {
                                entries.addObject()
                                        .put("name", " conversion-tool ")
                                        .put("title", "Discovery tool")
                                        .putObject("inputSchema")
                                        .put("type", "object");
                                entries.addObject()
                                        .put("name", " ")
                                        .putObject("inputSchema")
                                        .put("type", "object");
                            } else if ("resources".equals(kind)) {
                                entries.addObject()
                                        .put("name", "conversion-document")
                                        .put("uri", "test://document")
                                        .put("mimeType", "text/plain");
                                entries.addObject()
                                        .put("name", "conversion-invalid-document")
                                        .put("uri", "");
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
