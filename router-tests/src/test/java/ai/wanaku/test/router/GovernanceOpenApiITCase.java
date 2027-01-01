package ai.wanaku.test.router;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import io.quarkus.test.junit.QuarkusTest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

@QuarkusTest
class GovernanceOpenApiITCase extends RouterTestBase {
    private static final String BINDINGS = "/api/v1/bindings";
    private static final String BINDING = BINDINGS + "/{id}";

    private JsonNode paths;
    private JsonNode schemas;

    @BeforeEach
    void readPublishedOpenApi() throws Exception {
        assumeThat(isServerRunning()).as("Router must be available").isTrue();
        var request = HttpRequest.newBuilder(URI.create(getServerBaseUrl() + "/openapi.json"))
                .timeout(Duration.ofSeconds(10))
                .build();
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as("OpenAPI response status").isEqualTo(200);
            var document = new ObjectMapper().readTree(response.body());
            paths = document.required("paths");
            schemas = document.required("components").required("schemas");
        }
    }

    @Test
    void shouldPublishGovernancePathsAndSchemas() {
        assertObjects(
                paths,
                "/api/v1/evaluators",
                "/api/v1/evaluators/status",
                "/api/v1/evaluators/llm-connections",
                "/api/v1/evaluators/revisions",
                "/api/v1/evaluators/revisions/active",
                "/api/v1/evaluators/revisions/{id}",
                "/api/v1/evaluators/revisions/{id}/activate",
                "/api/v1/action-policies",
                "/api/v1/action-policies/revisions",
                "/api/v1/action-policies/revisions/active",
                "/api/v1/action-policies/revisions/{id}",
                "/api/v1/action-policies/revisions/{id}/activate",
                "/api/v1/plugins",
                "/api/v1/plugins/catalog",
                "/api/v1/plugins/install",
                "/api/v1/plugins/{id}/config");
        assertObjects(
                schemas,
                "PluginManifest",
                "PluginCatalogEntry",
                "InstallPluginRequest",
                "ConfigurePluginRequest",
                "EvaluatorDef",
                "OpaDef",
                "EvaluatorStatus",
                "EvaluatorReadiness",
                "GovernanceMetric",
                "UpdateEvaluatorsRequest",
                "EvaluatorRevisionResponse",
                "ActionPolicy",
                "Predicate",
                "UpdateActionPolicyRequest",
                "ActionPolicyRevisionResponse",
                "RevisionMetadata",
                "ManagementErrorResponse",
                "AuditEvent",
                "AuditPage",
                "AuditHealth");
    }

    @Test
    void shouldDocumentCredentialBindingRequestsAndResponses() {
        assertObjects(paths.required(BINDINGS), "get");
        assertObjects(paths.required(BINDING), "get");
        var create = paths.required(BINDINGS).required("post");
        var update = paths.required(BINDING).required("put");
        var delete = paths.required(BINDING).required("delete");

        assertObjects(create.required("responses"), "201", "400", "409", "413", "503");
        assertObjects(update.required("responses"), "200", "400", "404", "409", "413", "503");
        assertObjects(delete.required("responses"), "200", "404", "503");
        for (var operation : new JsonNode[] {create, update}) {
            assertThat(requestSchema(operation.required("requestBody"))
                            .required("$ref")
                            .asText())
                    .isEqualTo("#/components/schemas/CredentialBinding");
        }
    }

    @Test
    void shouldDescribeSecretReferencesAsOpaqueStrings() {
        assertObjects(
                schemas,
                "CredentialBinding",
                "CredentialPurpose",
                "NormalizedOrigin",
                "InjectionMechanism",
                "BindingRestrictions",
                "CacheRules",
                "SecretRef");
        assertThat(schemas.required("SecretRef").required("type").asText()).isEqualTo("string");
        assertThat(schemas.has("SecretMaterial")).isFalse();

        var properties = schemas.required("CredentialBinding").required("properties");
        assertThat(properties.has("secretRefs")).isTrue();
        assertThat(properties.has("cache_generation")).isFalse();
        assertThat(properties.has("cacheGeneration")).isFalse();
    }

    @Test
    void shouldDescribeRevisionActivationBodiesAsOptionalSchemaReferences() {
        for (String path : new String[] {
            "/api/v1/evaluators/revisions/{id}/activate", "/api/v1/action-policies/revisions/{id}/activate"
        }) {
            var body = paths.required(path).required("post").required("requestBody");
            assertThat(body.has("required"))
                    .as("%s declares a required flag", path)
                    .isFalse();
            var schema = requestSchema(body);
            assertThat(schema.path("$ref").asText())
                    .as("%s body schema reference", path)
                    .startsWith("#/components/schemas/");
            assertThat(schema.has("oneOf")).as("%s body uses one schema", path).isFalse();
        }
    }

    @Test
    void shouldDocumentEvaluatorMetricsAndAuditFilters() {
        var auditEvents = paths.required("/api/v1/audit/events").required("get");
        var evaluator = queryParameter(auditEvents, "evaluator");
        assertThat(evaluator.path("required").asBoolean()).isFalse();
        assertThat(evaluator.at("/schema/type").asText()).isEqualTo("string");
        var failure = queryParameter(auditEvents, "failure");
        assertThat(failure.path("required").asBoolean()).isFalse();
        assertThat(failure.at("/schema/type").asText()).isEqualTo("boolean");
        assertObjects(auditEvents.required("responses"), "200", "400");

        assertObjects(schemas.required("MetricsSnapshot").required("properties"), "collected_since");
        assertObjects(schemas.required("WasmSnapshot").required("properties"), "executions", "failures", "not_found");
    }

    private static JsonNode queryParameter(JsonNode operation, String name) {
        for (var parameter : operation.required("parameters")) {
            if (name.equals(parameter.path("name").asText())
                    && "query".equals(parameter.path("in").asText())) {
                return parameter;
            }
        }
        throw new AssertionError("OpenAPI query parameter is missing: " + name);
    }

    private static JsonNode requestSchema(JsonNode body) {
        return body.required("content").required("application/json").required("schema");
    }

    private static void assertObjects(JsonNode container, String... names) {
        for (String name : names) {
            assertThat(container.path(name).isObject())
                    .as("OpenAPI object %s", name)
                    .isTrue();
        }
    }
}
