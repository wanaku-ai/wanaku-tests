package ai.wanaku.test.governance;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import ai.wanaku.test.client.ActionPolicyClient;
import ai.wanaku.test.client.AuditClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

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
            assumeRoutingSupported(http);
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
                assertThat(evaluator.path("attributes").path("effective_action").asText())
                        .isEqualTo("pass");
                assertThat(evaluator.path("attributes").path("schema_retries").asInt(-1))
                        .isZero();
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
    void rejectsUnknownResourceWithoutRetainingItsUri() throws Exception {
        startGovernedServer(GovernancePolicies.policy(), GovernancePolicies.enforce("allow"));
        try (HttpClient http = HttpClient.newHttpClient();
                AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            assumeRoutingSupported(http);
            registerCaptureForward(NAMESPACE);
            connect(NAMESPACE);
            ObjectNode body = MAPPER.createObjectNode()
                    .put("jsonrpc", "2.0")
                    .put("id", "missing-resource")
                    .put("method", "resources/read");
            body.putObject("params").put("uri", "capture://resource/" + PRIVATE_VALUE + "?token=" + PRIVATE_VALUE);
            JsonNode response = AuditRequests.send(http, server.getMcpBaseUrl(), NAMESPACE, body, "unknown-resource");
            assertThat(response.path("error").path("data").path("kind").asText())
                    .isEqualTo("not_found");

            JsonNode routes = audit.listEvents(Map.of("namespace", NAMESPACE, "category", "routing"))
                    .path("events");
            assertThat(routes).hasSize(1);
            JsonNode route = routes.get(0);
            String executionId = route.path("correlation_id").asText();
            assertExecutionIdentity(route, executionId, "unknown-resource");
            assertThat(route.path("operation").asText()).isEqualTo("resources/read");
            assertThat(route.path("decision").asText()).isEqualTo("error");
            assertThat(route.path("reason_code").asText()).isEqualTo("routing_rejected");
            assertThat(route.path("attributes").path("destination_kind").asText())
                    .isEqualTo("unresolved");
            assertThat(route.path("attributes").path("error_category").asText()).isEqualTo("target_not_found");
            assertThat(route.hasNonNull("target")).isFalse();
            assertThat(route.hasNonNull("upstream_id")).isFalse();
            assertThat(route.hasNonNull("payload")).isFalse();
            JsonNode timeline =
                    audit.listEvents(Map.of("correlation_id", executionId)).path("events");
            assertThat(timeline.get(0)).isEqualTo(route);
            assertThat(timeline.toString()).doesNotContain(PRIVATE_VALUE);
            assertThat(captureCounts().resourceReads()).isZero();
        }
    }

    private void assumeRoutingSupported(HttpClient http) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(server.getBaseUrl() + "/api/v1/audit/events?category=routing"))
                .timeout(Duration.ofSeconds(10))
                .build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        // Servers built before wanaku#2354 reject this category.
        assumeThat(response.statusCode() == 400 && response.body().contains("invalid category: routing"))
                .as("Server supports routing audit evidence")
                .isFalse();
        assertThat(response.statusCode()).isEqualTo(200);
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
