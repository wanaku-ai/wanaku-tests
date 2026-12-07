package ai.wanaku.test.router;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import io.quarkus.test.junit.QuarkusTest;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

@QuarkusTest
class PluginRoutingITCase extends RouterTestBase {

    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void assumeRouterAvailable() {
        assumeThat(isServerRunning()).as("Router must be available").isTrue();
    }

    @Test
    void shouldListEmptyPluginInventory() throws Exception {
        HttpResponse<String> response = get("/api/v1/plugins");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(response.body()).path("data")).isEqualTo(mapper.createArrayNode());
    }

    @Test
    void shouldReturnNotFoundForUnconfiguredPluginService() throws Exception {
        HttpResponse<String> response = get("/api/plugins/missing-plugin/missing-service");

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(mapper.readTree(response.body()).path("error").asText())
                .contains("service missing-service not found for plugin missing-plugin");
    }

    private HttpResponse<String> get(String path) throws Exception {
        try (HttpClient client =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(getServerBaseUrl() + path))
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }
    }
}
