package ai.wanaku.test.a2a;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(180)
class A2aRequestValidationITCase extends A2aTestBase {
    @Test
    void shouldEnforceManagedRouteHttpMethods() throws Exception {
        registerAgent("default", startAgent("route-method-agent"));
        String url = proxyUrl("default");
        assertThat(request("GET", url, null).statusCode()).isEqualTo(405);
        assertThat(request("POST", url + "/.well-known/agent-card.json", Map.of())
                        .statusCode())
                .isEqualTo(405);
    }

    @Test
    void shouldPreserveNumericIdAndNormalizeInvalidIdOnRejection() throws Exception {
        registerAgent("default", startAgent("request-id-agent"));
        var envelope = mapper.createObjectNode()
                .put("jsonrpc", "2.0")
                .put("method", "tasks/get")
                .put("id", 42);
        envelope.putArray("params");
        JsonNode invalidParams = json(request("POST", proxyUrl("default"), envelope));
        assertThat(invalidParams.path("id")).isEqualTo(mapper.getNodeFactory().numberNode(42));
        assertThat(invalidParams.at("/error/code").asInt()).isEqualTo(-32602);

        envelope.put("id", true);
        JsonNode invalidId = json(request("POST", proxyUrl("default"), envelope));
        assertThat(invalidId.path("id").isNull()).isTrue();
        assertThat(invalidId.at("/error/code").asInt()).isEqualTo(-32600);
    }

    @Test
    void shouldRejectInvalidA2aV1ConfigurationBeforeForwarding() throws Exception {
        String upstream = startAgent("v1-configuration-agent");
        registerAgent("default", upstream);
        Map<String, Object> requestMessage =
                Map.of("messageId", "v1-message", "role", "ROLE_USER", "parts", List.of(Map.of("text", "hello")));
        Map<Object, Integer> invalidConfigurations = Map.of(
                false,
                -32602,
                Map.of("streaming", true),
                -32004,
                Map.of("streaming", true, "task_push_notification_config", Map.of()),
                -32003);

        for (var invalid : invalidConfigurations.entrySet()) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(proxyUrl("default")))
                    .timeout(config.getDefaultTimeout())
                    .header("Content-Type", "application/json")
                    .header("A2A-Version", "1.0")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(Map.of(
                            "jsonrpc",
                            "2.0",
                            "id",
                            "v1-config",
                            "method",
                            "SendMessage",
                            "params",
                            Map.of("message", requestMessage, "configuration", invalid.getKey())))))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            JsonNode body = json(response);
            assertThat(body.path("id").asText()).isEqualTo("v1-config");
            assertThat(body.at("/error/code").asInt())
                    .as("Configuration %s: %s", invalid.getKey(), body)
                    .isEqualTo(invalid.getValue());
        }
        String countsUrl = URI.create(upstream).resolve("/capture/counts").toString();
        HttpResponse<String> counts = request("GET", countsUrl, null);
        assertThat(counts.statusCode()).as(counts.body()).isEqualTo(200);
        assertThat(json(counts).path("requests").asInt(-1)).isZero();
    }

    @Test
    void shouldForwardMessageWithStreamingExplicitlyDisabled() throws Exception {
        registerAgent("default", startAgent("non-streaming-agent"));
        JsonNode response = rpc(
                "default",
                "message/send",
                Map.of(
                        "message", message("allowed-message").get("message"),
                        "stream", false,
                        "configuration", Map.of("streaming", false)));
        assertThat(response.at("/result/id").asText()).as(response.toString()).isEqualTo("fixture-task");
    }
}
