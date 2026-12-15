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
    private Path executable;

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
        builder.serverBinaryPath(executable == null ? Path.of(BINARY) : executable)
                .extraWanakuConfig(startupConfig);
    }

    private ObjectNode configuration(Path models) throws Exception {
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
                .put("model_dir", models.toString());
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
            var response = request(http, "PUT", API, configuration(directory).toString());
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
            assertThat(request(http, "GET", API, null).statusCode()).isEqualTo(200);
            assertThat(request(http, "GET", API + "/patronus/downloads", null).statusCode())
                    .isEqualTo(404);
            assertThat(request(http, "PUT", API + "/patronus/downloads", "{\"enabled\":false}")
                            .statusCode())
                    .isEqualTo(404);
            assertThat(request(http, "POST", API + "/patronus/models/wolf-defender/install", null)
                            .statusCode())
                    .isEqualTo(404);
        }
    }

    @Test
    void deniesCallsWhenStartupConfigurationRequiresPatronus() throws Exception {
        startupConfig = "evaluator_startup_failure: deny\nevaluators: "
                + configuration(wolfAssets()).path("evaluators");
        startGovernedServer(
                GovernancePolicies.policy(), GovernancePolicies.posture("enforce", "allow", "deny", "basic", null));
        assertDenied("startup evaluator configuration rejected");
    }

    private Path wolfAssets() {
        String models = System.getenv("PATRONUS_WOLF_DIR");
        assumeThat(models).as("Pinned Wolf model directory").isNotBlank();
        Path assets = Path.of(models);
        assertThat(assets.resolve("model.onnx")).isRegularFile();
        assertThat(assets.resolve("tokenizer.json")).isRegularFile();
        return assets;
    }

    @Test
    @Timeout(240)
    void rejectsPersistedPatronusRevisionAfterRestart() throws Exception {
        var config = configuration(wolfAssets());
        startupConfig = "evaluator_startup_failure: deny";
        // Switch only the executable between starts, keeping the same managed store and YAML.
        executable = Files.createSymbolicLink(
                directory.resolve("wanaku-server"),
                baseConfig.getServerBinaryPath().toAbsolutePath());
        startGovernedServer(
                GovernancePolicies.policy(), GovernancePolicies.posture("enforce", "allow", "deny", "basic", null));
        var evaluators = new EvaluatorClient(server.getBaseUrl(), null);
        var activation = evaluators.updateEvaluators(config.toString(), Duration.ofMinutes(2));
        assertThat(activation.statusCode())
                .as("Activation: %s", activation.body())
                .isEqualTo(200);
        assertThat(activation.body().at("/revision/id").asLong()).isPositive();
        var history = evaluators.listRevisions();

        server.stopPreservingState();
        Files.delete(executable);
        Files.createSymbolicLink(executable, Path.of(BINARY).toAbsolutePath());
        server.start("restart-without-patronus");
        assertDenied("persisted evaluator revision rejected on this host");
        assertThat(evaluators.listRevisions()).isEqualTo(history);
    }

    @Test
    void simulationReportsUnavailableEngine() throws Exception {
        startGovernedServer(
                GovernancePolicies.policy(), GovernancePolicies.posture("enforce", "allow", "deny", "basic", null));
        var body = MAPPER.createObjectNode();
        body.putObject("candidate")
                .put("base_evaluator_revision", 0)
                .set("inline_evaluators", configuration(directory).path("evaluators"));
        body.putObject("action")
                .put("namespace", MODEL)
                .set("request", AuditRequests.tool("simulation", CAPTURE_TOOL, "benign"));
        try (var http = HttpClient.newHttpClient()) {
            var response = request(http, "POST", "/api/v1/policy-simulations/simulate", body.toString());
            assertThat(response.statusCode()).as(response.body()).isEqualTo(422);
            var report = MAPPER.readTree(response.body()).at("/data/validation");
            assertThat(report.path("valid").asBoolean(true)).isFalse();
            assertThat(report.path("diagnostics")).anySatisfy(issue -> {
                assertThat(issue.path("path").asText()).isEqualTo("evaluators/0");
                assertThat(issue.path("reason_code").asText()).isEqualTo("evaluator_engine_unavailable");
            });
        }
    }

    private void assertDenied(String rejection) throws Exception {
        assertThat(Files.readString(server.getLogFile().toPath()))
                .contains(rejection, "does not include Patronus support");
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
            assertThat(result.at("/error/message").asText()).isEqualTo("evaluator: configuration_invalid");
            assertThat(captureCounts().toolCalls()).isZero();
        }
    }

    private HttpResponse<String> request(HttpClient http, String method, String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(server.getBaseUrl() + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .method(
                        method,
                        body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
