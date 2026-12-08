package ai.wanaku.test.router;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import io.quarkus.test.junit.QuarkusTest;
import ai.wanaku.test.WanakuTestConstants;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

@QuarkusTest
class NamespaceCrudITCase extends RouterTestBase {
    private static final String NAMESPACES = WanakuTestConstants.NAMESPACES_PATH;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @BeforeEach
    void assumeRouterAvailable() {
        assumeThat(isServerRunning()).as("Router must be available").isTrue();
    }

    @DisplayName("Create a namespace and verify it exists")
    @Test
    void shouldCreateNamespace() {
        String name = namespaceClient.create("test-ns");

        assertThat(name).isNotNull();
        assertThat(namespaceClient.exists("test-ns")).isTrue();
    }

    @DisplayName("List namespaces and verify result is non-null")
    @Test
    void shouldListNamespaces() {
        List<JsonNode> namespaces = namespaceClient.list();

        assertThat(namespaces).isNotNull();
    }

    @DisplayName("Create a namespace, show it by ID, and verify returned node has the name")
    @Test
    void shouldShowNamespace() {
        String name = namespaceClient.create("show-ns");
        assumeThat(name).as("Namespace name must be returned").isNotNull();

        JsonNode node = namespaceClient.show(name);

        assertThat(node).isNotNull();
        assertThat(node.has("name")).isTrue();
        assertThat(node.get("name").asText()).isEqualTo("show-ns");
    }

    @DisplayName("Create a namespace, delete it by ID, and verify it no longer exists")
    @Test
    void shouldDeleteNamespace() {
        String name = namespaceClient.create("delete-ns");
        assumeThat(name).as("Namespace name must be returned").isNotNull();
        assertThat(namespaceClient.exists("delete-ns")).isTrue();

        boolean deleted = namespaceClient.delete(name);

        assertThat(deleted).isTrue();
        assertThat(namespaceClient.exists("delete-ns")).isFalse();
    }

    @DisplayName("Return false when deleting a namespace that does not exist")
    @Test
    void shouldReturnFalseWhenDeletingNonexistentNamespace() {
        boolean deleted = namespaceClient.delete("nonexistent-id-12345");

        assertThat(deleted).isFalse();
    }

    @Test
    void shouldReturnStoredNamespaceAndTakeUpdateNameFromPath() throws Exception {
        String name = "management-update";
        String path = NAMESPACES + "/" + name;
        try (HttpClient http = HttpClient.newHttpClient()) {
            String body = "{\"name\":\"management-update\"}";
            var created = writeNamespace(http, "POST", NAMESPACES, body);
            assertThat(created.statusCode()).as(created.body()).isEqualTo(200);
            assertThat(MAPPER.readTree(created.body()).at("/data/name").asText())
                    .isEqualTo(name);

            var updated = writeNamespace(
                    http, "PUT", path, "{\"name\":\"Ignored_Body_Name\",\"labels\":{\"state\":\"updated\"}}");
            assertThat(updated.statusCode()).as(updated.body()).isEqualTo(200);
            JsonNode stored = MAPPER.readTree(updated.body()).path("data");
            assertThat(stored.path("name").asText()).isEqualTo(name);
            assertThat(stored.at("/labels/state").asText()).isEqualTo("updated");
            assertThat(stored).isEqualTo(namespaceClient.show(name));

            assertWriteError(writeNamespace(http, "POST", NAMESPACES, body), 409, "namespace already exists: " + name);
            assertThat(namespaceClient.show(name)).isEqualTo(stored);
        } finally {
            namespaceClient.delete(name);
        }
    }

    @Test
    void shouldRejectMalformedJsonAndInvalidNamesOnBothWriteRoutes() throws Exception {
        String validName = "management-rejected";
        String invalidName = "management_rejected";
        String validationError = "namespace name must contain only lowercase alphanumeric characters and hyphens";
        try (HttpClient http = HttpClient.newHttpClient()) {
            assertWriteError(writeNamespace(http, "POST", NAMESPACES, "{"), 400, "invalid namespace JSON:");
            assertWriteError(
                    writeNamespace(http, "PUT", NAMESPACES + "/" + validName, "{"), 400, "invalid namespace JSON:");
            assertWriteError(
                    writeNamespace(http, "POST", NAMESPACES, "{\"name\":\"management_rejected\"}"),
                    400,
                    validationError);
            assertWriteError(
                    writeNamespace(http, "PUT", NAMESPACES + "/" + invalidName, "{\"name\":\"management-rejected\"}"),
                    400,
                    validationError);
            assertThat(namespaceClient.exists(validName)).isFalse();
            assertThat(namespaceClient.exists(invalidName)).isFalse();
        } finally {
            namespaceClient.delete(validName);
        }
    }

    private HttpResponse<String> writeNamespace(HttpClient http, String method, String path, String body)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create(getServerBaseUrl() + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void assertWriteError(HttpResponse<String> response, int status, String messagePrefix)
            throws Exception {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        JsonNode envelope = MAPPER.readTree(response.body());
        assertThat(envelope.path("data").isNull()).isTrue();
        assertThat(envelope.path("error").asText()).startsWith(messagePrefix);
    }
}
