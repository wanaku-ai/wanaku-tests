package ai.wanaku.test.router;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ai.wanaku.test.config.TestConfiguration;
import ai.wanaku.test.managers.WanakuServerManager;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

class StaticUiITCase {
    private static final Logger LOG = LoggerFactory.getLogger(StaticUiITCase.class);
    private static final String INDEX = "<!doctype html><title>Wanaku UI fixture — Home</title>";
    private static final String STYLESHEET = "body { color: black; }";

    private static WanakuServerManager server;
    private static HttpClient http;

    @BeforeAll
    static void startServer(@TempDir Path uiRoot) throws Exception {
        boolean externalServerConfigured = System.getProperty("wanaku.test.external.mgmt.port") != null
                && System.getProperty("wanaku.test.external.mcp.port") != null;
        if (externalServerConfigured) {
            LOG.warn("Skipping static UI tests in external-server mode. The tests require a managed UI directory.");
        }
        assumeThat(externalServerConfigured)
                .as("Static UI tests require a managed server to set the UI directory")
                .isFalse();

        TestConfiguration config = TestConfiguration.fromSystemProperties();
        Path binary = config.getServerBinaryPath();
        boolean binaryAvailable = binary != null && Files.isRegularFile(binary);
        if (!binaryAvailable) {
            LOG.warn("Skipping static UI tests: Wanaku binary unavailable at {}", binary);
        }
        assumeThat(binaryAvailable).as("A managed Wanaku binary is required").isTrue();

        Files.writeString(uiRoot.resolve("index.html"), INDEX);
        Files.writeString(uiRoot.resolve("styles.css"), STYLESHEET);

        server = new WanakuServerManager(config);
        server.prepare();
        server.addEnvironmentVariable("WANAKU_UI_PATH", uiRoot.toString());
        server.start("static-ui");
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    @AfterAll
    static void stopServer() {
        if (http != null) {
            http.close();
        }
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void shouldServeIndexAtAdminRoot() throws Exception {
        assertStaticResponse(get("/admin/"), "text/html; charset=utf-8", INDEX);
    }

    @Test
    void shouldServeAssetWithItsContentType() throws Exception {
        assertStaticResponse(get("/admin/styles.css"), "text/css", STYLESHEET);
    }

    @Test
    void shouldServeIndexForExtensionlessRoute() throws Exception {
        assertStaticResponse(get("/admin/settings/general"), "text/html; charset=utf-8", INDEX);
    }

    @Test
    void shouldReturnNotFoundForMissingAsset() throws Exception {
        HttpResponse<byte[]> response = get("/admin/missing.css");

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("Content-Type")).contains("application/json");
        assertThat(new ObjectMapper().readTree(response.body()).path("error").asText())
                .isEqualTo("file not found");
    }

    private static HttpResponse<byte[]> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(server.getBaseUrl() + path))
                .timeout(Duration.ofSeconds(10))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    private static void assertStaticResponse(HttpResponse<byte[]> response, String contentType, String body) {
        byte[] expectedBody = body.getBytes(StandardCharsets.UTF_8);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type")).contains(contentType);
        assertThat(response.headers().firstValueAsLong("Content-Length")).hasValue(expectedBody.length);
        assertThat(response.body()).containsExactly(expectedBody);
    }
}
