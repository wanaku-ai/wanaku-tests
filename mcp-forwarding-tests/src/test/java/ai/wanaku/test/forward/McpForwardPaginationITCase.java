package ai.wanaku.test.forward;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import io.quarkus.test.junit.QuarkusTest;
import ai.wanaku.test.client.ForwardsClient.ForwardsClientException;
import ai.wanaku.test.client.RawMcpClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

@QuarkusTest
class McpForwardPaginationITCase extends McpForwardingTestBase {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String FORWARD = "paginated-forward";
    private static final String SECOND_PAGE = "second/+==";
    private static final String THIRD_PAGE = "third/+==";

    private enum Listing {
        COMPLETE,
        UNSUPPORTED_TOOLS,
        LATE_METHOD_NOT_FOUND,
        EXACT_LIMITS,
        PAGE_LIMIT,
        ITEM_LIMIT
    }

    private final List<HttpServer> upstreams = new ArrayList<>();

    @BeforeEach
    void assumeInfrastructureAvailable() {
        assumeThat(isServerRunning()).as("Router must be available").isTrue();
        assumeThat(testNamespaceName).as("Test namespace must be available").isNotNull();
    }

    @AfterEach
    void stopUpstreams() {
        upstreams.forEach(server -> server.stop(0));
    }

    @Test
    void shouldPublishAllListingPagesAcrossAnEmptyIntermediatePage() throws Exception {
        HttpServer upstream = startUpstream(Listing.COMPLETE);
        forwardsClient.add(FORWARD, address(upstream), testNamespaceName);

        try (var client = openMcpClient()) {
            client.initialize();
            assertPublished(client, "tools/list", "tools");
            assertPublished(client, "resources/list", "resources");
            assertPublished(client, "resources/templates/list", "resourceTemplates");
            assertPublished(client, "prompts/list", "prompts");
        }
    }

    @Test
    void shouldPublishOtherListingsWhenToolsAreUnsupportedOnTheFirstPage() throws Exception {
        HttpServer upstream = startUpstream(Listing.UNSUPPORTED_TOOLS);
        forwardsClient.add(FORWARD, address(upstream), testNamespaceName);

        try (var client = openMcpClient()) {
            client.initialize();
            assertThat(publishedNames(client, "tools/list", "tools")).isEmpty();
            assertPublished(client, "prompts/list", "prompts");
        }
    }

    @Test
    void shouldRejectReplacementWhenTheSecondPageReportsMethodNotFound() throws Exception {
        assertReplacementRejected(Listing.LATE_METHOD_NOT_FOUND, "tools/list failed");
    }

    @Test
    void shouldAcceptFiveHundredItemsWhenTheHundredthPageIsFinal() throws Exception {
        HttpServer upstream = startUpstream(Listing.EXACT_LIMITS);
        forwardsClient.add(FORWARD, address(upstream), testNamespaceName);

        try (var client = openMcpClient()) {
            client.initialize();
            assertThat(publishedNames(client, "tools/list", "tools"))
                    .hasSize(500)
                    .contains("pagination-tools-1-0", "pagination-tools-100-4");
        }
    }

    @Test
    void shouldRejectReplacementWhenTheHundredthPageStillHasACursor() throws Exception {
        assertReplacementRejected(Listing.PAGE_LIMIT, "tools/list did not end within 100 pages");
    }

    @Test
    void shouldRejectReplacementWhenTheCombinedPagesExceedTheItemLimit() throws Exception {
        assertReplacementRejected(Listing.ITEM_LIMIT, "tools/list exceeds the 500 item limit");
    }

    private void assertReplacementRejected(Listing listing, String reason) throws Exception {
        HttpServer upstream = startUpstream(Listing.COMPLETE);
        forwardsClient.add(FORWARD, address(upstream), testNamespaceName);
        HttpServer replacement = startUpstream(listing);

        assertThatThrownBy(() -> forwardsClient.add(FORWARD, address(replacement), testNamespaceName, true))
                .isInstanceOf(ForwardsClientException.class)
                .hasMessageContaining("Failed to add forward: 502")
                .hasMessageContaining(reason);
        assertThat(forwardsClient.list().stream()
                        .filter(forward -> FORWARD.equals(forward.path("name").asText())))
                .singleElement()
                .satisfies(
                        forward -> assertThat(forward.path("address").asText()).isEqualTo(address(upstream)));
        try (var client = openMcpClient()) {
            client.initialize();
            assertPublished(client, "tools/list", "tools");
        }
    }

    private RawMcpClient openMcpClient() {
        return new RawMcpClient(getServerMcpBaseUrl() + "/" + testNamespaceName + "/mcp");
    }

    private static void assertPublished(RawMcpClient client, String method, String field) throws Exception {
        assertThat(publishedNames(client, method, field))
                .as("%s inventory", method)
                .containsExactlyInAnyOrder("pagination-" + field + "-first", "pagination-" + field + "-last");
    }

    private static List<String> publishedNames(RawMcpClient client, String method, String field) throws Exception {
        return ForwardInventoryAssertions.readInventory(client, method, field, "pagination-");
    }

    private static String address(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
    }

    private HttpServer startUpstream(Listing listing) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstreams.add(server);
        server.createContext("/mcp", exchange -> {
            try (exchange) {
                if (!"POST".equals(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(405, -1);
                    return;
                }
                JsonNode request = MAPPER.readTree(exchange.getRequestBody());
                String method = request.path("method").asText();
                if ("notifications/initialized".equals(method)) {
                    exchange.sendResponseHeaders(202, -1);
                    return;
                }

                var response = MAPPER.createObjectNode().put("jsonrpc", "2.0");
                response.set("id", request.get("id"));
                String cursor = request.path("params").path("cursor").asText("");
                switch (method) {
                    case "initialize" -> {
                        var result = response.putObject("result");
                        result.put(
                                "protocolVersion",
                                request.path("params").path("protocolVersion").asText());
                        result.putObject("serverInfo")
                                .put("name", "pagination-upstream")
                                .put("version", "1");
                        var capabilities = result.putObject("capabilities");
                        List.of("tools", "resources", "prompts").forEach(capabilities::putObject);
                    }
                    case "tools/list" -> toolPage(response, listing, cursor);
                    case "resources/list" -> completePage(response, "resources", cursor);
                    case "resources/templates/list" -> completePage(response, "resourceTemplates", cursor);
                    case "prompts/list" -> completePage(response, "prompts", cursor);
                    default -> respondMethodNotFound(response);
                }
                byte[] body = response.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        return server;
    }

    private static void toolPage(ObjectNode response, Listing listing, String cursor) {
        switch (listing) {
            case UNSUPPORTED_TOOLS -> respondMethodNotFound(response);
            case LATE_METHOD_NOT_FOUND -> {
                switch (cursor) {
                    case "" -> {
                        var result = response.putObject("result").put("nextCursor", SECOND_PAGE);
                        addEntry(result.putArray("tools").addObject(), "tools", "partial");
                    }
                    case SECOND_PAGE -> respondMethodNotFound(response);
                    default -> respondInvalidCursor(response);
                }
            }
            case EXACT_LIMITS, PAGE_LIMIT -> pageLimitResponse(response, cursor, listing == Listing.EXACT_LIMITS);
            case ITEM_LIMIT -> itemOverflowResponse(response, cursor);
            case COMPLETE -> completePage(response, "tools", cursor);
        }
    }

    private static void pageLimitResponse(ObjectNode response, String cursor, boolean finishAtLimit) {
        int page = cursor.isEmpty() ? 1 : Integer.parseInt(cursor);
        var result = response.putObject("result");
        if (page < (finishAtLimit ? 100 : 101)) {
            result.put("nextCursor", Integer.toString(page + 1));
        }
        var tools = result.putArray("tools");
        if (finishAtLimit) {
            for (int index = 0; index < 5; index++) {
                addEntry(tools.addObject(), "tools", page + "-" + index);
            }
        }
    }

    private static void itemOverflowResponse(ObjectNode response, String cursor) {
        switch (cursor) {
            case "" -> {
                var result = response.putObject("result").put("nextCursor", SECOND_PAGE);
                var tools = result.putArray("tools");
                for (int index = 0; index < 499; index++) {
                    addEntry(tools.addObject(), "tools", "overflow-" + index);
                }
            }
            case SECOND_PAGE -> {
                var tools = response.putObject("result").putArray("tools");
                addEntry(tools.addObject(), "tools", "overflow-499");
                addEntry(tools.addObject(), "tools", "overflow-500");
            }
            default -> respondInvalidCursor(response);
        }
    }

    private static void completePage(ObjectNode response, String kind, String cursor) {
        switch (cursor) {
            case "" -> {
                var result = response.putObject("result").put("nextCursor", SECOND_PAGE);
                addEntry(result.putArray(kind).addObject(), kind, "first");
            }
            case SECOND_PAGE ->
                response.putObject("result").put("nextCursor", THIRD_PAGE).putArray(kind);
            case THIRD_PAGE -> {
                var result = response.putObject("result").put("nextCursor", "");
                addEntry(result.putArray(kind).addObject(), kind, "last");
            }
            default -> respondInvalidCursor(response);
        }
    }

    private static void addEntry(ObjectNode entry, String kind, String suffix) {
        String name = "pagination-" + kind + "-" + suffix;
        entry.put("name", name);
        switch (kind) {
            case "tools" -> entry.putObject("inputSchema").put("type", "object");
            case "resources" -> entry.put("uri", "test://" + name);
            case "resourceTemplates" -> entry.put("uriTemplate", "test://" + name + "/{id}");
            default -> {
                // Prompts need only a name.
            }
        }
    }

    private static void respondMethodNotFound(ObjectNode response) {
        response.putObject("error").put("code", -32601).put("message", "Method not found");
    }

    private static void respondInvalidCursor(ObjectNode response) {
        response.putObject("error").put("code", -32602).put("message", "Unexpected cursor");
    }
}
