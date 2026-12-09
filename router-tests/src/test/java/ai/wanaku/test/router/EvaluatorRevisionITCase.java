package ai.wanaku.test.router;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import ai.wanaku.test.WanakuTestConstants;
import ai.wanaku.test.client.EvaluatorClient;
import ai.wanaku.test.client.EvaluatorClient.EvaluatorResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

/** Integration tests for the evaluator versioned configuration API (wanaku-ai/wanaku#1879). */
class EvaluatorRevisionITCase extends RouterTestBase {

    private final ObjectMapper mapper = new ObjectMapper();

    private EvaluatorClient evaluatorClient;

    @BeforeEach
    void setupEvaluatorClient() {
        assumeThat(isServerRunning()).as("Server must be running").isTrue();

        evaluatorClient = new EvaluatorClient(getServerBaseUrl(), null);
    }

    @AfterEach
    void clearEvaluators() {
        if (evaluatorClient != null) {
            evaluatorClient.updateEvaluators("{\"evaluators\": []}");
        }
    }

    // ──────────────────────────────────────────────────────────────
    // Revision lifecycle: update creates revision, list, get active
    // ──────────────────────────────────────────────────────────────

    @DisplayName("Updating evaluators creates a revision and returns revision metadata")
    @Test
    void shouldCreateRevisionOnUpdate() {
        assumeValidWasmAvailable();

        EvaluatorResponse response = evaluatorClient.updateEvaluators(newFormatPayload("rev-test-eval"));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isNotNull();
        assertThat(response.body().has("revision")).isTrue();

        JsonNode revision = response.body().get("revision");
        assertThat(revision.has("id")).isTrue();
        assertThat(revision.get("id").isNumber()).isTrue();
        assertThat(revision.has("status")).isTrue();
        assertThat(revision.get("status").asText()).isEqualTo("active");
        assertThat(revision.has("checksum")).isTrue();
        assertThat(revision.get("checksum").asText()).isNotBlank();
        assertThat(revision.has("origin")).isTrue();
        assertThat(revision.get("origin").asText()).isEqualTo("api");
    }

    @DisplayName("List revisions returns all recorded revisions newest first")
    @Test
    void shouldListRevisionsNewestFirst() {
        assumeValidWasmAvailable();

        evaluatorClient.updateEvaluators(newFormatPayload("eval-a"));
        evaluatorClient.updateEvaluators(newFormatPayload("eval-b"));

        JsonNode revisions = evaluatorClient.listRevisions();

        assertThat(revisions).isNotNull();
        assertThat(revisions.isArray()).isTrue();
        // At least the two we just created, plus possibly a startup revision
        assertThat(revisions.size()).isGreaterThanOrEqualTo(2);

        // Verify newest-first ordering: first element ID > second element ID
        long firstId = revisions.get(0).get("id").asLong();
        long secondId = revisions.get(1).get("id").asLong();
        assertThat(firstId).isGreaterThan(secondId);
    }

    @DisplayName("Get active revision returns the most recently activated revision")
    @Test
    void shouldReturnActiveRevision() {
        assumeValidWasmAvailable();

        EvaluatorResponse updateResponse = evaluatorClient.updateEvaluators(newFormatPayload("active-test"));
        assertThat(updateResponse.statusCode()).isEqualTo(200);

        long expectedId = updateResponse.body().get("revision").get("id").asLong();

        EvaluatorResponse activeResponse = evaluatorClient.getActiveRevision();

        assertThat(activeResponse.statusCode()).isEqualTo(200);
        assertThat(activeResponse.body()).isNotNull();
        assertThat(activeResponse.body().has("revision")).isTrue();
        assertThat(activeResponse.body().get("revision").get("id").asLong()).isEqualTo(expectedId);
        assertThat(activeResponse.body().has("evaluators")).isTrue();
    }

    @DisplayName("Get a specific revision by its ID")
    @Test
    void shouldGetRevisionById() {
        assumeValidWasmAvailable();

        EvaluatorResponse updateResponse = evaluatorClient.updateEvaluators(newFormatPayload("get-by-id"));
        assertThat(updateResponse.statusCode()).isEqualTo(200);
        long revisionId = updateResponse.body().get("revision").get("id").asLong();

        EvaluatorResponse getResponse = evaluatorClient.getRevision(revisionId);

        assertThat(getResponse.statusCode()).isEqualTo(200);
        assertThat(getResponse.body()).isNotNull();
        assertThat(getResponse.body().has("revision")).isTrue();
        assertThat(getResponse.body().get("revision").get("id").asLong()).isEqualTo(revisionId);
        assertThat(getResponse.body().has("evaluators")).isTrue();
    }

    @DisplayName("Get a nonexistent revision returns 404")
    @Test
    void shouldReturn404ForNonexistentRevision() {
        EvaluatorResponse response = evaluatorClient.getRevision(999999);

        assertThat(response.statusCode()).isEqualTo(404);
    }

    // ──────────────────────────────────────────────────────────────
    // Rollback via revision activation
    // ──────────────────────────────────────────────────────────────

    @DisplayName("Activating a previous revision rolls back the evaluator config")
    @Test
    void shouldRollbackToPreviousRevision() {
        assumeValidWasmAvailable();

        // Create first revision with eval-alpha
        EvaluatorResponse first = evaluatorClient.updateEvaluators(newFormatPayload("eval-alpha"));
        assertThat(first.statusCode()).isEqualTo(200);
        long firstRevisionId = first.body().get("revision").get("id").asLong();

        // Create second revision with eval-beta (this becomes active)
        evaluatorClient.updateEvaluators(newFormatPayload("eval-beta"));

        // Rollback to the first revision
        EvaluatorResponse rollback = evaluatorClient.activateRevision(firstRevisionId, "{}");

        assertThat(rollback.statusCode()).isEqualTo(200);
        assertThat(rollback.body()).isNotNull();
        assertThat(rollback.body().has("revision")).isTrue();
        // The rollback creates a NEW revision (different ID from the original)
        long rollbackRevisionId = rollback.body().get("revision").get("id").asLong();
        assertThat(rollbackRevisionId).isNotEqualTo(firstRevisionId);
        assertThat(rollback.body().get("revision").get("status").asText()).isEqualTo("active");

        // The evaluator config should match the first revision's config
        assertThat(rollback.body().has("evaluators")).isTrue();
        JsonNode evaluators = rollback.body().get("evaluators");
        assertThat(evaluators.isArray()).isTrue();
        assertThat(evaluators.size()).isEqualTo(1);
        assertThat(evaluators.get(0).get("name").asText()).isEqualTo("eval-alpha");
    }

    @DisplayName("Activating a nonexistent revision returns 404")
    @Test
    void shouldReturn404WhenActivatingNonexistentRevision() {
        EvaluatorResponse response = evaluatorClient.activateRevision(999999, "{}");

        assertThat(response.statusCode()).isEqualTo(404);
    }

    // ──────────────────────────────────────────────────────────────
    // Optimistic concurrency control
    // ──────────────────────────────────────────────────────────────

    @DisplayName("Update with correct expected_revision succeeds")
    @Test
    void shouldSucceedWithCorrectExpectedRevision() {
        assumeValidWasmAvailable();

        // Create initial revision
        EvaluatorResponse first = evaluatorClient.updateEvaluators(newFormatPayload("occ-first"));
        assertThat(first.statusCode()).isEqualTo(200);
        long firstRevisionId = first.body().get("revision").get("id").asLong();

        // Update with correct expected_revision
        String payload = newFormatPayloadWithExpectedRevision("occ-second", firstRevisionId);
        EvaluatorResponse second = evaluatorClient.updateEvaluators(payload);

        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(second.body().get("revision").get("id").asLong()).isGreaterThan(firstRevisionId);
    }

    @DisplayName("Update with stale expected_revision returns 409 Conflict")
    @Test
    void shouldReturn409WithStaleExpectedRevision() {
        assumeValidWasmAvailable();

        // Create initial revision
        EvaluatorResponse first = evaluatorClient.updateEvaluators(newFormatPayload("conflict-first"));
        assertThat(first.statusCode()).isEqualTo(200);
        long firstRevisionId = first.body().get("revision").get("id").asLong();

        // Create a second revision (the first is now stale)
        evaluatorClient.updateEvaluators(newFormatPayload("conflict-second"));

        // Attempt to update with the stale first revision ID
        String payload = newFormatPayloadWithExpectedRevision("conflict-third", firstRevisionId);
        EvaluatorResponse staleUpdate = evaluatorClient.updateEvaluators(payload);

        assertThat(staleUpdate.statusCode()).isEqualTo(409);
    }

    // ──────────────────────────────────────────────────────────────
    // Legacy format compatibility
    // ──────────────────────────────────────────────────────────────

    @DisplayName("Update without expected_revision still creates a tracked revision")
    @Test
    void shouldCreateRevisionWithoutExpectedRevision() {
        assumeValidWasmAvailable();

        EvaluatorResponse response = evaluatorClient.updateEvaluators(newFormatPayload("no-occ-eval"));

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isNotNull();
        assertThat(response.body().has("revision")).isTrue();
        assertThat(response.body().get("revision").get("status").asText()).isEqualTo("active");
    }

    // ──────────────────────────────────────────────────────────────
    // Superseded revision tracking
    // ──────────────────────────────────────────────────────────────

    @DisplayName("Previous active revision is marked as superseded after a new update")
    @Test
    void shouldMarkPreviousRevisionAsSuperseded() {
        assumeValidWasmAvailable();

        EvaluatorResponse first = evaluatorClient.updateEvaluators(newFormatPayload("sup-first"));
        assertThat(first.statusCode()).isEqualTo(200);
        long firstRevisionId = first.body().get("revision").get("id").asLong();

        evaluatorClient.updateEvaluators(newFormatPayload("sup-second"));

        // Retrieve the first revision - it should be superseded
        EvaluatorResponse getFirst = evaluatorClient.getRevision(firstRevisionId);
        assertThat(getFirst.statusCode()).isEqualTo(200);
        assertThat(getFirst.body().get("revision").get("status").asText()).isEqualTo("superseded");
    }

    // ──────────────────────────────────────────────────────────────
    // Revision metadata completeness
    // ──────────────────────────────────────────────────────────────

    @DisplayName("Revision metadata includes all expected fields")
    @Test
    void shouldIncludeCompleteRevisionMetadata() {
        assumeValidWasmAvailable();

        EvaluatorResponse response = evaluatorClient.updateEvaluators(newFormatPayload("meta-test"));
        assertThat(response.statusCode()).isEqualTo(200);

        JsonNode revision = response.body().get("revision");

        assertThat(revision.has("id")).isTrue();
        assertThat(revision.has("created_at")).isTrue();
        assertThat(revision.get("created_at").asText()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z");
        assertThat(revision.has("activated_at")).isTrue();
        assertThat(revision.has("status")).isTrue();
        assertThat(revision.has("checksum")).isTrue();
        assertThat(revision.has("origin")).isTrue();
    }

    @DisplayName("Different evaluator configs produce different checksums")
    @Test
    void shouldProduceDifferentChecksumsForDifferentConfigs() {
        assumeValidWasmAvailable();

        EvaluatorResponse first = evaluatorClient.updateEvaluators(newFormatPayload("checksum-a"));
        EvaluatorResponse second = evaluatorClient.updateEvaluators(newFormatPayload("checksum-b"));
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(second.statusCode()).isEqualTo(200);

        String checksumA = first.body().get("revision").get("checksum").asText();
        String checksumB = second.body().get("revision").get("checksum").asText();

        assertThat(checksumA).isNotEqualTo(checksumB);
    }

    // ──────────────────────────────────────────────────────────────
    // Pre-activation compilation failure and deserialization validation
    // ──────────────────────────────────────────────────────────────

    @DisplayName("Evaluator revision responses preserve exact integer and decimal schema values")
    @Test
    void shouldPreservePreciseResultSchema() {
        assumeValidWasmAvailable();

        ObjectNode schema = mapper.createObjectNode();
        schema.putArray("enum").add(9007199254740993L).add(new BigDecimal("0.12345678901234567890123456789"));
        ObjectNode payload = resultSchemaPayload(schema);
        EvaluatorResponse saved = evaluatorClient.updateEvaluators(payload.toString());
        assertThat(saved.statusCode()).isEqualTo(200);
        assertThat(saved.body().at("/evaluators/0/engine/result_schema")).isEqualTo(schema);
        long savedId = saved.body().at("/revision/id").asLong();

        EvaluatorResponse active = evaluatorClient.getActiveRevision();
        assertThat(active.statusCode()).isEqualTo(200);
        assertThat(active.body().at("/revision/id").asLong()).isEqualTo(savedId);
        assertThat(active.body().at("/evaluators/0/engine/result_schema")).isEqualTo(schema);

        payload.put("expected_revision", savedId);
        schema.withArray("enum")
                .set(1, mapper.getNodeFactory().numberNode(new BigDecimal("0.12345678901234567890123456788")));
        EvaluatorResponse edited = evaluatorClient.updateEvaluators(payload.toString());
        assertThat(edited.statusCode()).isEqualTo(200);
        assertThat(edited.body().at("/evaluators/0/engine/result_schema")).isEqualTo(schema);
        assertThat(edited.body().at("/revision/checksum").asText())
                .isNotEqualTo(saved.body().at("/revision/checksum").asText());

        EvaluatorResponse historical = evaluatorClient.getRevision(savedId);
        assertThat(historical.statusCode()).isEqualTo(200);
        assertThat(historical.body().at("/revision/status").asText()).isEqualTo("superseded");
        assertThat(historical.body().at("/evaluators/0/engine/result_schema"))
                .isEqualTo(saved.body().at("/evaluators/0/engine/result_schema"));
    }

    @DisplayName("A false result schema persists until a revision clears it")
    @Test
    void shouldStoreAndClearBooleanResultSchema() {
        assumeValidWasmAvailable();

        JsonNode schema = mapper.getNodeFactory().booleanNode(false);
        ObjectNode payload = resultSchemaPayload(schema);
        EvaluatorResponse saved = evaluatorClient.updateEvaluators(payload.toString());
        assertThat(saved.statusCode()).isEqualTo(200);
        long savedId = saved.body().at("/revision/id").asLong();

        EvaluatorResponse active = evaluatorClient.getActiveRevision();
        assertThat(active.statusCode()).isEqualTo(200);
        assertThat(active.body().at("/evaluators/0/engine/result_schema")).isEqualTo(schema);

        payload.put("expected_revision", savedId);
        ((ObjectNode) payload.at("/evaluators/0/engine")).remove("result_schema");
        EvaluatorResponse cleared = evaluatorClient.updateEvaluators(payload.toString());
        assertThat(cleared.statusCode()).isEqualTo(200);

        EvaluatorResponse reloaded = evaluatorClient.getActiveRevision();
        assertThat(reloaded.statusCode()).isEqualTo(200);
        assertThat(reloaded.body().at("/revision/id")).isEqualTo(cleared.body().at("/revision/id"));
        assertThat(reloaded.body().at("/evaluators/0/engine").hasNonNull("result_schema"))
                .isFalse();

        EvaluatorResponse historical = evaluatorClient.getRevision(savedId);
        assertThat(historical.statusCode()).isEqualTo(200);
        assertThat(historical.body().at("/evaluators/0/engine/result_schema")).isEqualTo(schema);
    }

    @DisplayName("Invalid and stale result schema edits leave the active revision intact")
    @Test
    void shouldKeepActiveSchemaWhenUpdateIsRejected() {
        assumeValidWasmAvailable();

        ObjectNode schema = mapper.createObjectNode().put("type", "object");
        ObjectNode payload = resultSchemaPayload(schema);
        EvaluatorResponse original = evaluatorClient.updateEvaluators(payload.toString());
        assertThat(original.statusCode()).isEqualTo(200);
        payload.put("expected_revision", original.body().at("/revision/id").asLong());

        schema.put("additionalProperties", false);
        EvaluatorResponse concurrent = evaluatorClient.updateEvaluators(payload.toString());
        assertThat(concurrent.statusCode()).isEqualTo(200);
        long concurrentId = concurrent.body().at("/revision/id").asLong();
        ObjectNode engine = (ObjectNode) payload.at("/evaluators/0/engine");

        engine.put("result_schema", true);
        assertThat(evaluatorClient.updateEvaluators(payload.toString()).statusCode())
                .isEqualTo(409);

        payload.put("expected_revision", concurrentId);
        engine.set("result_schema", mapper.createObjectNode().put("type", "invalid-type"));
        assertThat(evaluatorClient.updateEvaluators(payload.toString()).statusCode())
                .isEqualTo(422);

        EvaluatorResponse active = evaluatorClient.getActiveRevision();
        assertThat(active.statusCode()).isEqualTo(200);
        assertThat(active.body().at("/revision/id").asLong()).isEqualTo(concurrentId);
        assertThat(active.body().at("/evaluators/0/engine/result_schema")).isEqualTo(schema);
    }

    @DisplayName("Update with non-existent WASM processor returns 422 Unprocessable Entity")
    @Test
    void shouldRejectUpdateWhenWasmCompilationFails() {
        ObjectNode root = mapper.createObjectNode();
        ArrayNode evaluators = root.putArray("evaluators");
        ObjectNode evaluator = createEvaluatorNode("invalid-wasm-eval");

        ObjectNode processor = mapper.createObjectNode();
        processor.put("path", "/nonexistent/path/to/module.wasm");
        evaluator.set("processor", processor);

        evaluators.add(evaluator);

        EvaluatorResponse response = evaluatorClient.updateEvaluators(root.toString());

        assertThat(response.statusCode()).isEqualTo(422);
    }

    @DisplayName("Legacy evaluator error policy is rejected with 400 Bad Request")
    @Test
    void shouldRejectLegacyErrorPolicy() {
        ObjectNode root = mapper.createObjectNode();
        ObjectNode evaluator = createEvaluatorNode("legacy-error-policy-eval");
        evaluator.put("on_error", "continue");
        root.putArray("evaluators").add(evaluator);

        EvaluatorResponse response = evaluatorClient.updateEvaluators(root.toString());

        assertThat(response.statusCode()).isEqualTo(400);
    }

    @DisplayName("Update with missing processor path returns 400 Bad Request")
    @Test
    void shouldRejectUpdateWhenProcessorPathIsMissing() {
        ObjectNode root = mapper.createObjectNode();
        ArrayNode evaluators = root.putArray("evaluators");
        ObjectNode evaluator = createEvaluatorNode("missing-path-eval");

        ObjectNode processor = mapper.createObjectNode(); // missing 'path' field
        evaluator.set("processor", processor);

        evaluators.add(evaluator);

        EvaluatorResponse response = evaluatorClient.updateEvaluators(root.toString());

        assertThat(response.statusCode()).isEqualTo(400);
    }

    // ──────────────────────────────────────────────────────────────
    // Named LLM connections and secret safety (wanaku-ai/wanaku#1868)
    // ──────────────────────────────────────────────────────────────

    @DisplayName("Legacy inline LLM connection fields are rejected with 400 Bad Request")
    @Test
    void shouldRejectLegacyInlineLlmFields() {
        ObjectNode root = mapper.createObjectNode();
        ArrayNode evaluators = root.putArray("evaluators");

        ObjectNode evaluator = mapper.createObjectNode();
        evaluator.put("name", "legacy-inline-eval");
        ObjectNode trigger = mapper.createObjectNode();
        trigger.put("method", "tools/call");
        evaluator.set("trigger", trigger);

        // Pre-security-fix shape: a valid connection reference PLUS legacy inline connection
        // details. Including the required `connection` isolates the failure to the inline fields, so
        // deny_unknown_fields on the LLM definition is provably what rejects model/url/api_key (400).
        ObjectNode engine = mapper.createObjectNode();
        engine.put("type", "llm");
        engine.put("operation", "classify");
        engine.put("prompt", "classify this");
        engine.put("connection", WanakuTestConstants.TEST_LLM_CONNECTION_NAME);
        engine.put("model", "llama3.2");
        engine.put("url", "http://localhost:11434/v1");
        engine.put("api_key", "inline-secret-token");
        evaluator.set("engine", engine);

        ObjectNode processor = mapper.createObjectNode();
        processor.put("path", validProcessorPath());
        evaluator.set("processor", processor);

        evaluators.add(evaluator);

        EvaluatorResponse response = evaluatorClient.updateEvaluators(root.toString());

        assertThat(response.statusCode()).isEqualTo(400);
    }

    @DisplayName("Referencing an unknown LLM connection is rejected with 422 Unprocessable Entity")
    @Test
    void shouldRejectUnknownLlmConnection() {
        ObjectNode root = mapper.createObjectNode();
        ArrayNode evaluators = root.putArray("evaluators");

        // Connection validation happens before WASM compilation, so this fails with 422
        // regardless of whether a compiled action is available.
        ObjectNode evaluator = createEvaluatorNode("unknown-connection-eval");
        ((ObjectNode) evaluator.get("engine")).put("connection", "does-not-exist");
        evaluators.add(evaluator);

        EvaluatorResponse response = evaluatorClient.updateEvaluators(root.toString());

        assertThat(response.statusCode()).isEqualTo(422);
    }

    @DisplayName("List LLM connections returns names only, never credentials")
    @Test
    void shouldListLlmConnectionNamesWithoutSecrets() {
        EvaluatorResponse response = evaluatorClient.listLlmConnections();

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isNotNull();
        assertThat(response.body().isArray()).isTrue();

        List<String> names = new ArrayList<>();
        response.body().forEach(node -> names.add(node.asText()));
        assertThat(names).contains(WanakuTestConstants.TEST_LLM_CONNECTION_NAME);

        // The endpoint exposes connection names for selection only — never the model, URL, or
        // credential configured on the host.
        assertThat(response.body().toString())
                .doesNotContain(WanakuTestConstants.TEST_LLM_CONNECTION_SECRET)
                .doesNotContain("api_key")
                .doesNotContain("test-model");
    }

    @DisplayName("Revision responses reference the connection by name and never expose credentials")
    @Test
    void shouldNotExposeSecretsInRevisionResponses() {
        assumeValidWasmAvailable();

        EvaluatorResponse update = evaluatorClient.updateEvaluators(newFormatPayload("secret-safety-eval"));
        assertThat(update.statusCode()).isEqualTo(200);

        long revisionId = update.body().get("revision").get("id").asLong();

        // The evaluator only references the connection by name; the resolved credential must not
        // appear in the update response, the active revision, or a specific revision lookup.
        assertConnectionReferencedWithoutSecret(update.body());
        assertConnectionReferencedWithoutSecret(
                evaluatorClient.getActiveRevision().body());
        assertConnectionReferencedWithoutSecret(
                evaluatorClient.getRevision(revisionId).body());
    }

    private void assertConnectionReferencedWithoutSecret(JsonNode body) {
        assertThat(body).isNotNull();
        String serialized = body.toString();
        assertThat(serialized)
                .doesNotContain(WanakuTestConstants.TEST_LLM_CONNECTION_SECRET)
                .doesNotContain("api_key");
        // The evaluator remains wired to the host connection purely by name.
        assertThat(serialized).contains("\"connection\":\"" + WanakuTestConstants.TEST_LLM_CONNECTION_NAME + "\"");
    }

    // ──────────────────────────────────────────────────────────────
    // Helpers
    // ──────────────────────────────────────────────────────────────

    /**
     * Creates a new-format UpdateEvaluatorsRequest payload with a single evaluator.
     */
    private String newFormatPayload(String evaluatorName) {
        ObjectNode root = mapper.createObjectNode();
        ArrayNode evaluators = root.putArray("evaluators");
        evaluators.add(createEvaluatorNode(evaluatorName));
        return root.toString();
    }

    private ObjectNode resultSchemaPayload(JsonNode schema) {
        ObjectNode evaluator = createEvaluatorNode("result-schema-eval");
        ((ObjectNode) evaluator.get("engine")).set("result_schema", schema);
        ObjectNode payload = mapper.createObjectNode();
        payload.putArray("evaluators").add(evaluator);
        return payload;
    }

    /**
     * Creates a new-format UpdateEvaluatorsRequest payload with expected_revision.
     */
    private String newFormatPayloadWithExpectedRevision(String evaluatorName, long expectedRevision) {
        ObjectNode root = mapper.createObjectNode();
        ArrayNode evaluators = root.putArray("evaluators");
        evaluators.add(createEvaluatorNode(evaluatorName));
        root.put("expected_revision", expectedRevision);
        return root.toString();
    }

    /**
     * Creates a single evaluator definition node with minimal valid fields. The LLM engine
     * references a named, host-configured connection; inline model/url/api_key are no longer
     * accepted (wanaku-ai/wanaku#1868).
     */
    private ObjectNode createEvaluatorNode(String name) {
        ObjectNode evaluator = mapper.createObjectNode();
        evaluator.put("name", name);

        ObjectNode trigger = mapper.createObjectNode();
        trigger.put("method", "tools/call");
        evaluator.set("trigger", trigger);

        ObjectNode engine = mapper.createObjectNode();
        engine.put("type", "llm");
        engine.put("operation", "classify");
        engine.put("prompt", "Test prompt for " + name);
        engine.put("connection", WanakuTestConstants.TEST_LLM_CONNECTION_NAME);
        evaluator.set("engine", engine);

        ObjectNode processor = mapper.createObjectNode();
        processor.put("path", validProcessorPath());
        evaluator.set("processor", processor);

        return evaluator;
    }

    /**
     * Absolute path to a compiled WASM action the server can load, or the conventional relative
     * path as a fallback for tests that are rejected before WASM compilation is reached.
     */
    private String validProcessorPath() {
        Path wasm = config.getEvaluatorWasmPath();
        return wasm != null ? wasm.toString() : "actions/dist/safety_review_action.wasm";
    }

    /**
     * Skips a test that needs a successful activation when no compiled WASM action is available.
     * The server compiles every referenced module before activating, so without a real component
     * these tests cannot reach a 200 response.
     */
    private void assumeValidWasmAvailable() {
        Path wasm = config.getEvaluatorWasmPath();
        assumeThat(wasm != null && Files.exists(wasm))
                .as("A compiled evaluator WASM action is required (set -D%s)", WanakuTestConstants.PROP_EVALUATOR_WASM)
                .isTrue();
    }
}
