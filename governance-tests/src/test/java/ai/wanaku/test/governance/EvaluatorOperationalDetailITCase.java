package ai.wanaku.test.governance;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import ai.wanaku.test.client.AuditClient;
import ai.wanaku.test.client.EvaluatorClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import static org.awaitility.Awaitility.await;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The management data behind the evaluator detail page (wanaku#2466): the WASM failure counters and
 * {@code collected_since} of {@code GET /api/v1/metrics}, and the {@code evaluator} and
 * {@code failure} filters of {@code GET /api/v1/audit/events}.
 *
 * <p>The processors come from {@code evaluator-processor/processor.wat}. They complete, trap, or
 * loop, so each outcome is deterministic and needs no WASM compiler.
 */
@Timeout(120)
class EvaluatorOperationalDetailITCase extends GovernanceTestBase {

    private static final String NAMESPACE = "evaluator-detail";
    private static final String OTHER_NAMESPACE = "evaluator-detail-other";
    /** Evaluator names are free text, so the filter must decode reserved URL characters. */
    private static final String EVALUATOR = "safety/gate & 1";

    private static final String OTHER_EVALUATOR = "other-gate";
    private static final String EXECUTION_FAILED = "evaluator_processor_execution_failed";
    private static final String INSTANTIATION_FAILED = "evaluator_processor_instantiation_failed";

    @TempDir
    Path components;

    /** Runs one processor at a time, with enough time and fuel for two requests to overlap. */
    private boolean singleSlowProcessor;

    @Override
    protected void configurePipeline(Path pipeline) {
        if (singleSlowProcessor) {
            server.addEnvironmentVariable("WANAKU_EVALUATOR_PROCESSOR_CONCURRENCY", "1");
            server.addEnvironmentVariable("WANAKU_EVALUATOR_PROCESSOR_TIMEOUT_MS", "5000");
            server.addEnvironmentVariable("WANAKU_EVALUATOR_PROCESSOR_FUEL", "1000000000000");
        }
    }

    @ParameterizedTest(name = "{0} with on_failure={1}: {2}")
    @CsvSource({
        "enforce, deny, " + EXECUTION_FAILED + ", block",
        "enforce, allow, " + EXECUTION_FAILED + ", pass",
        "audit, deny, " + EXECUTION_FAILED + ", pass",
        "enforce, deny, " + INSTANTIATION_FAILED + ", block"
    })
    void wasmFailureIsCountedAndHasAuditEvidence(
            String mode, String onFailure, String reasonCode, String effectiveAction) throws Exception {
        startGovernedServer(
                GovernancePolicies.policy(), GovernancePolicies.posture(mode, "allow", onFailure, "basic", null));
        registerCaptureForward(NAMESPACE);
        connect(NAMESPACE);
        Path processor = EXECUTION_FAILED.equals(reasonCode) ? trappingProcessor() : notStartingProcessor();
        long revision = activate(passthrough(EVALUATOR, NAMESPACE, processor));

        try (HttpClient http = HttpClient.newHttpClient();
                AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            JsonNode response = call(http, NAMESPACE, "wasm-failure");
            boolean blocked = "block".equals(effectiveAction);
            assertThat(response.has("error")).as("Response: %s", response).isEqualTo(blocked);
            assertThat(captureCounts().toolCalls()).isEqualTo(blocked ? 0 : 1);

            JsonNode metrics = evaluatorMetrics(audit, EVALUATOR);
            assertWasmCounters(metrics, 1, 1);
            assertThat(metrics.at("/decisions/block").asLong(-1)).isEqualTo(blocked ? 1 : 0);
            assertThat(metrics.at("/decisions/pass").asLong(-1)).isEqualTo(blocked ? 0 : 1);
            assertThat(metrics.at("/pipeline_duration/count").asLong(-1)).isEqualTo(1);

            JsonNode failures = audit.listEvents(Map.of("evaluator", EVALUATOR, "failure", "true"));
            assertThat(failures.path("total").asInt(-1)).isEqualTo(1);
            assertThat(failures.path("events")).hasSize(1);
            JsonNode failure = failures.path("events").get(0);
            assertThat(failure.path("request_id").asText()).isEqualTo("wasm-failure");
            assertThat(failure.path("evaluator").asText()).isEqualTo(EVALUATOR);
            assertThat(failure.path("reason_code").asText()).isEqualTo(reasonCode);
            assertThat(failure.path("policy_revision").asText()).isEqualTo(Long.toString(revision));
            assertThat(failure.path("decision").asText()).isEqualTo(blocked ? "block" : "allow");
            assertThat(failure.at("/attributes/effective_action").asText()).isEqualTo(effectiveAction);
            assertThat(audit.getEvent(failure.path("event_id").asText()))
                    .as("The evidence link opens the event by its ID")
                    .isEqualTo(failure);
            assertThat(audit.listEvents(Map.of("evaluator", EVALUATOR, "decision", "error"))
                            .path("events"))
                    .as("An evaluator failure does not have the decision 'error'")
                    .isEmpty();
        }
    }

    @Test
    @DisplayName("The evaluator and failure filters select events alone, together, and in a time range")
    void auditFiltersSelectFailuresOfOneEvaluator() throws Exception {
        startGovernedServer(
                GovernancePolicies.policy(), GovernancePolicies.posture("enforce", "allow", "allow", "basic", null));
        for (String namespace : List.of(NAMESPACE, OTHER_NAMESPACE, "evaluator-detail-none")) {
            registerCaptureForward(namespace);
            connect(namespace);
        }

        try (HttpClient http = HttpClient.newHttpClient();
                AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            activate(passthrough(EVALUATOR, NAMESPACE, completingProcessor()));
            call(http, NAMESPACE, "gate-passed");
            activate(
                    passthrough(EVALUATOR, NAMESPACE, trappingProcessor()),
                    passthrough(OTHER_EVALUATOR, OTHER_NAMESPACE, trappingProcessor()));
            call(http, NAMESPACE, "gate-failed-first");
            call(http, NAMESPACE, "gate-failed-second");
            call(http, OTHER_NAMESPACE, "other-failed");
            call(http, "evaluator-detail-none", "no-evaluator");

            assertThat(requestIds(audit, Map.of("evaluator", EVALUATOR)))
                    .containsExactly("gate-failed-second", "gate-failed-first", "gate-passed");
            assertThat(requestIds(audit, Map.of("evaluator", EVALUATOR, "failure", "true")))
                    .containsExactly("gate-failed-second", "gate-failed-first");
            assertThat(requestIds(audit, Map.of("evaluator", EVALUATOR, "failure", "false")))
                    .containsExactly("gate-passed");
            assertThat(requestIds(audit, Map.of("failure", "true")))
                    .containsExactly("other-failed", "gate-failed-second", "gate-failed-first");
            // A request without an evaluator still has an evaluator event, with failure=false.
            assertThat(requestIds(audit, Map.of("failure", "false"))).containsExactly("no-evaluator", "gate-passed");
            assertThat(requestIds(audit, Map.of("evaluator", "safety")))
                    .as("The evaluator filter needs the complete name")
                    .isEmpty();

            JsonNode firstPage = audit.listEvents(Map.of("evaluator", EVALUATOR, "failure", "true", "limit", "1"));
            assertThat(firstPage.path("events")).hasSize(1);
            assertThat(firstPage.path("total").asInt(-1))
                    .as("The total counts the filtered events, not the page or the store")
                    .isEqualTo(2);

            String newest = firstPage.path("events").get(0).path("timestamp").asText();
            assertThat(requestIds(audit, Map.of("evaluator", EVALUATOR, "failure", "true", "from", newest)))
                    .contains("gate-failed-second");
            assertThat(requestIds(
                            audit, Map.of("evaluator", EVALUATOR, "failure", "true", "from", "2999-01-01T00:00:00Z")))
                    .isEmpty();
        }
    }

    @ParameterizedTest(name = "failure={0}")
    @ValueSource(strings = {"maybe", "1", "TRUE", ""})
    void auditRejectsFailureFilterThatIsNotBoolean(String value) throws Exception {
        startGovernedServer(GovernancePolicies.policy(), GovernancePolicies.enforce("allow"));
        try (AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            assertThatThrownBy(() -> audit.listEvents(Map.of("failure", value)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("returned 400");
        }
    }

    @Test
    @DisplayName("Metrics cover all revisions since server start; retained failures keep their revision")
    void metricsSpanRevisionsAndRestartFromZero() throws Exception {
        Instant beforeStart = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        startGovernedServer(GovernancePolicies.policy(), GovernancePolicies.enforce("allow"), "{}");
        registerCaptureForward(NAMESPACE);
        connect(NAMESPACE);

        JsonNode failure;
        try (HttpClient http = HttpClient.newHttpClient();
                AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            String collectedSince = audit.metrics().path("collected_since").asText();
            assertThat(Instant.parse(collectedSince)).isBetween(beforeStart, Instant.now());

            long failingRevision = activate(passthrough(EVALUATOR, NAMESPACE, trappingProcessor()));
            call(http, NAMESPACE, "first-revision");
            long workingRevision = activate(passthrough(EVALUATOR, NAMESPACE, completingProcessor()));
            assertThat(workingRevision).isNotEqualTo(failingRevision);
            assertThat(call(http, NAMESPACE, "second-revision").has("result")).isTrue();

            assertWasmCounters(evaluatorMetrics(audit, EVALUATOR), 2, 1);
            assertThat(audit.metrics().path("collected_since").asText()).isEqualTo(collectedSince);
            failure = audit.listEvents(Map.of("evaluator", EVALUATOR, "failure", "true"))
                    .path("events")
                    .path(0);
            assertThat(failure.path("policy_revision").asText()).isEqualTo(Long.toString(failingRevision));
        }

        String failureId = failure.path("event_id").asText();
        assertThat(failureId).isNotEmpty();
        Path snapshot = server.getPersistDir().resolve("audit-events.json");
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(snapshot).exists();
            assertThat(Files.readString(snapshot)).contains(failureId);
        });
        server.stopPreservingState();
        Instant beforeRestart = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        server.start(getClass().getSimpleName() + "-restart");

        try (AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            JsonNode metrics = audit.metrics();
            assertThat(Instant.parse(metrics.path("collected_since").asText())).isBetween(beforeRestart, Instant.now());
            assertThat(metrics.path("evaluators").has(EVALUATOR))
                    .as("The counters start at zero after a restart")
                    .isFalse();
            assertThat(audit.listEvents(Map.of("evaluator", EVALUATOR, "failure", "true"))
                            .path("events"))
                    .as("Persisted failures from before the restart stay available")
                    .containsExactly(failure);
        }
    }

    @Test
    void overloadedProcessorIsFailureEvidenceButNotWasmFailure() throws Exception {
        singleSlowProcessor = true;
        startGovernedServer(GovernancePolicies.policy(), GovernancePolicies.enforce("allow"));
        registerCaptureForward(NAMESPACE);
        connect(NAMESPACE);
        activate(passthrough(EVALUATOR, NAMESPACE, processor("looping", "", "(loop $forever (br $forever))")));

        // The request that gets the only permit holds it until the timeout, so the other is rejected.
        try (HttpClient http = HttpClient.newHttpClient();
                var executor = Executors.newFixedThreadPool(2);
                AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            List<Callable<JsonNode>> requests = List.of(
                    () -> call(http, NAMESPACE, "overlap-first"), () -> call(http, NAMESPACE, "overlap-second"));
            for (var response : executor.invokeAll(requests)) {
                assertThat(response.get().path("error").path("code").asInt()).isEqualTo(-32001);
            }

            assertWasmCounters(evaluatorMetrics(audit, EVALUATOR), 2, 1);
            List<String> reasons = new ArrayList<>();
            audit.listEvents(Map.of("evaluator", EVALUATOR, "failure", "true"))
                    .path("events")
                    .forEach(event -> reasons.add(event.path("reason_code").asText()));
            assertThat(reasons).containsExactlyInAnyOrder(EXECUTION_FAILED, "evaluator_processor_overloaded");
        }
    }

    @Test
    void llmFailureIsFailureEvidenceButNotWasmFailure() throws Exception {
        startGovernedServer(GovernancePolicies.policy(), GovernancePolicies.enforce("allow"));
        registerCaptureForward(NAMESPACE);
        connect(NAMESPACE);
        activate(EvaluatorConfigs.llm(EVALUATOR, "tools/call", NAMESPACE, "classify", completingProcessor(), null));
        llmStub.failWithStatus(500);

        try (HttpClient http = HttpClient.newHttpClient();
                AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            assertThat(call(http, NAMESPACE, "llm-failure")
                            .path("error")
                            .path("code")
                            .asInt())
                    .isEqualTo(-32001);

            JsonNode metrics = evaluatorMetrics(audit, EVALUATOR);
            assertWasmCounters(metrics, 0, 0);
            assertThat(metrics.at("/llm/calls_failure").asLong(-1)).isEqualTo(1);
            assertThat(requestIds(audit, Map.of("evaluator", EVALUATOR, "failure", "true")))
                    .containsExactly("llm-failure");
        }
    }

    private long activate(ObjectNode... configs) {
        ObjectNode body = MAPPER.createObjectNode();
        ArrayNode evaluators = body.putArray("evaluators");
        for (ObjectNode config : configs) {
            config.path("evaluators").forEach(evaluators::add);
        }
        var response = new EvaluatorClient(server.getBaseUrl(), null).updateEvaluators(body.toString());
        assertThat(response.statusCode())
                .as("Activate evaluators: %s", response.body())
                .isEqualTo(200);
        return response.body().path("revision").path("id").asLong();
    }

    private static ObjectNode passthrough(String name, String namespace, Path processor) {
        return EvaluatorConfigs.passthrough(name, "tools/call", namespace, processor);
    }

    private JsonNode call(HttpClient http, String namespace, String requestId) throws Exception {
        return AuditRequests.send(
                http,
                server.getMcpBaseUrl(),
                namespace,
                AuditRequests.tool(requestId, CAPTURE_TOOL, "benign"),
                requestId);
    }

    private static JsonNode evaluatorMetrics(AuditClient audit, String evaluator) {
        JsonNode metrics = audit.metrics().path("evaluators").path(evaluator);
        assertThat(metrics.isObject())
                .as("Metrics of evaluator '%s'", evaluator)
                .isTrue();
        return metrics;
    }

    private static void assertWasmCounters(JsonNode metrics, long executions, long failures) {
        JsonNode wasm = metrics.path("wasm");
        assertThat(wasm.path("executions").asLong(-1)).as("WASM: %s", wasm).isEqualTo(executions);
        assertThat(wasm.path("failures").asLong(-1)).as("WASM: %s", wasm).isEqualTo(failures);
        assertThat(wasm.path("not_found").asLong(-1)).as("WASM: %s", wasm).isZero();
    }

    /** Request IDs of the matching events, newest first. */
    private static List<String> requestIds(AuditClient audit, Map<String, String> filters) {
        List<String> ids = new ArrayList<>();
        audit.listEvents(filters)
                .path("events")
                .forEach(event -> ids.add(event.path("request_id").asText()));
        return ids;
    }

    private Path completingProcessor() throws IOException {
        return processor("completing", "", "(nop)");
    }

    private Path trappingProcessor() throws IOException {
        return processor("trapping", "", "(unreachable)");
    }

    private Path notStartingProcessor() throws IOException {
        return processor("not-starting", "(func $start (unreachable)) (start $start)", "(nop)");
    }

    private Path processor(String name, String moduleStart, String evaluateBody) throws IOException {
        try (InputStream stream = getClass().getResourceAsStream("/evaluator-processor/processor.wat")) {
            if (stream == null) {
                throw new IOException("Missing evaluator fixture: processor.wat");
            }
            String wat = new String(stream.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("MODULE_START", moduleStart)
                    .replace("EVALUATE_BODY", evaluateBody);
            return Files.writeString(components.resolve(name + ".wat"), wat);
        }
    }
}
