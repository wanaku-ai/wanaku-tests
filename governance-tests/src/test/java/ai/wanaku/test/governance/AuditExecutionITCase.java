package ai.wanaku.test.governance;

import java.net.http.HttpClient;
import java.util.HashSet;
import java.util.Map;
import ai.wanaku.test.client.ActionPolicyClient;
import ai.wanaku.test.client.AuditClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(120)
class AuditExecutionITCase extends GovernanceTestBase {
    private static final String NAMESPACE = "audit-execution";
    private static final String PRIVATE_VALUE = "synthetic-private-execution-value";

    @Test
    void isolatesForwardedExecutionsWithMissingAndRepeatedClientIds() throws Exception {
        startGovernedServer(
                GovernancePolicies.policy(GovernancePolicies.allowTool("allow-capture", CAPTURE_TOOL)),
                GovernancePolicies.enforce("allow"));
        try (HttpClient http = HttpClient.newHttpClient();
                AuditClient audit = new AuditClient(server.getBaseUrl(), null);
                ActionPolicyClient policies = new ActionPolicyClient(server.getBaseUrl())) {
            registerCaptureForward(NAMESPACE);
            connect(NAMESPACE);
            String forwardId = "capture-fwd-" + NAMESPACE;

            ObjectNode body = AuditRequests.tool("reused-jsonrpc-id", CAPTURE_TOOL, PRIVATE_VALUE);
            body.withObject("/params/arguments").put("x-request-id", "shared-conversation");
            var executionIds = new HashSet<String>();
            for (String inboundId : new String[] {null, null, "reused-header", "reused-header"}) {
                assertThat(AuditRequests.send(http, server.getMcpBaseUrl(), NAMESPACE, body, inboundId)
                                .has("result"))
                        .isTrue();
                JsonNode routes = audit.listEvents(Map.of("namespace", NAMESPACE, "category", "routing"))
                        .path("events");
                assertThat(routes).hasSize(executionIds.size() + 1);
                JsonNode route = routes.get(0);
                String executionId = route.path("correlation_id").asText();
                assertThat(executionIds.add(executionId))
                        .as("Unique execution ID %s", executionId)
                        .isTrue();
                assertThat(route.path("reason_code").asText()).isEqualTo("dispatch_succeeded");
                assertThat(route.path("decision").asText()).isEqualTo("observed");
                assertThat(route.path("upstream_id").asText()).isEqualTo(forwardId);
                assertThat(route.path("attributes").path("destination_kind").asText())
                        .isEqualTo("mcp_forward");
                assertThat(route.path("duration_ms").asLong(-1)).isNotNegative();
                assertThat(route.hasNonNull("payload")).isFalse();
                assertThat(route.toString()).doesNotContain(PRIVATE_VALUE, captureServer.getMcpUrl());

                JsonNode timeline =
                        audit.listEvents(Map.of("correlation_id", executionId)).path("events");
                assertThat(timeline).hasSize(3);
                assertThat(timeline.get(0)).isEqualTo(route);
                JsonNode evaluator = timeline.get(1);
                assertThat(evaluator.path("filter").asText()).isEqualTo("wanaku_evaluator");
                JsonNode policy = timeline.get(2);
                assertThat(policy.path("filter").asText()).isEqualTo("wanaku_action_policy");
                assertThat(policy.path("attributes").path("policy_decision").asText())
                        .isEqualTo("explicit_allow");
                assertThat(policy.path("attributes")
                                .path("matched_rules")
                                .get(0)
                                .path("rule_id")
                                .asText())
                        .isEqualTo("allow-capture");
                assertThat(policy.path("conversation_id").asText()).isEqualTo("shared-conversation");
                assertThat(route.path("sequence").asLong())
                        .isGreaterThan(evaluator.path("sequence").asLong());
                assertThat(evaluator.path("sequence").asLong())
                        .isGreaterThan(policy.path("sequence").asLong());
                for (JsonNode step : timeline) {
                    assertExecutionIdentity(step, executionId, inboundId);
                    assertThat(step.path("namespace").asText()).isEqualTo(NAMESPACE);
                    assertThat(step.path("operation").asText()).isEqualTo("tools/call");
                    assertThat(step.path("target").asText()).isEqualTo(CAPTURE_TOOL);
                }
            }
            assertThat(audit.listEvents(Map.of("correlation_id", "reused-header"))
                            .path("events"))
                    .isEmpty();

            ObjectNode deny = GovernancePolicies.denyTool("stop-before-dispatch", CAPTURE_TOOL, "Test denial.");
            deny.put("reason_code", "audit_execution_denied");
            assertThat(policies.updatePolicy(MAPPER.readTree(GovernancePolicies.policy(deny)))
                            .statusCode())
                    .isEqualTo(200);
            JsonNode denied = AuditRequests.send(http, server.getMcpBaseUrl(), NAMESPACE, body, "denied-execution");
            assertThat(denied.path("error").path("code").asInt()).isEqualTo(-32003);
            JsonNode policy = AuditRequests.event(audit, "denied-execution", "wanaku_action_policy");
            String deniedExecutionId = policy.path("correlation_id").asText();
            assertExecutionIdentity(policy, deniedExecutionId, "denied-execution");
            assertThat(policy.path("attributes").path("matched_rules"))
                    .containsExactly(MAPPER.createObjectNode()
                            .put("rule_id", "stop-before-dispatch")
                            .put("reason_code", "audit_execution_denied"));
            assertThat(audit.listEvents(Map.of("correlation_id", deniedExecutionId))
                            .path("events"))
                    .containsExactly(policy);
            assertThat(captureCounts().toolCalls()).isEqualTo(4);

            ObjectNode failingCall = AuditRequests.tool("application-error", "capture_error_tool", PRIVATE_VALUE);
            failingCall.withObject("/params/arguments").removeAll();
            JsonNode failure =
                    AuditRequests.send(http, server.getMcpBaseUrl(), NAMESPACE, failingCall, "upstream-error");
            assertThat(failure.path("result").path("isError").asBoolean()).isTrue();
            JsonNode failedRoute = audit.listEvents(Map.of("namespace", NAMESPACE, "category", "routing"))
                    .path("events")
                    .get(0);
            assertExecutionIdentity(
                    failedRoute, failedRoute.path("correlation_id").asText(), "upstream-error");
            assertThat(failedRoute.path("reason_code").asText()).isEqualTo("upstream_failure");
            assertThat(failedRoute.path("decision").asText()).isEqualTo("error");
            assertThat(failedRoute.path("upstream_id").asText()).isEqualTo(forwardId);
            assertThat(failedRoute.path("attributes").path("error_category").asText())
                    .isEqualTo("application_error");
            assertThat(failedRoute.hasNonNull("payload")).isFalse();
            assertThat(failedRoute.toString()).doesNotContain("capture tool execution failed");
            assertThat(captureCounts().toolCalls()).isEqualTo(5);
        }
    }

    @Test
    void rejectsInvalidForwardedArgumentsBeforeDispatch() throws Exception {
        startGovernedServer(GovernancePolicies.policy(), GovernancePolicies.enforce("allow"));
        try (HttpClient http = HttpClient.newHttpClient();
                AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            registerCaptureForward(NAMESPACE);
            connect(NAMESPACE);

            ObjectNode body = AuditRequests.tool("invalid-payload", CAPTURE_TOOL, PRIVATE_VALUE);
            body.withObject("/params/arguments").putObject("payload").put("private", PRIVATE_VALUE);
            JsonNode rejected =
                    AuditRequests.send(http, server.getMcpBaseUrl(), NAMESPACE, body, "invalid-payload-request");
            assertThat(rejected.has("result")).isFalse();
            assertThat(rejected.path("error").path("code").asInt()).isEqualTo(-32602);
            assertThat(rejected.path("error").path("message").asText()).contains("registered input schema");
            assertThat(rejected.toString()).doesNotContain(PRIVATE_VALUE);
            assertThat(captureCounts().toolCalls()).isZero();

            JsonNode route = onlyRejectedRoute(audit, "invalid-payload-request");
            assertThat(route.path("target").asText()).isEqualTo(CAPTURE_TOOL);
            assertThat(route.path("upstream_id").asText()).isEqualTo("capture-fwd-" + NAMESPACE);
            assertThat(route.path("attributes").path("destination_kind").asText())
                    .isEqualTo("mcp_forward");
            assertThat(route.path("attributes").path("error_category").asText()).isEqualTo("invalid_arguments");
            assertThat(route.toString()).doesNotContain(PRIVATE_VALUE, captureServer.getMcpUrl());

            ObjectNode valid = AuditRequests.tool("valid-payload", CAPTURE_TOOL, "recovery");
            JsonNode recovered =
                    AuditRequests.send(http, server.getMcpBaseUrl(), NAMESPACE, valid, "valid-payload-request");
            assertThat(recovered.has("error")).isFalse();
            assertThat(recovered.at("/result/content/0/text").asText()).contains("payload=recovery");
            assertThat(captureCounts().toolCalls()).isEqualTo(1);
        }
    }

    @ParameterizedTest
    @CsvSource({
        "resources/read, uri, capture://resource/" + PRIVATE_VALUE + "?token=" + PRIVATE_VALUE,
        "prompts/get, name, unknown-prompt"
    })
    void rejectsUnknownTargetWithoutAuditingPrivateValues(String operation, String parameter, String value)
            throws Exception {
        startGovernedServer(GovernancePolicies.policy(), GovernancePolicies.enforce("allow"));
        try (HttpClient http = HttpClient.newHttpClient();
                AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            registerCaptureForward(NAMESPACE);
            connect(NAMESPACE);
            ObjectNode body = MAPPER.createObjectNode()
                    .put("jsonrpc", "2.0")
                    .put("id", "missing-target")
                    .put("method", operation);
            ObjectNode params = body.putObject("params").put(parameter, value);
            if ("prompts/get".equals(operation)) {
                params.putObject("arguments").put("topic", PRIVATE_VALUE);
            }
            JsonNode response = AuditRequests.send(http, server.getMcpBaseUrl(), NAMESPACE, body, "unknown-target");
            assertThat(response.path("error").path("data").path("kind").asText())
                    .isEqualTo("not_found");

            JsonNode route = onlyRejectedRoute(audit, "unknown-target");
            String executionId = route.path("correlation_id").asText();
            assertThat(route.path("operation").asText()).isEqualTo(operation);
            assertThat(route.path("attributes").path("destination_kind").asText())
                    .isEqualTo("unresolved");
            assertThat(route.path("attributes").path("error_category").asText()).isEqualTo("target_not_found");
            if ("prompts/get".equals(operation)) {
                assertThat(route.path("target").asText()).isEqualTo(value);
            } else {
                assertThat(route.hasNonNull("target")).isFalse();
            }
            assertThat(route.hasNonNull("upstream_id")).isFalse();
            JsonNode timeline =
                    audit.listEvents(Map.of("correlation_id", executionId)).path("events");
            assertThat(timeline.get(0)).isEqualTo(route);
            assertThat(timeline.toString()).doesNotContain(PRIVATE_VALUE);
            var counts = captureCounts();
            assertThat(counts.resourceReads()).isZero();
            assertThat(counts.promptGets()).isZero();
        }
    }

    private static JsonNode onlyRejectedRoute(AuditClient audit, String inboundId) {
        JsonNode routes = audit.listEvents(Map.of("namespace", NAMESPACE, "category", "routing"))
                .path("events");
        assertThat(routes).hasSize(1);
        JsonNode route = routes.get(0);
        assertExecutionIdentity(route, route.path("correlation_id").asText(), inboundId);
        assertThat(route.path("decision").asText()).isEqualTo("error");
        assertThat(route.path("reason_code").asText()).isEqualTo("routing_rejected");
        assertThat(route.hasNonNull("payload")).isFalse();
        return route;
    }

    private static void assertExecutionIdentity(JsonNode event, String executionId, String inboundId) {
        assertThat(executionId).isNotBlank().isNotEqualTo(inboundId);
        assertThat(event.path("attributes").path("execution_correlated").asBoolean())
                .isTrue();
        assertThat(event.path("correlation_id").asText()).isEqualTo(executionId);
        assertThat(event.path("stream_id").asText()).isEqualTo(executionId);
        assertThat(event.path("request_id").asText()).isEqualTo(inboundId == null ? executionId : inboundId);
    }
}
