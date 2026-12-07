package ai.wanaku.test.governance;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import ai.wanaku.test.client.EvaluatorClient;
import ai.wanaku.test.config.TestConfiguration;
import ai.wanaku.test.managers.MockMcpServerManager;
import ai.wanaku.test.utils.PortUtils;
import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

class EvaluatorAuthorizedScopeITCase extends GovernanceTestBase {

    private static final String OWNER = "scope-owner";
    private static final String OTHER = "scope-other";
    private static final String CONVERSATION = "wk-shared-scope";
    private static final String OWNER_TEXT = "owner conversation marker";
    private static final String OTHER_TEXT = "other peer conversation marker";
    private static final String ANONYMOUS_TEXT = "anonymous conversation marker";
    private static final String FOREIGN_TOOL = "capture_isolated_tool";
    private static final String SHARED_TOOL = "scope_shared_tool";
    private static final String OWNER_DESCRIPTION = "Records owner scope";
    private static final String FOREIGN_DESCRIPTION = "Foreign namespace duplicate";
    private static final String SHARED_TOOL_PROPERTY = "capture.scope-shared-tool";
    private static final List<String> OWNER_TOOLS = List.of(
            CAPTURE_TOOL,
            SHARED_TOOL,
            "capture_typed_tool",
            "capture_structured_tool",
            "capture_error_tool",
            "capture_star*tool",
            "capture_question?tool");
    private static final String EXTERNAL_AUTHORIZATION_BINARY = "wanaku.test.server.external-authorization-binary";

    @TempDir
    Path files;

    private int ownerMcpPort;
    private int otherMcpPort;
    private int anonymousMcpPort;
    private int ownerInferencePort;
    private int otherInferencePort;
    private int anonymousInferencePort;

    @Override
    protected void checkAdditionalRequirements(TestConfiguration config) {
        String binary = System.getProperty(EXTERNAL_AUTHORIZATION_BINARY);
        assumeThat(binary)
                .as("Evaluator scope requires the test server adapter (set -D%s)", EXTERNAL_AUTHORIZATION_BINARY)
                .isNotBlank();
        assertThat(Files.isExecutable(Path.of(binary)))
                .as("Executable test server adapter")
                .isTrue();
    }

    @Override
    protected void configureGovernedServer(TestConfiguration.Builder builder) {
        builder.serverBinaryPath(Path.of(System.getProperty(EXTERNAL_AUTHORIZATION_BINARY)));
    }

    @Test
    void evaluatorUsesOnlyCatalogAndHistoryAuthorizedForTheRequest() throws Exception {
        int[] ports = PortUtils.findAvailablePorts(6);
        ownerMcpPort = ports[0];
        otherMcpPort = ports[1];
        anonymousMcpPort = ports[2];
        ownerInferencePort = ports[3];
        otherInferencePort = ports[4];
        anonymousInferencePort = ports[5];
        startGovernedServer(GovernancePolicies.policy(), GovernancePolicies.enforce("allow"));
        registerCaptureForward(OWNER);
        registerLabeledCaptureForward(
                OTHER,
                Map.of(),
                startAdditionalCaptureServer(additional -> additional.addSystemProperty(SHARED_TOOL_PROPERTY, "true")));
        registerEvaluator();
        llmStub.respondWithContent("[]");

        try (HttpClient http = HttpClient.newHttpClient()) {
            capture(http, ownerInferencePort, OWNER_TEXT);
            capture(http, otherInferencePort, OTHER_TEXT);
            capture(http, anonymousInferencePort, ANONYMOUS_TEXT);

            // The action checks its host imports before proposing the shared and foreign-only tools.
            llmStub.respondWithContent("[\"" + SHARED_TOOL + "\",\"" + FOREIGN_TOOL + "\"]");
            JsonNode filteredTools = assertList(http, baseUrl(ownerMcpPort), OWNER, List.of(SHARED_TOOL));
            assertThat(filteredTools.get(0).path("description").asText()).isEqualTo(OWNER_DESCRIPTION);
            assertThat(llmStub.getLastPrompt())
                    .contains("- " + SHARED_TOOL + ": " + OWNER_DESCRIPTION, OWNER_TEXT)
                    .doesNotContain(FOREIGN_TOOL, FOREIGN_DESCRIPTION, OTHER_TEXT, ANONYMOUS_TEXT);

            llmStub.respondWithContent("[]");
            assertList(http, baseUrl(otherMcpPort), OWNER, OWNER_TOOLS);
            assertThat(llmStub.getLastPrompt())
                    .contains("- " + CAPTURE_TOOL + ":", OTHER_TEXT)
                    .doesNotContain(FOREIGN_TOOL, OWNER_TEXT, ANONYMOUS_TEXT);

            assertList(http, baseUrl(ownerMcpPort), OTHER, List.of(SHARED_TOOL, FOREIGN_TOOL));
            assertThat(llmStub.getLastPrompt())
                    .contains("- " + FOREIGN_TOOL + ":", "- " + SHARED_TOOL + ": " + FOREIGN_DESCRIPTION)
                    .doesNotContain(
                            OWNER_DESCRIPTION,
                            CAPTURE_TOOL,
                            "## Conversation Context",
                            OWNER_TEXT,
                            OTHER_TEXT,
                            ANONYMOUS_TEXT);

            assertList(http, server.getMcpBaseUrl(), OWNER, OWNER_TOOLS);
            assertThat(llmStub.getLastPrompt())
                    .doesNotContain(
                            "## Available Tools", "## Conversation Context", OWNER_TEXT, OTHER_TEXT, ANONYMOUS_TEXT);

            int calls = llmStub.getCallCount();
            assertDenied(list(http, baseUrl(otherMcpPort), OTHER));
            assertDenied(list(http, baseUrl(anonymousMcpPort), OWNER));
            assertThat(llmStub.getCallCount()).isEqualTo(calls);
        }
    }

    @Override
    protected void configureCaptureServer(MockMcpServerManager capture) {
        capture.addSystemProperty(SHARED_TOOL_PROPERTY, "true");
    }

    @Override
    protected void configurePipeline(Path pipeline) throws IOException {
        String original = Files.readString(pipeline);
        String listeners = listener("owner_mcp", ownerMcpPort)
                + listener("other_mcp", otherMcpPort)
                + listener("anonymous_mcp", anonymousMcpPort)
                + listener("owner_inference", ownerInferencePort)
                + listener("other_inference", otherInferencePort)
                + listener("anonymous_inference", anonymousInferencePort);
        String chains = mcpChain("owner_mcp", authorization("owner", OWNER + ", " + OTHER))
                + mcpChain("other_mcp", authorization("other", OWNER))
                + mcpChain("anonymous_mcp", "")
                + inferenceChain("owner_inference", authorization("owner", OWNER))
                + inferenceChain("other_inference", authorization("other", OWNER))
                + inferenceChain("anonymous_inference", "");
        String configured = original.replace("listeners:\n", "listeners:\n" + listeners)
                .replace("filter_chains:\n", "filter_chains:\n" + chains);
        // The A2A harness already enables loopback upstreams in the generated pipeline.
        if (!server.getConfig().isA2aEnabled()) {
            configured = configured.replace(
                    "  skip_pipeline_validation: true",
                    "  skip_pipeline_validation: true\n  allow_private_endpoints: true\n  allow_private_upstreams: true");
        }
        Files.writeString(pipeline, configured);
    }

    private static String listener(String name, int port) {
        return "  - name: %s\n    address: \"127.0.0.1:%d\"\n    filter_chains: [%s]\n".formatted(name, port, name);
    }

    private static String authorization(String principal, String namespaces) {
        return "      - filter: test_namespace_grants\n        principal: fixture:%s\n        namespaces: [%s]\n"
                .formatted(principal, namespaces);
    }

    private static String mcpChain(String name, String authorization) {
        return """
                  - name: %s
                    filters:
                      - filter: mcp
                      - filter: wanaku_mcp_id
                      - filter: wanaku_namespace
                %s      - filter: wanaku_namespace_authorization
                      - filter: wanaku_action_policy
                      - filter: wanaku_evaluator
                      - filter: wanaku_tool_list
                """
                .formatted(name, authorization);
    }

    private String inferenceChain(String name, String authorization) {
        return """
                  - name: %s
                    filters:
                %s      - filter: wanaku_intercept
                        conversation_namespace: %s
                      - filter: router
                        routes:
                          - path_prefix: "/"
                            cluster: %s
                      - filter: load_balancer
                        clusters:
                          - name: %s
                            endpoints: ["%s"]
                """
                .formatted(
                        name,
                        authorization,
                        OWNER,
                        name,
                        name,
                        URI.create(llmStub.getConnectionUrl()).getAuthority());
    }

    private static String baseUrl(int port) {
        return "http://127.0.0.1:" + port;
    }

    private void registerEvaluator() throws IOException {
        Path processor;
        try (var resource = getClass().getResourceAsStream("/evaluator-authorized-scope/scoped-reads.wat")) {
            assertThat(resource).isNotNull();
            processor = files.resolve("scoped-reads.wat");
            Files.copy(resource, processor);
        }
        var response = new EvaluatorClient(server.getBaseUrl(), null)
                .updateEvaluators(EvaluatorConfigs.llm("scoped-catalog", "tools/list", null, "filter", processor, null)
                        .toString());
        assertThat(response.statusCode())
                .as("Register evaluator: %s", response.body())
                .isEqualTo(200);
    }

    private void capture(HttpClient http, int port, String text) throws Exception {
        var body = MAPPER.createObjectNode();
        var messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", CONVERSATION);
        messages.addObject().put("role", "user").put("content", text);
        var request = HttpRequest.newBuilder(URI.create(baseUrl(port) + "/v1/chat/completions"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        assertThat(http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode())
                .isEqualTo(200);
    }

    private JsonNode list(HttpClient http, String baseUrl, String namespace) throws Exception {
        var body = MAPPER.createObjectNode()
                .put("jsonrpc", "2.0")
                .put("id", "scoped-list")
                .put("method", "tools/list");
        body.putObject("params").putObject("arguments").put("x-request-id", CONVERSATION);
        return AuditRequests.send(http, baseUrl, namespace, body, CONVERSATION);
    }

    private JsonNode assertList(HttpClient http, String baseUrl, String namespace, List<String> expectedTools)
            throws Exception {
        int calls = llmStub.getCallCount();
        JsonNode response = list(http, baseUrl, namespace);
        JsonNode tools = response.path("result").path("tools");
        assertThat(tools.findValuesAsText("name"))
                .as("Tool discovery response: %s", response)
                .containsExactlyInAnyOrderElementsOf(expectedTools);
        assertThat(llmStub.getCallCount()).isEqualTo(calls + 1);
        return tools;
    }

    private void assertDenied(JsonNode response) {
        JsonNode error = response.path("error");
        assertThat(List.of(error.path("code").asInt(), error.path("message").asText()))
                .as("JSON-RPC denial: %s", response)
                .containsExactly(-32001, "namespace access denied");
    }
}
