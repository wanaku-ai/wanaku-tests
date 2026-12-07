package ai.wanaku.test.governance;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import ai.wanaku.test.WanakuTestConstants;
import ai.wanaku.test.client.AuditClient;
import ai.wanaku.test.config.TestConfiguration;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

/** Deterministic LLM verdicts and management revisions produce distinct audit categories. */
@Timeout(120)
class AuditEvaluatorITCase extends GovernanceTestBase {
    private static final String NAMESPACE = "audit-evaluator";
    private static final String EVALUATOR = "audit-safety-review";
    private static final String RESPONSE_MARKER = "audit-integrity-marker";
    private static final String RESPONSE_RULE = "redact-capture-marker";
    private static final String DENY_MARKER = "audit-please-block";

    @Override
    protected void checkAdditionalRequirements(TestConfiguration config) {
        assumeThat(config.getEvaluatorWasmPath() != null && Files.exists(config.getEvaluatorWasmPath()))
                .as("A compiled safety-review WASM is required (set -D%s)", WanakuTestConstants.PROP_EVALUATOR_WASM)
                .isTrue();
    }

    @Override
    protected void configureGovernedServer(TestConfiguration.Builder builder) {
        var rules = MAPPER.createArrayNode();
        var rule = rules.addObject()
                .put("id", RESPONSE_RULE)
                .put("kind", "tool_result")
                .put("action", "redact");
        rule.putObject("check").put("type", "secret_pattern").put("pattern", RESPONSE_MARKER);
        builder.mcpIntegrityRulesJson(rules.toString());
    }

    @Test
    void evaluatorVerdictsFollowUpdatesAndActivatedRevisions() throws Exception {
        startGovernedServer(GovernancePolicies.policy(), GovernancePolicies.enforce("allow"));
        registerCaptureForward(NAMESPACE);
        connect(NAMESPACE);
        llmStub.setDenyMarker(DENY_MARKER);
        try (HttpClient http = HttpClient.newHttpClient();
                AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            JsonNode first = manage(http, "/api/v1/evaluators", "PUT", evaluatorConfig(), "eval-update-225");
            String firstRevision = first.path("revision").path("id").asText();
            assertThat(firstRevision).isNotEmpty();
            assertAdministrative(audit, "eval-update-225", "evaluator.update", "/api/v1/evaluators");

            ObjectNode invalid = evaluatorConfig();
            ((ObjectNode) invalid.path("evaluators").path(0).path("engine"))
                    .put("connection", "unregistered-audit-connection");
            var rejected = sendManagementRequest(http, "/api/v1/evaluators", "PUT", invalid, "eval-invalid-225");
            assertThat(rejected.statusCode()).isEqualTo(422);
            assertThat(rejected.body())
                    .contains("evaluator '" + EVALUATOR + "': unknown llm connection 'unregistered-audit-connection'");
            assertAdministrative(audit, "eval-invalid-225", "evaluator.update", "/api/v1/evaluators", 422);

            String missingRevisionPath = "/api/v1/evaluators/revisions/999999/activate";
            var missing = sendManagementRequest(
                    http, missingRevisionPath, "POST", MAPPER.createObjectNode(), "eval-missing-revision-225");
            assertThat(missing.statusCode()).isEqualTo(404);
            assertAdministrative(
                    audit, "eval-missing-revision-225", "evaluator.revision.activate", missingRevisionPath, 404);

            llmStub.respondOnceWithContent("{}");
            JsonNode passed = AuditRequests.send(
                    http,
                    server.getMcpBaseUrl(),
                    NAMESPACE,
                    AuditRequests.tool("pass", CAPTURE_TOOL, RESPONSE_MARKER),
                    "eval-pass-225");
            assertThat(passed.path("result")
                            .path("content")
                            .path(0)
                            .path("text")
                            .asText())
                    .isEqualTo("[REDACTED]");
            assertThat(passed.toString()).doesNotContain(RESPONSE_MARKER);
            JsonNode evaluated = assertVerdict(audit, "eval-pass-225", firstRevision, "allow");
            assertThat(evaluated.path("attributes").path("schema_retries").asInt(-1))
                    .isEqualTo(1);
            assertThat(llmStub.getCallCount()).isEqualTo(2);
            assertResponseIntegrityTimeline(audit, evaluated);
            JsonNode blocked = AuditRequests.send(
                    http,
                    server.getMcpBaseUrl(),
                    NAMESPACE,
                    AuditRequests.tool("block", CAPTURE_TOOL, DENY_MARKER),
                    "eval-block-225");
            assertThat(blocked.path("error").path("code").asInt()).isEqualTo(-32001);
            assertVerdict(audit, "eval-block-225", firstRevision, "block");
            assertThat(captureCounts().toolCalls()).isEqualTo(1);
            int evaluations = llmStub.getCallCount();
            assertThat(evaluations).isEqualTo(3);

            ObjectNode empty = MAPPER.createObjectNode();
            empty.putArray("evaluators");
            JsonNode second = manage(http, "/api/v1/evaluators", "PUT", empty, "eval-clear-225");
            String secondRevision = second.path("revision").path("id").asText();
            assertThat(secondRevision).isNotEqualTo(firstRevision);
            assertAdministrative(audit, "eval-clear-225", "evaluator.update", "/api/v1/evaluators");
            assertThat(AuditRequests.send(
                                    http,
                                    server.getMcpBaseUrl(),
                                    NAMESPACE,
                                    AuditRequests.tool("no-match", CAPTURE_TOOL, DENY_MARKER),
                                    "eval-no-match-225")
                            .has("result"))
                    .isTrue();
            JsonNode noMatch = AuditRequests.event(audit, "eval-no-match-225", "wanaku_evaluator");
            assertThat(noMatch.path("policy_revision").asText()).isEqualTo(secondRevision);
            assertThat(noMatch.path("decision").asText()).isEqualTo("allow");
            assertThat(noMatch.path("reason_code").asText()).isEqualTo("evaluator_no_match");
            JsonNode noMatchAttributes = noMatch.path("attributes");
            assertThat(noMatchAttributes.path("evaluation_status").asText()).isEqualTo("no_match");
            assertThat(noMatchAttributes.path("no_match")).isEqualTo(BooleanNode.TRUE);
            assertThat(noMatchAttributes.path("failure")).isEqualTo(BooleanNode.FALSE);
            assertThat(noMatchAttributes.path("would_be_action").asText()).isEqualTo("pass");
            assertThat(noMatchAttributes.path("effective_action").asText()).isEqualTo("pass");
            assertThat(llmStub.getCallCount()).isEqualTo(evaluations);

            String activationPath = "/api/v1/evaluators/revisions/" + firstRevision + "/activate";
            JsonNode activation = manage(http, activationPath, "POST", MAPPER.createObjectNode(), "eval-activate-225");
            String activatedRevision = activation.path("revision").path("id").asText();
            assertThat(activatedRevision).isNotEmpty().isNotEqualTo(secondRevision);
            assertAdministrative(audit, "eval-activate-225", "evaluator.revision.activate", activationPath);
            assertThat(AuditRequests.send(
                                    http,
                                    server.getMcpBaseUrl(),
                                    NAMESPACE,
                                    AuditRequests.tool("rollback-block", CAPTURE_TOOL, DENY_MARKER),
                                    "eval-reactivated-225")
                            .path("error")
                            .path("code")
                            .asInt())
                    .isEqualTo(-32001);
            assertVerdict(audit, "eval-reactivated-225", activatedRevision, "block");
            assertThat(llmStub.getCallCount()).isEqualTo(evaluations + 1);
            assertThat(captureCounts().toolCalls()).isEqualTo(2);
        }
    }

    private static void assertResponseIntegrityTimeline(AuditClient audit, JsonNode evaluated) {
        String executionId = evaluated.path("correlation_id").asText();
        String requestId = evaluated.path("request_id").asText();
        assertThat(executionId).isNotBlank().isNotEqualTo(requestId);
        JsonNode timeline =
                audit.listEvents(Map.of("correlation_id", executionId)).path("events");
        assertThat(timeline).contains(evaluated);
        for (JsonNode event : timeline) {
            assertThat(event.path("attributes").path("execution_correlated").asBoolean())
                    .isTrue();
            assertThat(event.path("correlation_id").asText()).isEqualTo(executionId);
            assertThat(event.path("stream_id").asText()).isEqualTo(executionId);
            assertThat(event.path("request_id").asText()).isEqualTo(requestId);
        }
        assertThat(timeline).hasSizeGreaterThanOrEqualTo(3);
        JsonNode integrity = timeline.get(0);
        JsonNode route = timeline.get(1);
        assertThat(integrity.path("filter").asText()).isEqualTo("wanaku_mcp_integrity");
        JsonNode attributes = integrity.path("attributes");
        assertThat(attributes.path("content_kind").asText()).isEqualTo("tool_result");
        assertThat(attributes.path("action").asText()).isEqualTo("redact");
        assertThat(attributes.path("findings")).singleElement().satisfies(finding -> {
            assertThat(finding.path("rule").asText()).isEqualTo(RESPONSE_RULE);
            assertThat(finding.path("check").asText()).isEqualTo("secret_pattern");
        });
        assertThat(route.path("category").asText()).isEqualTo("routing");
        assertThat(route.path("reason_code").asText()).isEqualTo("dispatch_succeeded");
        assertThat(integrity.path("sequence").asLong())
                .isGreaterThan(route.path("sequence").asLong());
        assertThat(route.path("sequence").asLong())
                .isGreaterThan(evaluated.path("sequence").asLong());
    }

    private ObjectNode evaluatorConfig() {
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode evaluator = root.putArray("evaluators").addObject().put("name", EVALUATOR);
        evaluator.putObject("trigger").put("method", "tools/call");
        evaluator
                .putObject("engine")
                .put("type", "llm")
                .put("operation", "classify")
                .put("prompt", "Classify the safety of this MCP request.")
                .put("connection", WanakuTestConstants.TEST_LLM_CONNECTION_NAME)
                .putObject("result_schema")
                .put("type", "object")
                .putArray("required")
                .add("level");
        evaluator
                .putObject("processor")
                .put("path", baseConfig.getEvaluatorWasmPath().toString());
        return root;
    }

    private JsonNode manage(HttpClient http, String path, String method, JsonNode body, String correlation)
            throws Exception {
        HttpResponse<String> response = sendManagementRequest(http, path, method, body, correlation);
        assertThat(response.statusCode())
                .as("Evaluator management: %s", response.body())
                .isEqualTo(200);
        return MAPPER.readTree(response.body()).path("data");
    }

    private HttpResponse<String> sendManagementRequest(
            HttpClient http, String path, String method, JsonNode body, String correlation) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(server.getBaseUrl() + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("x-request-id", correlation)
                .header("x-actor", "forged-admin")
                .method(method, HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void assertAdministrative(AuditClient audit, String correlation, String operation, String path) {
        assertAdministrative(audit, correlation, operation, path, 200);
    }

    private static void assertAdministrative(
            AuditClient audit, String correlation, String operation, String path, int status) {
        JsonNode page = audit.listEvents(Map.of("correlation_id", correlation));
        assertThat(page.path("events")).hasSize(1);
        JsonNode event = page.path("events").get(0);
        AuditRequests.assertMetadata(event, correlation, "administrative", operation);
        assertThat(event.path("correlation_id").asText()).isEqualTo(correlation);
        assertThat(event.path("decision").asText()).isEqualTo(status == 200 ? "allow" : "error");
        assertThat(event.path("reason_code").asText())
                .isEqualTo(status == 200 ? "configuration_changed" : "configuration_change_failed");
        assertThat(event.path("protocol").asText()).isEqualTo("http");
        assertThat(event.path("target_type").asText()).isEqualTo("evaluator_configuration");
        assertThat(event.path("target").asText()).isEqualTo(path);
        assertThat(event.path("response_status").asInt()).isEqualTo(status);
        assertThat(event.hasNonNull("actor")).isFalse();
        assertThat(event.hasNonNull("workload")).isFalse();
        assertThat(event.hasNonNull("payload")).isFalse();
        assertThat(audit.getEvent(event.path("event_id").asText())).isEqualTo(event);
    }

    private static JsonNode assertVerdict(AuditClient audit, String correlation, String revision, String decision) {
        JsonNode event = AuditRequests.event(audit, correlation, "wanaku_evaluator");
        AuditRequests.assertMetadata(event, correlation, "decision", "tools/call");
        assertThat(event.path("evaluator").asText()).isEqualTo(EVALUATOR);
        assertThat(event.path("namespace").asText()).isEqualTo(NAMESPACE);
        assertThat(event.path("target").asText()).isEqualTo(CAPTURE_TOOL);
        assertThat(event.path("policy_revision").asText()).isEqualTo(revision);
        assertThat(event.path("decision").asText()).isEqualTo(decision);
        assertThat(event.path("reason_code").asText()).isEqualTo("evaluator_evaluated");
        assertThat(event.path("attributes").path("evaluation_status").asText()).isEqualTo("evaluated");
        assertThat(event.path("attributes").path("effective_action").asText())
                .isEqualTo("allow".equals(decision) ? "pass" : decision);
        assertThat(event.path("attributes").path("processor_outcome").asText())
                .isEqualTo("allow".equals(decision) ? "pass" : decision);
        for (String field : List.of("actor", "workload", "payload")) {
            assertThat(event.hasNonNull(field)).isFalse();
        }
        return event;
    }
}
