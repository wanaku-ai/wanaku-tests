package ai.wanaku.test.governance;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import ai.wanaku.test.client.EvaluatorClient;
import ai.wanaku.test.config.TestConfiguration;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

@Timeout(120)
class PatronusUnavailableITCase extends GovernanceTestBase {
    private static final String BINARY = System.getenv("WANAKU_NO_PATRONUS_BINARY");
    private static final String API = "/api/v1/evaluators";
    private static final String MODEL = "wolf-defender";
    private String startupConfig;

    @TempDir
    Path directory;

    @Override
    protected void checkAdditionalRequirements(TestConfiguration config) {
        if (BINARY == null) {
            LOG.warn("Set WANAKU_NO_PATRONUS_BINARY to test a server built without Patronus");
        }
        assumeThat(BINARY).isNotBlank();
        assertThat(Path.of(BINARY)).isExecutable();
    }

    @Override
    protected void configureGovernedServer(TestConfiguration.Builder builder) {
        builder.serverBinaryPath(Path.of(BINARY)).extraWanakuConfig(startupConfig);
    }

    private ObjectNode configuration() throws Exception {
        Path processor = directory.resolve("classification.wat");
        try (var fixture = getClass().getResourceAsStream("/patronus/classification.wat")) {
            Files.copy(fixture, processor);
        }
        ObjectNode config = MAPPER.createObjectNode();
        var definition = config.putArray("evaluators").addObject().put("name", MODEL);
        definition.putObject("trigger").put("method", "tools/call").put("namespace", MODEL);
        definition
                .putObject("engine")
                .put("type", "patronus")
                .put("model", MODEL)
                .put("model_dir", directory.toString());
        definition.putObject("processor").put("path", processor.toString());
        return config;
    }

    @Test
    void rejectsPatronusWithoutCreatingARevision() throws Exception {
        startGovernedServer(
                GovernancePolicies.policy(), GovernancePolicies.posture("enforce", "allow", "deny", "basic", null));
        var evaluators = new EvaluatorClient(server.getBaseUrl(), null);
        var history = evaluators.listRevisions();
        try (var http = HttpClient.newHttpClient()) {
            var response = request(http, "PUT", "", configuration().toString());
            assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
            assertThat(response.body()).contains("does not include Patronus support");
        }
        assertThat(evaluators.listRevisions()).isEqualTo(history);
    }

    @Test
    void omitsPatronusManagementRoutes() throws Exception {
        startGovernedServer(
                GovernancePolicies.policy(), GovernancePolicies.posture("enforce", "allow", "deny", "basic", null));
        try (var http = HttpClient.newHttpClient()) {
            assertThat(request(http, "GET", "", null).statusCode()).isEqualTo(200);
            assertThat(request(http, "GET", "/patronus/downloads", null).statusCode())
                    .isEqualTo(404);
            assertThat(request(http, "PUT", "/patronus/downloads", "{\"enabled\":false}")
                            .statusCode())
                    .isEqualTo(404);
            assertThat(request(http, "POST", "/patronus/models/wolf-defender/install", null)
                            .statusCode())
                    .isEqualTo(404);
        }
    }

    @Test
    void deniesCallsWhenStartupConfigurationRequiresPatronus() throws Exception {
        startupConfig = "evaluator_startup_failure: deny\nevaluators: "
                + configuration().path("evaluators");
        startGovernedServer(
                GovernancePolicies.policy(), GovernancePolicies.posture("enforce", "allow", "deny", "basic", null));
        registerCaptureForward(MODEL);
        connect(MODEL);
        var status = new EvaluatorClient(server.getBaseUrl(), null).status(MODEL);
        assertThat(status.path("state").asText()).isEqualTo("invalid");
        try (var http = HttpClient.newHttpClient()) {
            var result = AuditRequests.send(
                    http,
                    server.getMcpBaseUrl(),
                    MODEL,
                    AuditRequests.tool("missing-engine", CAPTURE_TOOL, "benign"),
                    "missing-engine");
            assertThat(result.at("/error/code").asInt()).isEqualTo(-32001);
            assertThat(result.at("/error/message").asText())
                    .isEqualTo("evaluator: " + status.path("reason_code").asText());
            assertThat(captureCounts().toolCalls()).isZero();
        }
    }

    private HttpResponse<String> request(HttpClient http, String method, String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(server.getBaseUrl() + API + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .method(
                        method,
                        body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
