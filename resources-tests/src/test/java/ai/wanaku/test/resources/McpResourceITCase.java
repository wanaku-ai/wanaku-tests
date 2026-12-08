package ai.wanaku.test.resources;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.quarkus.test.junit.QuarkusTest;
import ai.wanaku.test.client.RawMcpClient;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

/**
 * Tests for resource operations via MCP protocol using the mock MCP server.
 * The mock server exposes:
 * - config://policies/safety-limits (static JSON resource)
 * - logs://{server_id}/syslog (resource template)
 */
@QuarkusTest
class McpResourceITCase extends ResourceTestBase {

    private static final Logger LOG = LoggerFactory.getLogger(McpResourceITCase.class);

    @BeforeEach
    void checkInfrastructureAvailable() {
        assertThat(isServerRunning()).as("Router must be available").isTrue();
        assumeThat(isMockServerAvailable())
                .as("Mock MCP server must be available")
                .isTrue();
        assertThat(isMcpClientAvailable()).as("MCP client must be available").isTrue();
    }

    @DisplayName("List resources via MCP and verify safety-limits resource appears")
    @Test
    void shouldListResourcesViaMcp() {
        mcpClient
                .when()
                .resourcesList()
                .withAssert(page -> {
                    LOG.info("MCP resources: {}", page.resources());
                    assertThat(page.resources()).isNotEmpty();
                    assertThat(page.resources())
                            .filteredOn(resource -> "config://policies/safety-limits".equals(resource.uri()))
                            .singleElement()
                            .satisfies(
                                    resource -> assertThat(resource.mimeType()).isEqualTo("application/json"));
                    assertThat(page.resources())
                            .noneMatch(resource -> "logs://{server_id}/syslog".equals(resource.uri()));
                })
                .send()
                .thenAssertResults();
    }

    @DisplayName("Read safety-limits resource via MCP and verify JSON content")
    @Test
    void shouldReadStaticResourceViaMcp() {
        mcpClient
                .when()
                .resourcesRead("config://policies/safety-limits")
                .withAssert(response -> {
                    LOG.info("Resource read response: {}", response.contents());
                    assertThat(response.contents()).isNotEmpty();
                    String text = response.contents().get(0).asText().text();
                    assertThat(text).contains("max_db_replicas");
                    assertThat(text).contains("blocked_services");
                })
                .send()
                .thenAssertResults();
    }

    @DisplayName("List resource templates via MCP and verify syslog template appears")
    @Test
    void shouldListResourceTemplatesViaMcp() {
        mcpClient
                .when()
                .resourcesTemplatesList()
                .withAssert(page -> {
                    LOG.info("MCP resource templates: {}", page.templates());
                    assertThat(page.templates()).isNotEmpty();
                    assertThat(page.templates())
                            .filteredOn(template -> "logs://{server_id}/syslog".equals(template.uriTemplate()))
                            .singleElement();
                    assertThat(page.templates())
                            .noneMatch(template -> "config://policies/safety-limits".equals(template.uriTemplate()));
                })
                .send()
                .thenAssertResults();
    }

    @DisplayName("Read syslog resource template via MCP and verify server-specific content")
    @Test
    void shouldReadResourceTemplateViaMcp() {
        mcpClient
                .when()
                .resourcesRead("logs://web-01/syslog")
                .withAssert(response -> {
                    LOG.info("Syslog resource response: {}", response.contents());
                    assertThat(response.contents()).isNotEmpty();
                    String text = response.contents().get(0).asText().text();
                    assertThat(text).contains("web-01");
                    assertThat(text).contains("nginx");
                })
                .send()
                .thenAssertResults();
    }

    @Test
    @DisplayName("Resource template lookup rejects a URI with text after its literal suffix")
    void shouldRejectResourceTemplateNearMiss() throws Exception {
        try (RawMcpClient client = new RawMcpClient(getServerMcpBaseUrl() + "/default/mcp")) {
            client.initialize();
            var mapper = new ObjectMapper();
            var matchingResponse = client.send(
                    """
                    {"jsonrpc":"2.0","id":"template-match","method":"resources/read",
                     "params":{"uri":"logs://web-01/syslog"}}
                    """);
            assertThat(matchingResponse.statusCode()).isEqualTo(200);
            var matchingEnvelope = mapper.readTree(matchingResponse.body());
            assertThat(matchingEnvelope.path("id").asText()).isEqualTo("template-match");
            assertThat(matchingEnvelope.has("error")).isFalse();
            assertThat(matchingEnvelope.at("/result/contents/0/text").asText()).contains("web-01", "nginx");

            var response = client.send(
                    """
                    {"jsonrpc":"2.0","id":"template-miss","method":"resources/read",
                     "params":{"uri":"logs://web-01/syslog/extra"}}
                    """);
            assertThat(response.statusCode()).isEqualTo(200);
            var envelope = mapper.readTree(response.body());
            assertThat(envelope.path("id").asText()).isEqualTo("template-miss");
            assertThat(envelope.has("result")).isFalse();
            assertThat(envelope.at("/error/code").asInt()).isEqualTo(-32602);
            assertThat(envelope.at("/error/data/kind").asText()).isEqualTo("not_found");
        }
    }

    @Test
    @DisplayName("Resource template read reports an upstream failure as a JSON-RPC error")
    void shouldReportResourceReadFailure() throws Exception {
        try (RawMcpClient client = new RawMcpClient(getServerMcpBaseUrl() + "/default/mcp")) {
            client.initialize();
            var response = client.send(
                    """
                    {"jsonrpc":"2.0","id":"syslog-failed","method":"resources/read",
                     "params":{"uri":"logs://unavailable/syslog"}}
                    """);
            assertThat(response.statusCode()).isEqualTo(200);
            var envelope = new ObjectMapper().readTree(response.body());
            assertThat(envelope.path("id").asText()).isEqualTo("syslog-failed");
            assertThat(envelope.has("result")).isFalse();
            assertThat(envelope.at("/error/code").asInt()).isEqualTo(-32603);
            assertThat(envelope.at("/error/message").asText()).startsWith("forwarded resource read failed:");
        }
    }
}
