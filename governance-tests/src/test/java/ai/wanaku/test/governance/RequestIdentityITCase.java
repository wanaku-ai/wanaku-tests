package ai.wanaku.test.governance;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.awaitility.Awaitility;
import ai.wanaku.test.config.TestConfiguration;
import ai.wanaku.test.managers.WanakuServerManager;
import ai.wanaku.test.utils.PortUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The trusted request identity of wanaku-ai/wanaku#2464 on the MCP, A2A, inference and management
 * listeners. The tests send the headers that oauth2-proxy sets. The test JVM always connects from
 * loopback, so {@code identity.trusted_proxies} decides if it is the proxy or a caller that forges
 * the headers.
 */
@Timeout(120)
class RequestIdentityITCase extends GovernanceTestBase {
    private static final String ISSUER = "https://idp.example/realms/wanaku";
    private static final String LOOPBACK_PROXY = "127.0.0.1/32";
    /** A documentation address (RFC 5737), so no test request can come from it. */
    private static final String OTHER_PROXY = "192.0.2.1";

    private static final String[] EVERY_LISTENER = {"management", "mcp", "inference", "a2a"};
    private static final String NAMESPACE = "identity";
    private static final String AGENT = "worker";
    private static final String INFERENCE_PATH = "/v1/chat/completions";
    private static final String EVENTS = "/api/v1/audit/events?limit=1000";
    private static final int IDENTITY_REQUIRED_CODE = -32001;

    /** Headers that must not change or supply an identity, whoever sends them. */
    private static final Map<String, String> UNUSED_IDENTITY_HEADERS = Map.of(
            "X-Auth-Request-User", "forged-user",
            "X-Auth-Request-Email", "forged@example.com",
            "X-Forwarded-Email", "forged@example.com",
            "X-Forwarded-Preferred-Username", "forged-name",
            "X-Forwarded-Access-Token", "forged-token",
            "X_Forwarded_User", "forged-underscore");

    @TempDir
    Path components;

    private IdentityUpstream upstream;
    private HttpClient http;
    private int inferencePort;

    @BeforeEach
    void startUpstream() throws IOException {
        upstream = new IdentityUpstream();
        // HTTP/1.1 keeps repeated headers as separate lines and reuses the connection.
        http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    @AfterEach
    void stopUpstream() {
        if (http != null) {
            http.close();
        }
        if (upstream != null) {
            upstream.close();
        }
    }

    @Test
    @DisplayName("A trusted proxy supplies the actor on every listener, and no identity header goes upstream")
    void trustedProxyIdentityReachesEveryListener() throws Exception {
        startIdentityServer(LOOPBACK_PROXY, EVERY_LISTENER);
        Map<String, String> headers = with(UNUSED_IDENTITY_HEADERS, identity("user-1"));
        headers.put("X-Team", "blue");
        registerTargets(NAMESPACE, headers);
        requireIdentity(NAMESPACE, headers);

        assertThat(callTool(NAMESPACE, "identity-mcp", headers).has("error")).isFalse();
        assertAccepted(callAgent(NAMESPACE, headers));
        assertAccepted(callInference(headers));

        for (String operation : List.of("tools/call", "SendMessage")) {
            List<JsonNode> events = events(headers, operation);
            assertThat(events).as(operation).isNotEmpty().allSatisfy(event -> {
                assertThat(event.path("actor").asText()).isEqualTo(actor("user-1"));
                assertThat(event.path("workload").asText()).isEqualTo("agent-user-1");
            });
        }
        assertForwardedWithoutIdentityHeaders();
        assertThat(upstreamHeaders(IdentityUpstream.MCP_PATH))
                .as("WANAKU_FORWARD_HEADERS still forwards an ordinary header")
                .containsEntry("x-team", "blue");
        assertThat(upstreamHeaders(INFERENCE_PATH))
                .as("The model provider still receives the Authorization header")
                .containsEntry("authorization", headers.get("Authorization"));
    }

    @Test
    @DisplayName("Requests of different callers on one connection keep separate identities")
    void callersThatShareAConnectionKeepTheirOwnIdentity() throws Exception {
        startIdentityServer(LOOPBACK_PROXY);
        registerTargets(NAMESPACE, Map.of());

        for (int round = 0; round < 3; round++) {
            callTool(NAMESPACE, "first-" + round, identity("user-1"));
            callTool(NAMESPACE, "none-" + round, Map.of());
            callTool(NAMESPACE, "second-" + round, identity("user-2"));
        }

        List<JsonNode> events = events(Map.of(), "tools/call");
        for (int round = 0; round < 3; round++) {
            assertThat(actorsOf(events, "first-" + round)).containsOnly(actor("user-1"));
            assertThat(actorsOf(events, "none-" + round)).containsOnly((String) null);
            assertThat(actorsOf(events, "second-" + round)).containsOnly(actor("user-2"));
        }
    }

    @Test
    @DisplayName("Policy and evaluator revisions record the caller that created, restored or submitted them")
    void revisionsRecordTheCaller() throws Exception {
        startIdentityServer(LOOPBACK_PROXY, "management");
        String policies = "/api/v1/action-policies";
        assertThat(revisionActors(policies))
                .as("The startup revision has no actor")
                .containsExactly((String) null);

        ObjectNode update = MAPPER.createObjectNode();
        update.set("policy", MAPPER.readTree(GovernancePolicies.policy(GovernancePolicies.allowTool("new", "echo"))));
        assertStatus(manage("PUT", policies, update, identity("user-1")), 200);
        assertStatus(
                manage("POST", policies + "/revisions/1/activate", MAPPER.createObjectNode(), identity("user-2")), 200);
        JsonNode invalid = MAPPER.readTree(
                """
                {"policy":{"rules":[{"id":"invalid","effect":"deny","selectors":{}}]}}
                """);
        assertStatus(manage("PUT", policies, invalid, identity("user-1")), 422);
        assertThat(revisionActors(policies)).containsExactly(null, actor("user-1"), actor("user-2"), actor("user-1"));

        String evaluators = "/api/v1/evaluators";
        JsonNode noEvaluators = MAPPER.readTree("{\"evaluators\":[]}");
        assertStatus(manage("PUT", evaluators, noEvaluators, identity("user-1")), 200);
        assertStatus(
                manage("POST", evaluators + "/revisions/1/activate", MAPPER.createObjectNode(), identity("user-2")),
                200);
        assertThat(revisionActors(evaluators)).containsExactly(actor("user-1"), actor("user-2"));
        assertThat(events(identity("user-1"), "evaluator.update"))
                .extracting(RequestIdentityITCase::actorOf)
                .containsExactly(actor("user-1"));
        assertThat(events(identity("user-1"), "evaluator.revision.activate"))
                .extracting(RequestIdentityITCase::actorOf)
                .containsExactly(actor("user-2"));
    }

    @Test
    @DisplayName("Every listener that requires an identity rejects forged headers from an untrusted peer")
    void forgedIdentityIsDeniedOnEveryListener() throws Exception {
        startIdentityServer(OTHER_PROXY, EVERY_LISTENER);
        Map<String, String> forged = with(identity("user-1"), UNUSED_IDENTITY_HEADERS);
        // The peer address decides, not the address that the caller claims.
        forged.put("X-Forwarded-For", OTHER_PROXY);

        assertStatus(send("POST", mcpUrl(NAMESPACE), toolCall("forged"), forged), 401);
        assertStatus(callAgent(NAMESPACE, forged), 401);
        assertStatus(callInference(forged), 401);
        assertStatus(manage("GET", EVENTS, null, forged), 401);
        assertStatus(manage("POST", "/api/v1/namespaces", namespace("forged-namespace"), forged), 401);
        assertThat(upstream.governedRequests()).isEmpty();
        assertStatus(manage("GET", "/healthz", null, Map.of()), 200);
    }

    @Test
    @DisplayName("Forged headers give no identity on open paths, and a namespace with authRequired denies them")
    void forgedIdentityIsIgnoredAndStripped() throws Exception {
        startIdentityServer(OTHER_PROXY);
        Map<String, String> forged = with(identity("user-1"), UNUSED_IDENTITY_HEADERS);
        registerTargets(NAMESPACE, forged);

        assertThat(callTool(NAMESPACE, "forged-open", forged).has("error")).isFalse();
        assertAccepted(callAgent(NAMESPACE, forged));
        assertAccepted(callInference(forged));
        assertForwardedWithoutIdentityHeaders();
        ObjectNode update = MAPPER.createObjectNode();
        update.set("policy", MAPPER.readTree(GovernancePolicies.policy()));
        assertStatus(manage("PUT", "/api/v1/action-policies", update, forged), 200);
        assertThat(revisionActors("/api/v1/action-policies")).containsOnly((String) null);

        requireIdentity(NAMESPACE, forged);

        assertIdentityRequired(callTool(NAMESPACE, "forged-required", forged));
        assertStatus(callAgent(NAMESPACE, forged), 401);
        assertStatus(send("GET", agentUrl(NAMESPACE) + "/.well-known/agent-card.json", null, forged), 401);
        assertThat(upstream.governedRequests())
                .as("A denied request does not reach the upstream")
                .hasSize(3);

        List<JsonNode> events = events(forged, null);
        assertThat(events).isNotEmpty().allSatisfy(event -> assertThat(actorOf(event))
                .as("Event: %s", event)
                .isNull());
        List<JsonNode> denials = identityDenials(events);
        assertThat(denials).extracting(event -> event.path("protocol").asText()).contains("mcp", "a2a");
        assertThat(denials).allSatisfy(event -> {
            assertThat(event.path("decision").asText()).isEqualTo("block");
            assertThat(event.path("namespace").asText()).isEqualTo(NAMESPACE);
        });
    }

    @Test
    @DisplayName("A trusted proxy that sends no user reaches only the public routes")
    void trustedProxyWithoutAUserReachesOnlyPublicRoutes() throws Exception {
        startIdentityServer(LOOPBACK_PROXY, EVERY_LISTENER);

        assertStatus(send("POST", mcpUrl(NAMESPACE), toolCall("no-user"), UNUSED_IDENTITY_HEADERS), 401);
        assertStatus(callAgent(NAMESPACE, UNUSED_IDENTITY_HEADERS), 401);
        assertStatus(callInference(UNUSED_IDENTITY_HEADERS), 401);
        assertStatus(manage("GET", EVENTS, null, UNUSED_IDENTITY_HEADERS), 401);
        assertThat(upstream.governedRequests()).isEmpty();

        assertStatus(manage("GET", "/healthz", null, Map.of()), 200);
        assertStatus(manage("GET", "/health", null, Map.of()), 200);
        String discovery = "/.well-known/oauth-protected-resource/" + NAMESPACE + "/mcp";
        assertStatus(send("GET", server.getMcpBaseUrl() + discovery, null, Map.of()), 200);
        assertStatus(send("GET", inferenceUrl("/.well-known/openid-configuration"), null, Map.of()), 401);
        Map<String, String> preflight = Map.of("Origin", "https://ui.example", "Access-Control-Request-Method", "POST");
        assertThat(send("OPTIONS", mcpUrl(NAMESPACE), null, preflight).statusCode())
                .as("CORS preflight")
                .isBetween(200, 299);

        assertThat(identityDenials(events(identity("auditor"), null)))
                .as("One denial for MCP and A2A, and two for inference")
                .hasSize(4)
                .allSatisfy(event -> assertThat(event.path("protocol").asText()).isEqualTo("http"));
    }

    @Test
    @DisplayName("Ambiguous, oversized or conflicting proxy values supply no identity")
    void invalidProxyValuesSupplyNoIdentity() throws Exception {
        startIdentityServer(LOOPBACK_PROXY, "inference");
        List<String> user = List.of("X-Forwarded-User", "user-1");

        Map<String, List<String>> accepted = new LinkedHashMap<>();
        accepted.put("user without a token", user);
        accepted.put("provider API key instead of a token", join(user, "Authorization", "Bearer provider-key"));
        accepted.put("agreeing token", join(user, "Authorization", token(claims("user-1"))));
        accepted.put("longest subject", List.of("X-Forwarded-User", "u".repeat(256)));
        accepted.put("most roles", join(user, "X-Forwarded-Groups", roles(128)));
        for (var entry : accepted.entrySet()) {
            assertThat(callInference(entry.getValue()).statusCode())
                    .as(entry.getKey())
                    .isEqualTo(200);
        }

        Map<String, List<String>> rejected = new LinkedHashMap<>();
        rejected.put("empty user", List.of("X-Forwarded-User", ""));
        rejected.put("repeated user", join(user, "X-Forwarded-User", "user-2"));
        rejected.put("too long subject", List.of("X-Forwarded-User", "u".repeat(257)));
        rejected.put(
                "repeated groups", join(join(user, "X-Forwarded-Groups", "role:a"), "X-Forwarded-Groups", "role:b"));
        rejected.put("too many roles", join(user, "X-Forwarded-Groups", roles(129)));
        rejected.put("token of another subject", join(user, "Authorization", token(claims("user-2"))));
        rejected.put(
                "token of another issuer",
                join(user, "Authorization", token(claims("user-1").put("iss", "https://other.example"))));
        rejected.put(
                "workload claim that is not a string",
                join(user, "Authorization", token(claims("user-1").put("azp", 7))));
        ObjectNode objectClaim = claims("user-1");
        objectClaim.putObject("department").put("name", "finance");
        rejected.put("projected claim that is an object", join(user, "Authorization", token(objectClaim)));
        rejected.put(
                "projected claim that is too large",
                join(user, "Authorization", token(claims("user-1").put("department", "d".repeat(1024)))));
        String validToken = token(claims("user-1"));
        rejected.put("repeated token", join(join(user, "Authorization", validToken), "Authorization", validToken));
        for (var entry : rejected.entrySet()) {
            assertThat(callInference(entry.getValue()).statusCode())
                    .as(entry.getKey())
                    .isEqualTo(401);
        }
        assertThat(upstream.governedRequests()).hasSize(accepted.size());
    }

    @Test
    @DisplayName("A virtual namespace requires an identity when its entry or a member requires it")
    void virtualNamespaceTakesTheRequirementOfItsMembers() throws Exception {
        startIdentityServer(LOOPBACK_PROXY);
        String open = "identity-open";
        registerTargets(NAMESPACE, Map.of());
        registerTargets(open, Map.of());
        createVirtualNamespace("open-group", open);
        createVirtualNamespace("mixed-group", open, NAMESPACE);
        createVirtualNamespace("locked-group", open);
        JsonNode openTool = toolCall(open + "/" + IdentityUpstream.TOOL, "virtual");
        for (String group : List.of("open-group", "mixed-group", "locked-group")) {
            assertThat(callMcp("virtual-ns/" + group, openTool, null, Map.of()).has("error"))
                    .as("%s before the requirement", group)
                    .isFalse();
        }

        requireIdentity(NAMESPACE, Map.of());
        ObjectNode locked = namespace("locked-group").put("authRequired", true);
        locked.putArray("members").add(open);
        assertStatus(manage("PUT", "/api/v1/namespaces/locked-group", locked, Map.of()), 200);

        assertThat(callMcp("virtual-ns/open-group", openTool, null, Map.of()).has("error"))
                .isFalse();
        assertThat(callTool(open, "direct-open", Map.of()).has("error")).isFalse();
        for (String group : List.of("mixed-group", "locked-group")) {
            String path = "virtual-ns/" + group;
            String catalog = server.getA2aBaseUrl() + "/" + path + "/a2a";
            String agent = catalog + "/" + open + "/" + AGENT;
            assertIdentityRequired(callMcp(path, openTool, null, Map.of()));
            assertIdentityRequired(callMcp(path, toolsList(), null, Map.of()));
            assertStatus(send("GET", catalog, null, Map.of()), 401);
            assertStatus(send("POST", agent, agentMessage(), Map.of()), 401);

            assertThat(callMcp(path, openTool, null, identity("user-1")).has("error"))
                    .isFalse();
            assertStatus(send("GET", catalog, null, identity("user-1")), 200);
            assertAccepted(send("POST", agent, agentMessage(), identity("user-1")));
        }
    }

    @Test
    @DisplayName("The audit redaction rules apply to the actor of events and revisions")
    void actorIsRedactedInEventsAndRevisions() throws Exception {
        startIdentityServer(LOOPBACK_PROXY);
        registerTargets(NAMESPACE, Map.of());
        // The server configuration adds the prefix to audit.token_prefixes.
        String subject = "tenantkey-synthetic-subject";

        callTool(NAMESPACE, "redacted", identity(subject));
        ObjectNode update = MAPPER.createObjectNode();
        update.set("policy", MAPPER.readTree(GovernancePolicies.policy()));
        assertStatus(manage("PUT", "/api/v1/action-policies", update, identity(subject)), 200);

        List<JsonNode> events = events(Map.of(), "tools/call");
        assertThat(actorsOf(events, "redacted")).containsOnly("[REDACTED]");
        assertThat(revisionActors("/api/v1/action-policies")).last().isEqualTo("[REDACTED]");
    }

    @Test
    @DisplayName("A nested call of a WASM tool handler keeps the identity of the caller")
    void nestedWasmCallKeepsTheCallerIdentity() throws Exception {
        startIdentityServer(LOOPBACK_PROXY);
        registerTargets(NAMESPACE, Map.of());
        requireIdentity(NAMESPACE, Map.of());
        String handlerName = "identity-proxy";
        ObjectNode handler = MAPPER.createObjectNode()
                .put(
                        "path",
                        WasmHandlerFixtures.host(components, handlerName, "dispatch", NAMESPACE, IdentityUpstream.TOOL)
                                .toString());
        handler.putObject("tool")
                .put("name", handlerName)
                .put("description", "Calls the upstream tool")
                .put("uri", "")
                .put("type", "wasm")
                .put("namespace", NAMESPACE)
                .putObject("inputSchema")
                .put("type", "object");
        handler.putArray("allowed_namespaces").add(NAMESPACE);
        assertStatus(
                manage("PUT", "/api/v1/tool-handlers", MAPPER.createArrayNode().add(handler), Map.of()), 200);

        JsonNode call = toolCall(handlerName, "nested");
        assertIdentityRequired(callMcp(NAMESPACE, call, null, Map.of()));
        assertThat(upstream.governedRequests()).isEmpty();
        JsonNode response = callMcp(NAMESPACE, call, null, identity("user-1"));

        assertThat(response.has("error")).as("Response: %s", response).isFalse();
        assertThat(upstream.governedRequests()).hasSize(1);
        List<JsonNode> nested = events(Map.of(), "tools/call").stream()
                .filter(event ->
                        IdentityUpstream.TOOL.equals(event.path("target").asText()))
                .toList();
        assertThat(nested)
                .isNotEmpty()
                .extracting(RequestIdentityITCase::actorOf)
                .containsOnly(actor("user-1"));
    }

    static Stream<Arguments> invalidConfigurations() {
        ObjectNode valid = identityConfig(LOOPBACK_PROXY);
        ObjectNode noProxies = valid.deepCopy();
        noProxies.putArray("trusted_proxies");
        return Stream.of(
                Arguments.of("undeclared boundary", valid, "", "set WANAKU_AUTH_BOUNDARY=trusted_proxy"),
                Arguments.of(
                        "development boundary",
                        valid,
                        "public_unauthenticated_dev",
                        "set WANAKU_AUTH_BOUNDARY=trusted_proxy"),
                Arguments.of("no proxies", noProxies, "trusted_proxy", "trusted_proxies must not be empty"),
                Arguments.of(
                        "every address",
                        identityConfig("0.0.0.0/0"),
                        "trusted_proxy",
                        "'0.0.0.0/0' trusts every address"),
                Arguments.of(
                        "proxy hostname",
                        identityConfig("proxy.example"),
                        "trusted_proxy",
                        "'proxy.example' is not an IP address or CIDR range"),
                Arguments.of(
                        "issuer that is not a URL",
                        valid.deepCopy().put("issuer", "wanaku"),
                        "trusted_proxy",
                        "issuer must be an absolute URL"),
                Arguments.of(
                        "misspelled listener",
                        identityConfig(LOOPBACK_PROXY, "mpc"),
                        "trusted_proxy",
                        "unknown HTTP listener 'mpc'"),
                Arguments.of(
                        "unknown setting",
                        valid.deepCopy().put("trusted_peers", "any"),
                        "trusted_proxy",
                        "trusted_peers"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidConfigurations")
    @DisplayName("An identity section that is not safe stops the startup")
    void invalidIdentityConfigurationStopsTheServer(
            String scenario, ObjectNode identity, String boundary, String diagnostic) throws Exception {
        TestConfiguration config = baseConfig.toBuilder()
                .governanceEnabled(true)
                .mcpIdFilterEnabled(true)
                .extraWanakuConfig("identity: " + identity)
                .llmConnectionUrl(llmStub.getConnectionUrl())
                .build();
        server = new WanakuServerManager(config);
        server.prepare();
        server.addEnvironmentVariable("WANAKU_AUTH_BOUNDARY", boundary);

        int exitCode = server.startExpectingExit(getClass().getSimpleName(), Duration.ofSeconds(30));

        String log = Files.readString(server.getLogFile().toPath());
        assertThat(exitCode).as("Exit code for '%s'. Log:%n%s", scenario, log).isNotZero();
        assertThat(log).as("Diagnostic for '%s'", scenario).contains(diagnostic);
    }

    private void startIdentityServer(String trustedProxy, String... requiredListeners) throws Exception {
        inferencePort = PortUtils.findAvailablePort();
        baseConfig = baseConfig.toBuilder()
                .a2aEnabled(true)
                .forwardHeaders("x-forwarded-user,x-auth-request-user,x-team")
                .extraWanakuConfig("identity: " + identityConfig(trustedProxy, requiredListeners))
                .build();
        startGovernedServer(
                GovernancePolicies.policy(GovernancePolicies.allowTool("startup", IdentityUpstream.TOOL)),
                GovernancePolicies.enforce("allow"),
                "{\"token_prefixes\":[\"tenantkey-\"]}");
        // The health check covers only the management listener.
        for (String url : List.of(server.getMcpBaseUrl(), server.getA2aBaseUrl(), inferenceUrl("/"))) {
            int port = URI.create(url).getPort();
            Awaitility.await("listener on port " + port)
                    .atMost(baseConfig.getDefaultTimeout())
                    .ignoreExceptions()
                    .until(() -> {
                        try (Socket socket = new Socket()) {
                            socket.connect(new InetSocketAddress("127.0.0.1", port), 1000);
                            return true;
                        }
                    });
        }
    }

    /** Adds the inference listener, and declares the trusted boundary before the server starts. */
    @Override
    protected void configurePipeline(Path pipeline) throws IOException {
        server.addEnvironmentVariable("WANAKU_AUTH_BOUNDARY", "trusted_proxy");
        String listener =
                """
                listeners:
                  - name: inference
                    address: "0.0.0.0:%d"
                    filter_chains: [inference_proxy]
                """
                        .formatted(inferencePort);
        String chain =
                """

                filter_chains:
                  - name: inference_proxy
                    filters:
                      - filter: router
                        routes:
                          - path_prefix: "/"
                            cluster: inference
                      - filter: load_balancer
                        clusters:
                          - name: inference
                            endpoints: ["%s"]
                """
                        .formatted(upstream.authority());
        String generated = Files.readString(pipeline);
        assertThat(generated).startsWith("listeners:\n").contains("\nfilter_chains:\n");
        Files.writeString(
                pipeline,
                listener + generated.substring("listeners:\n".length()).replace("\nfilter_chains:\n", chain));
    }

    private static ObjectNode identityConfig(String trustedProxy, String... requiredListeners) {
        ObjectNode identity = MAPPER.createObjectNode().put("issuer", ISSUER).put("workload_claim", "azp");
        identity.putArray("trusted_proxies").add(trustedProxy);
        identity.putArray("claims").add("department");
        var listeners = identity.putArray("required_listeners");
        for (String listener : requiredListeners) {
            listeners.add(listener);
        }
        return identity;
    }

    /** Registers the upstream as an MCP forward and as an A2A agent, in a new namespace. */
    private void registerTargets(String namespace, Map<String, String> headers) throws Exception {
        assertStatus(manage("POST", "/api/v1/namespaces", namespace(namespace), headers), 200);
        ObjectNode forward = MAPPER.createObjectNode()
                .put("name", "forward-" + namespace)
                .put("address", upstream.url(IdentityUpstream.MCP_PATH))
                .put("namespace", namespace);
        assertThat(manage("POST", "/api/v1/forwards", forward, headers).statusCode())
                .isIn(200, 201);
        ObjectNode agent = MAPPER.createObjectNode()
                .put("name", AGENT)
                .put("address", upstream.url(IdentityUpstream.AGENT_PATH))
                .put("namespace", namespace);
        assertThat(manage("POST", "/api/v1/agents", agent, headers).statusCode())
                .isIn(200, 201);
        Awaitility.await("tool discovery in " + namespace)
                .atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(callMcp(namespace, toolsList(), null, headers)
                                .path("result")
                                .path("tools"))
                        .anyMatch(tool ->
                                IdentityUpstream.TOOL.equals(tool.path("name").asText())));
    }

    private void requireIdentity(String namespace, Map<String, String> headers) throws Exception {
        HttpResponse<String> response = manage(
                "PUT", "/api/v1/namespaces/" + namespace, namespace(namespace).put("authRequired", true), headers);
        assertStatus(response, 200);
        assertThat(data(response).path("authRequired").asBoolean()).isTrue();
    }

    private void createVirtualNamespace(String name, String... members) throws Exception {
        ObjectNode entry = namespace(name);
        var list = entry.putArray("members");
        for (String member : members) {
            list.add(member);
        }
        assertStatus(manage("POST", "/api/v1/namespaces", entry, Map.of()), 200);
    }

    private static ObjectNode namespace(String name) {
        return MAPPER.createObjectNode().put("name", name);
    }

    private JsonNode callTool(String namespace, String requestId, Map<String, String> headers) throws Exception {
        return callMcp(namespace, toolCall(requestId), requestId, headers);
    }

    private JsonNode callMcp(String path, JsonNode body, String requestId, Map<String, String> headers)
            throws Exception {
        return AuditRequests.send(http, server.getMcpBaseUrl(), path, body, requestId, headers);
    }

    private HttpResponse<String> callAgent(String namespace, Map<String, String> headers) throws Exception {
        return send("POST", agentUrl(namespace), agentMessage(), headers);
    }

    private HttpResponse<String> callInference(Map<String, String> headers) throws Exception {
        return send("POST", inferenceUrl(INFERENCE_PATH), MAPPER.readTree("{\"messages\":[]}"), headers);
    }

    private HttpResponse<String> callInference(List<String> headers) throws Exception {
        return send("POST", inferenceUrl(INFERENCE_PATH), MAPPER.readTree("{\"messages\":[]}"), headers);
    }

    private HttpResponse<String> manage(String method, String path, JsonNode body, Map<String, String> headers)
            throws Exception {
        return send(method, server.getBaseUrl() + path, body, headers);
    }

    private HttpResponse<String> send(String method, String url, JsonNode body, Map<String, String> headers)
            throws Exception {
        List<String> pairs = new ArrayList<>();
        headers.forEach((name, value) -> pairs.addAll(List.of(name, value)));
        return send(method, url, body, pairs);
    }

    /** Sends one request. {@code headers} alternates names and values, and can repeat a name. */
    private HttpResponse<String> send(String method, String url, JsonNode body, List<String> headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .method(
                        method,
                        body == null
                                ? HttpRequest.BodyPublishers.noBody()
                                : HttpRequest.BodyPublishers.ofString(body.toString()));
        if (!headers.isEmpty()) {
            request.headers(headers.toArray(String[]::new));
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String mcpUrl(String namespace) {
        return server.getMcpBaseUrl() + "/" + namespace + "/mcp";
    }

    private String agentUrl(String namespace) {
        return server.getA2aBaseUrl() + "/" + namespace + "/a2a/" + AGENT;
    }

    private String inferenceUrl(String path) {
        return "http://localhost:" + inferencePort + path;
    }

    private static JsonNode toolCall(String id) {
        return toolCall(IdentityUpstream.TOOL, id);
    }

    private static JsonNode toolCall(String tool, String id) {
        return AuditRequests.tool(id, tool, "identity");
    }

    private static JsonNode toolsList() {
        return MAPPER.createObjectNode().put("jsonrpc", "2.0").put("id", "list").put("method", "tools/list");
    }

    private static JsonNode agentMessage() throws Exception {
        return MAPPER.readTree(
                """
                {"jsonrpc":"2.0","id":1,"method":"message/send","params":{"message":{
                  "kind":"message","messageId":"m1","role":"user","parts":[{"kind":"text","text":"hi"}]}}}
                """);
    }

    /** The headers that oauth2-proxy sets for a verified caller. */
    private static Map<String, String> identity(String subject) {
        return Map.of(
                "X-Forwarded-User",
                subject,
                "X-Forwarded-Groups",
                "role:admin,role:wanaku:operator",
                "Authorization",
                token(claims(subject)));
    }

    private static ObjectNode claims(String subject) {
        return MAPPER.createObjectNode()
                .put("iss", ISSUER)
                .put("sub", subject)
                .put("azp", "agent-" + subject)
                .put("department", "finance");
    }

    /** An unsigned token. Wanaku relies on the proxy for the signature check. */
    private static String token(ObjectNode claims) {
        String payload = Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8));
        return "Bearer e30." + payload + ".signature";
    }

    private static String roles(int count) {
        return IntStream.range(0, count).mapToObj(index -> "r" + index).collect(Collectors.joining(","));
    }

    private static Map<String, String> with(Map<String, String> first, Map<String, String> second) {
        Map<String, String> all = new HashMap<>(first);
        all.putAll(second);
        return all;
    }

    private static List<String> join(List<String> headers, String name, String value) {
        return Stream.concat(headers.stream(), Stream.of(name, value)).toList();
    }

    private static String actor(String subject) {
        return ISSUER + "#" + subject;
    }

    private static String actorOf(JsonNode node) {
        return node.path("actor").textValue();
    }

    private static List<String> actorsOf(List<JsonNode> events, String requestId) {
        List<String> actors = new ArrayList<>();
        for (JsonNode event : events) {
            if (requestId.equals(event.path("request_id").asText())) {
                actors.add(actorOf(event));
            }
        }
        assertThat(actors).as("Events of request %s", requestId).isNotEmpty();
        return actors;
    }

    /** The audit events of an operation, or all events when {@code operation} is {@code null}. */
    private List<JsonNode> events(Map<String, String> headers, String operation) throws Exception {
        HttpResponse<String> response =
                manage("GET", EVENTS + (operation == null ? "" : "&operation=" + operation), null, headers);
        assertStatus(response, 200);
        List<JsonNode> events = new ArrayList<>();
        data(response).path("events").forEach(events::add);
        return events;
    }

    private static List<JsonNode> identityDenials(List<JsonNode> events) {
        return events.stream()
                .filter(event ->
                        "identity_required".equals(event.path("reason_code").asText()))
                .toList();
    }

    /** The actors of a revision history, oldest revision first. */
    private List<String> revisionActors(String path) throws Exception {
        HttpResponse<String> response = manage("GET", path + "/revisions", null, identity("auditor"));
        assertStatus(response, 200);
        List<JsonNode> revisions = new ArrayList<>();
        data(response).forEach(revisions::add);
        revisions.sort(Comparator.comparingLong(revision -> revision.path("id").asLong()));
        List<String> actors = new ArrayList<>();
        revisions.forEach(revision -> actors.add(actorOf(revision)));
        return actors;
    }

    private static JsonNode data(HttpResponse<String> response) throws Exception {
        return MAPPER.readTree(response.body()).path("data");
    }

    private Map<String, String> upstreamHeaders(String path) {
        List<IdentityUpstream.Request> requests = upstream.governedRequests().stream()
                .filter(request -> request.path().equals(path))
                .toList();
        assertThat(requests).as("Upstream requests for %s", path).hasSize(1);
        return requests.getFirst().headers();
    }

    /** One request of each proxied listener arrived, and none of them carries an identity header. */
    private void assertForwardedWithoutIdentityHeaders() {
        for (String path : List.of(IdentityUpstream.MCP_PATH, IdentityUpstream.AGENT_PATH, INFERENCE_PATH)) {
            assertThat(upstreamHeaders(path).keySet())
                    .as("Headers that %s received", path)
                    .noneMatch(name -> name.replace('_', '-')
                            .matches("x-auth-request-.*"
                                    + "|x-forwarded-(user|groups|email|preferred-username|access-token)"));
        }
    }

    private static void assertIdentityRequired(JsonNode response) {
        assertThat(response.path("error").path("code").asInt())
                .as("Response: %s", response)
                .isEqualTo(IDENTITY_REQUIRED_CODE);
        assertThat(response.path("error").path("message").asText()).isEqualTo("authentication required");
    }

    private static void assertAccepted(HttpResponse<String> response) throws Exception {
        assertStatus(response, 200);
        assertThat(MAPPER.readTree(response.body()).has("error"))
                .as("Response: %s", response.body())
                .isFalse();
    }

    private static void assertStatus(HttpResponse<String> response, int status) {
        assertThat(response.statusCode())
                .as("%s %s: %s", response.request().method(), response.uri(), response.body())
                .isEqualTo(status);
    }
}
