package ai.wanaku.test.governance;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import ai.wanaku.test.client.AuditClient;
import ai.wanaku.test.client.ForwardsClient;
import ai.wanaku.test.client.NamespaceClient;
import ai.wanaku.test.managers.WanakuServerManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(120)
class DiscoveryCredentialITCase extends GovernanceTestBase {
    private static final String NAMESPACE = "discovery-credentials";
    private static final String FORWARD = "discovery-credential-forward";
    private static final String BINDING = "discovery-credential-binding";
    private static final String USER = "synthetic-discovery-user";
    private static final String PASSWORD = "synthetic-discovery-password";
    private static final String BASIC =
            "Basic " + Base64.getEncoder().encodeToString((USER + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8));
    private static final String MALFORMED = "synthetic-invalid\nheader";

    private final AtomicInteger upstreamRequests = new AtomicInteger();
    private HttpServer upstream;
    private String origin;

    @AfterEach
    void stopDiscoveryUpstream() {
        if (upstream != null) {
            upstream.stop(0);
        }
    }

    @Test
    void discoveryUsesOrderedBasicSecretsAndReusesTheCacheOnRefresh() throws Exception {
        startDiscoveryUpstream(BASIC);
        startServer(binding("basic", "[env:TEST_DISCOVERY_USER, env:TEST_DISCOVERY_PASSWORD]", NAMESPACE));
        JsonNode registered = registerForward(BINDING);
        assertThat(registered.path("tools_discovered").asInt(-1)).isEqualTo(1);
        assertThat(registered.at("/forward/serverInfo/instructions").asText()).isEqualTo("fixture <redacted>");

        int requestsAfterRegistration = upstreamRequests.get();
        new ForwardsClient(server.getBaseUrl(), null).refresh(FORWARD);
        assertThat(upstreamRequests.get()).isGreaterThan(requestsAfterRegistration);
        JsonNode events = discoveryEvents();
        assertThat(events).hasSize(2);
        assertThat(events.findValuesAsText("reason_code")).containsExactlyInAnyOrder("resolved", "cache_hit");
        for (JsonNode event : events) {
            assertThat(event.path("decision").asText()).isEqualTo("allow");
            assertThat(event.at("/attributes/binding_id").asText()).isEqualTo(BINDING);
            assertThat(event.at("/attributes/mechanism").asText()).isEqualTo("basic");
            assertThat(event.at("/attributes/expiry_category").asText()).isEqualTo("binding_ttl");
            assertThat(AuditRequests.textValues(event.at("/attributes/resolver_types")))
                    .containsExactly("env", "env");
        }
    }

    @Test
    void discoveryWithoutBindingUsesNoAuthorizationAndEmitsNoCredentialEvent() throws Exception {
        startDiscoveryUpstream(null);
        startServer("");
        assertThat(registerForward(null).path("tools_discovered").asInt(-1)).isEqualTo(1);
        assertThat(discoveryEvents()).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "binding_not_found, block",
        "restriction_violation, block",
        "secret_not_found, error",
        "injection_failure, error"
    })
    void credentialFailureStopsDiscoveryBeforeUpstreamContact(String reason, String decision) throws Exception {
        startDiscoveryUpstream(null);
        startServer(
                switch (reason) {
                    case "binding_not_found" -> "";
                    case "restriction_violation" ->
                        binding("bearer", "[env:TEST_DISCOVERY_MISSING_2374]", "other-namespace");
                    case "secret_not_found" ->
                        binding("basic", "[env:TEST_DISCOVERY_USER, env:TEST_DISCOVERY_MISSING_2374]", NAMESPACE);
                    case "injection_failure" -> binding("bearer", "[env:TEST_DISCOVERY_MALFORMED]", NAMESPACE);
                    default -> throw new IllegalArgumentException(reason);
                });

        JsonNode registered = registerForward(BINDING);
        assertThat(registered.path("tools_discovered").asInt(-1)).isZero();
        assertThat(registered.at("/forward/available").asBoolean(true)).isFalse();
        assertThat(registered.at("/forward/statusMessage").asText())
                .contains("discovery credential brokerage failed")
                .doesNotContain("synthetic-invalid", "TEST_DISCOVERY_");
        assertThat(upstreamRequests.get()).isZero();

        JsonNode events = discoveryEvents();
        assertThat(events).hasSize(1);
        JsonNode event = events.get(0);
        assertThat(event.path("decision").asText()).isEqualTo(decision);
        assertThat(event.path("reason_code").asText()).isEqualTo(reason);
        assertThat(event.at("/attributes/binding_id").asText()).isEqualTo(BINDING);
    }

    private String binding(String mechanism, String secretRefs, String namespace) {
        return """
                bindings:
                  - id: %s
                    forward_id: %s
                    origin: "%s"
                    mechanism: {type: %s}
                    secret_refs: %s
                    allowed_purposes: [discovery]
                    restrictions:
                      namespaces: [%s]
                    cache: {max_ttl_seconds: 300}
                """
                .formatted(BINDING, FORWARD, origin, mechanism, secretRefs, namespace);
    }

    private void startServer(String bindings) throws IOException {
        server = new WanakuServerManager(baseConfig.toBuilder()
                .governanceEnabled(true)
                .actionPolicyJson(GovernancePolicies.policy())
                .governanceJson(GovernancePolicies.enforce("allow"))
                .llmConnectionUrl(llmStub.getConnectionUrl())
                .extraWanakuConfig(bindings)
                .build());
        server.prepare();
        server.addEnvironmentVariable("WANAKU_FORWARD_HEALTHCHECK_INTERVAL", "0");
        server.addEnvironmentVariable("TEST_DISCOVERY_USER", USER);
        server.addEnvironmentVariable("TEST_DISCOVERY_PASSWORD", PASSWORD);
        server.addEnvironmentVariable("TEST_DISCOVERY_MALFORMED", MALFORMED);
        server.start(getClass().getSimpleName());
        new NamespaceClient(server.getBaseUrl(), null).create(NAMESPACE);
    }

    private JsonNode registerForward(String bindingId) throws Exception {
        var body = MAPPER.createObjectNode()
                .put("name", FORWARD)
                .put("namespace", NAMESPACE)
                .put("address", origin + "/mcp");
        if (bindingId != null) {
            body.putObject("credentialBindings").put("discovery", bindingId);
        }
        try (HttpClient http = HttpClient.newHttpClient()) {
            var response = http.send(
                    HttpRequest.newBuilder(URI.create(server.getBaseUrl() + "/api/v1/forwards"))
                            .timeout(Duration.ofSeconds(30))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            JsonNode data = MAPPER.readTree(response.body()).path("data");
            assertThat(data.isObject()).as("Forward registration response data").isTrue();
            return data;
        }
    }

    private JsonNode discoveryEvents() {
        try (AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            JsonNode events = audit.listEvents(Map.of("operation", "credential/discovery", "target", FORWARD))
                    .path("events");
            assertThat(events.isArray()).isTrue();
            assertThat(events.toString()).doesNotContain(USER, PASSWORD, BASIC, "synthetic-invalid", "TEST_DISCOVERY_");
            return events;
        }
    }

    private void startDiscoveryUpstream(String expectedAuthorization) throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/mcp", exchange -> {
            try (exchange) {
                upstreamRequests.incrementAndGet();
                if (!"POST".equals(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(405, -1);
                    return;
                }
                String authorization = exchange.getRequestHeaders().getFirst("Authorization");
                if (!Objects.equals(expectedAuthorization, authorization)) {
                    exchange.sendResponseHeaders(401, -1);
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
                var result = response.putObject("result");
                switch (method) {
                    case "initialize" -> {
                        result.put(
                                "protocolVersion",
                                request.at("/params/protocolVersion").asText());
                        result.putObject("serverInfo")
                                .put("name", "discovery-fixture")
                                .put("version", "1");
                        result.put("instructions", authorization == null ? "fixture" : "fixture " + authorization);
                        var capabilities = result.putObject("capabilities");
                        capabilities.putObject("tools");
                        capabilities.putObject("resources");
                        capabilities.putObject("prompts");
                    }
                    case "tools/list" ->
                        result.putArray("tools")
                                .addObject()
                                .put("name", CAPTURE_TOOL)
                                .putObject("inputSchema")
                                .put("type", "object");
                    case "resources/list" -> result.putArray("resources");
                    case "resources/templates/list" -> result.putArray("resourceTemplates");
                    case "prompts/list" -> result.putArray("prompts");
                    default -> {
                        exchange.sendResponseHeaders(400, -1);
                        return;
                    }
                }
                byte[] bytes = MAPPER.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        upstream.start();
        origin = "http://127.0.0.1:" + upstream.getAddress().getPort();
    }
}
