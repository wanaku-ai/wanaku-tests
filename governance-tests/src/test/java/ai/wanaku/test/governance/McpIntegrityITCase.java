package ai.wanaku.test.governance;

import java.net.http.HttpClient;
import ai.wanaku.test.client.AuditClient;
import ai.wanaku.test.config.TestConfiguration;
import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(120)
class McpIntegrityITCase extends GovernanceTestBase {
    private static final String NAMESPACE = "mcp-integrity";
    private static final String MARKER = "synthetic-integrity-token";

    @Override
    protected void configureGovernedServer(TestConfiguration.Builder builder) {
        var rules = MAPPER.createArrayNode();
        rules.addObject()
                .put("id", "redact-argument")
                .put("kind", "tool_arguments")
                .put("pointer", "/payload")
                .put("action", "redact")
                .putObject("check")
                .put("type", "secret_pattern")
                .put("pattern", MARKER);
        rules.addObject()
                .put("id", "redact-tool-error")
                .put("kind", "upstream_error")
                .put("pointer", "/content/0/text")
                .put("action", "redact")
                .putObject("check")
                .put("type", "field");
        builder.mcpIntegrityRulesJson(rules.toString());
    }

    @Test
    void redactsArgumentsBeforeDispatchAndPreservesToolErrorEnvelope() throws Exception {
        startGovernedServer(GovernancePolicies.policy(), GovernancePolicies.enforce("allow"));
        registerCaptureForward(NAMESPACE);
        connect(NAMESPACE);

        try (HttpClient http = HttpClient.newHttpClient();
                AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            JsonNode clean = AuditRequests.send(
                    http,
                    server.getMcpBaseUrl(),
                    NAMESPACE,
                    AuditRequests.tool("clean", CAPTURE_TOOL, "ordinary text"),
                    "integrity-clean");
            assertThat(clean.at("/result/content/0/text").asText()).contains("payload=ordinary text");

            JsonNode redacted = AuditRequests.send(
                    http,
                    server.getMcpBaseUrl(),
                    NAMESPACE,
                    AuditRequests.tool("redact", CAPTURE_TOOL, MARKER),
                    "integrity-redact");
            assertThat(redacted.at("/result/content/0/text").asText()).contains("payload=[REDACTED]");
            assertThat(redacted.toString()).doesNotContain(MARKER);

            var errorCall = AuditRequests.tool("tool-error", "capture_error_tool", "");
            errorCall.withObject("/params/arguments").removeAll();
            JsonNode failure =
                    AuditRequests.send(http, server.getMcpBaseUrl(), NAMESPACE, errorCall, "integrity-error");
            assertThat(failure.has("error")).isFalse();
            assertThat(failure.at("/result/isError").asBoolean()).isTrue();
            assertThat(failure.at("/result/content/0/type").asText()).isEqualTo("text");
            assertThat(failure.at("/result/content/0/text").asText()).isEqualTo("[REDACTED]");
            assertThat(captureCounts().toolCalls()).isEqualTo(3);

            String argumentExecution =
                    assertRedaction(audit, "integrity-redact", "tool_arguments", "redact-argument", MARKER);
            String errorExecution = assertRedaction(
                    audit, "integrity-error", "upstream_error", "redact-tool-error", "capture tool execution failed");
            assertThat(errorExecution).isNotEqualTo(argumentExecution);
        }
    }

    private static String assertRedaction(
            AuditClient audit, String requestId, String kind, String rule, String secret) {
        var events = AuditRequests.eventsForRequest(audit, requestId).stream()
                .filter(event ->
                        "wanaku_mcp_integrity".equals(event.path("filter").asText()))
                .filter(event ->
                        kind.equals(event.at("/attributes/content_kind").asText()))
                .toList();
        assertThat(events).hasSize(1);
        JsonNode event = events.getFirst();
        assertThat(event.path("namespace").asText()).isEqualTo(NAMESPACE);
        assertThat(event.at("/attributes/action").asText()).isEqualTo("redact");
        assertThat(event.at("/attributes/findings")).singleElement().satisfies(finding -> {
            assertThat(finding.path("rule").asText()).isEqualTo(rule);
            assertThat(finding.path("scanner").asText()).isEqualTo("wanaku.local.v1");
        });
        assertThat(event.toString()).doesNotContain(secret);
        String executionId = event.path("correlation_id").asText();
        assertThat(executionId).isNotBlank().isNotEqualTo(requestId);
        assertThat(event.path("stream_id").asText()).isEqualTo(executionId);
        return executionId;
    }
}
