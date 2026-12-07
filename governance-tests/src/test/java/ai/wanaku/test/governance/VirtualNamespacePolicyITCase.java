package ai.wanaku.test.governance;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.awaitility.Awaitility;
import ai.wanaku.test.client.AuditClient;
import ai.wanaku.test.client.McpTestClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;

/** Virtual requests evaluate action policy in both the owner and virtual namespaces. */
@Timeout(120)
class VirtualNamespacePolicyITCase extends GovernanceTestBase {
    private static final String OWNER = "virtual-policy-owner";
    private static final String VIRTUAL = "virtual-policy-view";

    @Test
    @DisplayName("Virtual tool and prompt actions evaluate policies in both request and owner namespaces")
    void shouldEvaluateVirtualAndConcretePolicyScopes() throws Exception {
        ObjectNode governance = (ObjectNode) MAPPER.readTree(GovernancePolicies.enforce("deny"));
        ObjectNode namespaces = governance.putObject("namespaces");
        namespaces.putObject(OWNER).put("no_match", "allow");
        namespaces.putObject(VIRTUAL).put("no_match", "allow");
        startGovernedServer(
                """
                {"rules":[
                  {"id":"allow-virtual","effect":"allow","selectors":{"namespace":"%s"}},
                  {"id":"allow-owner","effect":"allow","selectors":{"namespace":"%s"}}
                ]}
                """
                        .formatted(VIRTUAL, OWNER),
                governance.toString());
        registerCaptureForward(OWNER);

        try (HttpClient http = HttpClient.newHttpClient();
                AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            createVirtualNamespace(http);

            McpTestClient virtualClient = connect("virtual-ns/" + VIRTUAL);
            // Forward catalog discovery is asynchronous; wait for the prompt before invocation.
            Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> virtualClient
                    .when()
                    .promptsList(page -> assertThat(page.prompts())
                            .anyMatch(prompt -> (OWNER + "/" + CAPTURE_PROMPT).equals(prompt.name())))
                    .thenAssertResults());

            CaptureCounts before = captureCounts();
            JsonNode tool = AuditRequests.send(
                    http,
                    server.getMcpBaseUrl(),
                    "virtual-ns/" + VIRTUAL,
                    AuditRequests.tool("virtual-policy-tool", OWNER + "/" + CAPTURE_TOOL, "scope-evidence"),
                    "virtual-policy-tool-request");
            assertThat(tool.has("error")).as(tool.toString()).isFalse();
            assertThat(tool.has("result")).isTrue();
            assertThat(tool.path("result").path("isError").asBoolean()).isFalse();
            assertBothRulesRecorded(audit, "virtual-policy-tool-request", "tools/call");

            ObjectNode prompt = MAPPER.createObjectNode()
                    .put("jsonrpc", "2.0")
                    .put("id", "virtual-policy-prompt")
                    .put("method", "prompts/get");
            prompt.putObject("params")
                    .put("name", OWNER + "/" + CAPTURE_PROMPT)
                    .putObject("arguments")
                    .put("topic", "scope-evidence");
            JsonNode rendered = AuditRequests.send(
                    http, server.getMcpBaseUrl(), "virtual-ns/" + VIRTUAL, prompt, "virtual-policy-prompt-request");
            assertThat(rendered.has("error")).as(rendered.toString()).isFalse();
            assertThat(rendered.has("result")).isTrue();
            assertBothRulesRecorded(audit, "virtual-policy-prompt-request", "prompts/get");

            CaptureCounts after = captureCounts();
            assertThat(after.toolCalls()).isEqualTo(before.toolCalls() + 1);
            assertThat(after.promptGets()).isEqualTo(before.promptGets() + 1);
            assertThat(after.resourceReads()).isEqualTo(before.resourceReads());
        }
    }

    @Test
    @DisplayName("Virtual tool denial takes precedence over the concrete denial and both scopes are audited")
    void virtualDenialWinsAfterBothScopesMatch() throws Exception {
        String ownerReason = "concrete_scope_denial";
        String virtualReason = "virtual_scope_denial";
        String qualifiedTool = OWNER + "/" + CAPTURE_TOOL;
        ObjectNode ownerRule =
                GovernancePolicies.denyToolInNamespace("deny-owner", CAPTURE_TOOL, OWNER, "Concrete tool is blocked.");
        ownerRule.put("reason_code", ownerReason);
        ObjectNode virtualRule = GovernancePolicies.denyToolInNamespace(
                "deny-virtual", qualifiedTool, VIRTUAL, "Virtual tool is blocked.");
        virtualRule.put("reason_code", virtualReason);
        startGovernedServer(GovernancePolicies.policy(ownerRule, virtualRule), GovernancePolicies.enforce("allow"));
        registerCaptureForward(OWNER);

        try (HttpClient http = HttpClient.newHttpClient();
                AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            createVirtualNamespace(http);
            McpTestClient virtualClient = connect("virtual-ns/" + VIRTUAL);
            // Forward catalog discovery is asynchronous.
            Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> virtualClient
                    .when()
                    .toolsList(page -> assertThat(page.tools()).anyMatch(tool -> qualifiedTool.equals(tool.name())))
                    .thenAssertResults());

            CaptureCounts before = captureCounts();
            String correlation = "virtual-policy-two-denials";
            JsonNode response = AuditRequests.send(
                    http,
                    server.getMcpBaseUrl(),
                    "virtual-ns/" + VIRTUAL,
                    AuditRequests.tool("virtual-two-denials", qualifiedTool, "blocked"),
                    correlation);
            assertThat(response.has("result")).isFalse();
            assertThat(response.path("error").path("code").asInt()).isEqualTo(-32003);
            assertThat(response.path("error").path("data").path("reason_code").asText())
                    .isEqualTo(virtualReason);
            assertThat(captureCounts()).isEqualTo(before);

            var decisions = AuditRequests.eventsForRequest(audit, correlation).stream()
                    .filter(event ->
                            "wanaku_action_policy".equals(event.path("filter").asText()))
                    .toList();
            assertThat(decisions)
                    .extracting(event -> event.path("namespace").asText())
                    .containsExactlyInAnyOrder(OWNER, VIRTUAL);
            for (JsonNode event : decisions) {
                boolean virtual = VIRTUAL.equals(event.path("namespace").asText());
                String expectedRule = virtual ? "deny-virtual" : "deny-owner";
                String expectedReason = virtual ? virtualReason : ownerReason;
                AuditRequests.assertMetadata(event, correlation, "decision", "tools/call");
                assertThat(event.path("decision").asText()).isEqualTo("block");
                assertThat(event.path("reason_code").asText()).isEqualTo(expectedReason);
                JsonNode attributes = event.path("attributes");
                assertThat(attributes.path("virtual_namespace").asText()).isEqualTo(VIRTUAL);
                assertThat(attributes.path("concrete_namespace").asText()).isEqualTo(OWNER);
                assertThat(AuditRequests.textValues(attributes.path("matched_rule_ids")))
                        .containsExactly(expectedRule);
                assertThat(attributes.path("matched_rules"))
                        .isEqualTo(MAPPER.createArrayNode()
                                .add(MAPPER.createObjectNode()
                                        .put("rule_id", expectedRule)
                                        .put("reason_code", expectedReason)));
            }
        }
    }

    private void createVirtualNamespace(HttpClient http) throws Exception {
        HttpRequest definition = HttpRequest.newBuilder(URI.create(server.getBaseUrl() + "/api/v1/namespaces"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        MAPPER.writeValueAsString(Map.of("name", VIRTUAL, "members", List.of(OWNER)))))
                .build();
        HttpResponse<String> created = http.send(definition, HttpResponse.BodyHandlers.ofString());
        assertThat(created.statusCode()).as(created.body()).isBetween(200, 299);
    }

    private void assertBothRulesRecorded(AuditClient audit, String correlation, String operation) {
        Set<String> matchedRuleIds = new HashSet<>();
        var events = AuditRequests.eventsForRequest(audit, correlation);
        for (JsonNode event : events) {
            if ("wanaku_action_policy".equals(event.path("filter").asText())
                    && operation.equals(event.path("operation").asText())) {
                AuditRequests.assertMetadata(event, correlation, "decision", operation);
                assertThat(event.path("attributes").path("virtual_namespace").asText())
                        .as("Virtual request namespace in audit event %s", event)
                        .isEqualTo(VIRTUAL);
                assertThat(event.path("attributes").path("concrete_namespace").asText())
                        .as("Concrete owner namespace in audit event %s", event)
                        .isEqualTo(OWNER);
                matchedRuleIds.addAll(
                        AuditRequests.textValues(event.path("attributes").path("matched_rule_ids")));
            }
        }
        // Support one combined audit event or separate events for each evaluated scope.
        assertThat(matchedRuleIds)
                .as("Both namespace rules must be evaluated for %s: %s", correlation, events)
                .contains("allow-virtual", "allow-owner");
    }
}
