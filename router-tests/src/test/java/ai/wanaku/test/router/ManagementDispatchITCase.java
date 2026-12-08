package ai.wanaku.test.router;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ai.wanaku.test.config.TestConfiguration;
import ai.wanaku.test.managers.WanakuServerManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

class ManagementDispatchITCase {

    private static final Logger LOG = LoggerFactory.getLogger(ManagementDispatchITCase.class);
    private static final String API = "/api/v1/";
    private static final List<String> REGISTRY_COLLECTIONS =
            List.of("tools", "resources", "prompts", "namespaces", "bindings", "forwards");

    private static WanakuServerManager server;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @BeforeAll
    static void startManagedServer() throws IOException {
        TestConfiguration config = TestConfiguration.fromSystemProperties();
        boolean binaryAvailable =
                config.getServerBinaryPath() != null && Files.isExecutable(config.getServerBinaryPath());
        if (!binaryAvailable) {
            LOG.warn("Skipping management dispatch: Wanaku binary unavailable at {}", config.getServerBinaryPath());
        }
        assumeThat(binaryAvailable)
                .as("A managed Wanaku server binary is required")
                .isTrue();

        server = new WanakuServerManager(
                config.toBuilder().persistenceEnabled(false).build());
        server.prepare();
        server.setLogContext("router", ManagementDispatchITCase.class.getSimpleName(), "management-dispatch");
        server.start("management-dispatch");
    }

    @AfterAll
    static void stopManagedServer() {
        if (server != null) {
            server.stop();
        }
    }

    @AfterEach
    void closeHttpClient() {
        http.close();
    }

    @Test
    void listsRegistryCollectionsWithOrWithoutATrailingSlash() throws Exception {
        for (String collection : REGISTRY_COLLECTIONS) {
            JsonNode canonical = request("GET", collection, null, 200).path("data");
            JsonNode trailingSlash = request("GET", collection + "/", null, 200).path("data");
            assertThat(canonical.isArray()).as("%s collection data", collection).isTrue();
            assertThat(trailingSlash.isArray())
                    .as("%s/ collection data", collection)
                    .isTrue();
        }
    }

    @Test
    void listsAgentsOnTheManagementListener() throws Exception {
        assertThat(request("GET", "agents", null, 200).path("data").isArray()).isTrue();
    }

    @Test
    void createsAndReadsANamespaceThroughManagementRoutes() throws Exception {
        String name = "dispatch-" + UUID.randomUUID().toString().substring(0, 8);
        String body = mapper.createObjectNode().put("name", name).toString();
        JsonNode created = request("POST", "namespaces", body, 200).path("data");
        assertThat(created.path("name").asText()).isEqualTo(name);

        JsonNode retrieved = request("GET", "namespaces/" + name, null, 200).path("data");
        assertThat(retrieved).isEqualTo(created);

        for (String path : List.of("namespaces", "namespaces/")) {
            JsonNode collection = request("GET", path, null, 200).path("data");
            assertThat(collection.isArray()).as("%s collection data", path).isTrue();
            assertThat(collection.findValuesAsText("name"))
                    .as("%s namespace names", path)
                    .contains(name);
        }
    }

    @Test
    void fallsThroughToTheEvaluatorFeature() throws Exception {
        assertThat(request("GET", "evaluators", null, 200).path("data").isArray())
                .isTrue();
        JsonNode status = request("GET", "evaluators/status?namespace=dispatch-scope", null, 200)
                .path("data");
        assertThat(status.path("state").asText()).isEqualTo("unconfigured");
        assertThat(status.path("reason_code").asText()).isEqualTo("no_evaluators_configured");
    }

    @Test
    void rejectsSiblingPrefixesAndUnsupportedMethods() throws Exception {
        for (String collection : REGISTRY_COLLECTIONS) {
            assertThat(request("GET", collection + "-extra", null, 404)
                            .path("error")
                            .asText())
                    .as("Sibling path for %s", collection)
                    .isEqualTo("Not Found");
            assertThat(request("DELETE", collection, null, 404).path("error").asText())
                    .as("Unsupported collection DELETE for %s", collection)
                    .isEqualTo("Not Found");
        }
    }

    @Test
    void sendsMalformedBodiesToTheMatchingWriteHandler() throws Exception {
        assertThat(request("POST", "namespaces", "{", 400).path("error").asText())
                .startsWith("invalid namespace JSON:");
        assertThat(request("POST", "bindings", "{", 400).path("error").asText())
                .isEqualTo("invalid credential binding JSON");
        assertThat(request("POST", "forwards", "{", 400).path("error").asText()).startsWith("invalid forward JSON:");
        assertThat(request("POST", "agents", "{", 400).path("error").asText()).startsWith("invalid agent JSON:");
    }

    @Test
    void passesTheDecodedNamespaceToNamedEntryLookups() throws Exception {
        String missingName = "dispatch-missing-" + UUID.randomUUID();
        for (String entryType : List.of("tool", "resource", "prompt")) {
            String path = entryType + "s/" + missingName + "?ignored=true&namespace=dispatch%2Dscope";
            assertThat(request("GET", path, null, 404).path("error").asText())
                    .isEqualTo(entryType + " not found: " + missingName + " in namespace dispatch-scope");
        }
    }

    private JsonNode request(String method, String path, String body, int expectedStatus)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(server.getBaseUrl() + API + path))
                .timeout(Duration.ofSeconds(10));
        if (body == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json");
            request.method(method, HttpRequest.BodyPublishers.ofString(body));
        }

        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
                .as("%s %s: %s", method, path, response.body())
                .isEqualTo(expectedStatus);
        return mapper.readTree(response.body());
    }
}
