package ai.wanaku.test.router;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import ai.wanaku.test.config.TestConfiguration;
import ai.wanaku.test.managers.WanakuServerManager;
import ai.wanaku.test.utils.PortUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

@Timeout(180)
class PluginRoutesITCase {
    private static final String PLUGINS = "/api/v1/plugins";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static WanakuServerManager server;
    private static HttpServer upstream;
    private static HttpClient http;
    private static String upstreamUrl;

    @BeforeAll
    static void startServer() throws Exception {
        TestConfiguration config = TestConfiguration.fromSystemProperties();
        assumeThat(config.getServerBinaryPath() != null && Files.isRegularFile(config.getServerBinaryPath()))
                .as("Managed Wanaku binary at %s", config.getServerBinaryPath())
                .isTrue();
        assumeThat(System.getProperty("wanaku.test.external.mgmt.port"))
                .as("Plugin tests need a managed server with an isolated plugin directory")
                .isNull();

        byte[] bundle = archive(Map.of(
                "bundle/plugin.json", manifest("installed", "assets/main.js"),
                "bundle/assets/main.js", "installed script",
                "outside.txt", "outside the selected bundle"));
        byte[] mismatched = archive(Map.of("plugin.json", manifest("other", "main.js")));
        byte[] missingManifest = archive(Map.of("index.html", "no manifest"));
        Map<String, byte[]> downloads = Map.of(
                "/bundle.zip", bundle,
                "/mismatched.zip", mismatched,
                "/missing-manifest.zip", missingManifest,
                "/invalid.zip", "not a ZIP archive".getBytes(StandardCharsets.UTF_8));
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", PortUtils.findAvailablePort()), 0);
        upstream.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                if (path.startsWith("/echo")) {
                    byte[] response = String.join(
                                    "\n",
                                    exchange.getRequestMethod(),
                                    exchange.getRequestURI().toString(),
                                    exchange.getRequestHeaders().getFirst("Accept"),
                                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8))
                            .getBytes(StandardCharsets.UTF_8);
                    if (path.equals("/echo/nested")) {
                        exchange.getResponseHeaders().set("Content-Type", "text/plain");
                    }
                    exchange.sendResponseHeaders(202, response.length);
                    exchange.getResponseBody().write(response);
                } else if (downloads.containsKey(path)) {
                    byte[] response = downloads.get(path);
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                } else {
                    exchange.sendResponseHeaders(404, -1);
                }
            }
        });
        upstream.start();
        upstreamUrl = "http://127.0.0.1:" + upstream.getAddress().getPort();

        server = new WanakuServerManager(
                config.toBuilder().persistenceEnabled(true).build());
        server.prepare();
        Path catalog = server.getPersistDirectory().resolve("catalog.json");
        JSON.writeValue(
                catalog.toFile(),
                List.of(Map.of(
                        "id",
                        "installed",
                        "name",
                        "Installable plugin",
                        "version",
                        "1.0.0",
                        "url",
                        upstreamUrl + "/bundle.zip")));
        server.addEnvironmentVariable("WANAKU_PLUGIN_CATALOG_PATH", catalog.toString());
        Path plugins = server.getPersistDirectory().resolve("plugins");
        writePlugin(plugins.resolve("flat"), manifest("flat", "index.html"), "flat home");
        writePlugin(plugins.resolve("flat/alternate"), manifest("alternate", "index.html"), "alternate home");
        writePlugin(plugins.resolve("nested/release"), manifest("nested", "index.html"), "nested home");
        writePlugin(plugins.resolve("invalid-json"), "{", "unused");
        writePlugin(plugins.resolve("empty-entrypoint"), manifest("empty-entrypoint", ""), "unused");
        Files.createDirectory(plugins.resolve("missing"));
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        server.start("plugin-routes");
    }

    @AfterAll
    static void stopServer() {
        try {
            if (server != null) {
                server.stop();
            }
        } finally {
            if (upstream != null) {
                upstream.stop(0);
            }
            if (http != null) {
                http.close();
            }
        }
    }

    @Test
    void discoversFlatAndNestedPluginsAndServesTheirDefaultFiles() throws Exception {
        JsonNode plugins = data(request("GET", PLUGINS + "/", null, null));
        assertThat(plugins.isArray()).isTrue();
        assertThat(plugins)
                .extracting(plugin -> plugin.path("id").asText())
                .contains("flat", "nested")
                .doesNotContain("alternate", "invalid-json", "empty-entrypoint", "missing");

        HttpResponse<String> flat = request("GET", "/plugins/flat", null, null);
        assertStatus(flat, 200);
        assertThat(flat.body()).isEqualTo("flat home");
        assertThat(flat.headers().firstValue("Content-Type")).contains("text/html; charset=utf-8");

        HttpResponse<String> nested = request("GET", "/plugins/nested/", null, null);
        assertStatus(nested, 200);
        assertThat(nested.body()).isEqualTo("nested home");
        assertStatus(request("GET", "/plugins/nested/missing.js", null, null), 404);
    }

    @Test
    void routesCatalogRequestsSeparatelyFromTheInstalledPluginList() throws Exception {
        assertThat(data(request("GET", PLUGINS + "/catalog/", null, null)))
                .singleElement()
                .satisfies(entry -> {
                    assertThat(entry.path("id").asText()).isEqualTo("installed");
                    assertThat(entry.path("url").asText()).isEqualTo(upstreamUrl + "/bundle.zip");
                });
        assertStatus(request("POST", PLUGINS + "/catalog/", null, null), 404);
    }

    @Test
    void installsAnArchiveWithAWrapperDirectoryAndPublishesItsManifest() throws Exception {
        assertThat(data(install("installed", "/bundle.zip"))
                        .path("manifest")
                        .path("id")
                        .asText())
                .isEqualTo("installed");
        assertThat(data(request("GET", PLUGINS, null, null)))
                .extracting(plugin -> plugin.path("id").asText())
                .containsOnlyOnce("installed");
        HttpResponse<String> script = request("GET", "/plugins/installed/assets/main.js", null, null);
        assertStatus(script, 200);
        assertThat(script.body()).isEqualTo("installed script");
        assertThat(script.headers().firstValue("Content-Type")).contains("application/javascript");
        assertStatus(request("GET", "/plugins/installed/outside.txt", null, null), 404);
    }

    @Test
    void mapsInstallationFailuresToClientDownloadAndArchiveErrors() throws Exception {
        assertError(install("wrong-id", "/mismatched.zip"), 400, "does not match requested id");
        assertError(install("unavailable", "/absent.zip"), 502, "failed to download plugin archive");
        assertError(install("invalid-zip", "/invalid.zip"), 422, "invalid zip archive");
        assertError(install("no-manifest", "/missing-manifest.zip"), 422, "missing plugin.json");
        assertThat(data(request("GET", PLUGINS, null, null)))
                .extracting(plugin -> plugin.path("id").asText())
                .doesNotContain("wrong-id", "other", "unavailable", "invalid-zip", "no-manifest");
    }

    @Test
    void proxiesTheRequestAndPreservesUpstreamStatusContentTypeAndBody() throws Exception {
        String service = "/api/plugins/flat/echo";
        assertError(request("GET", service, null, null), 404, "service echo not found for plugin flat");
        data(request(
                "PUT",
                PLUGINS + "/flat/config/",
                JSON.writeValueAsString(Map.of("services", Map.of("echo", Map.of("target", upstreamUrl + "/echo")))),
                null));

        HttpResponse<String> root = request("GET", service, null, null);
        assertStatus(root, 202);
        assertThat(root.headers().firstValue("Content-Type")).contains("application/octet-stream");
        assertThat(root.body()).isEqualTo("GET\n/echo\napplication/json\n");

        String body = "{\"message\":\"hello\"}";
        HttpResponse<String> nested = request("POST", service + "/nested?limit=2", body, "text/plain");
        assertStatus(nested, 202);
        assertThat(nested.headers().firstValue("Content-Type")).contains("text/plain");
        assertThat(nested.body()).isEqualTo("POST\n/echo/nested?limit=2\ntext/plain\n" + body);
    }

    private static void writePlugin(Path directory, String manifest, String index) throws Exception {
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("plugin.json"), manifest);
        Files.writeString(directory.resolve("index.html"), index);
    }

    private static String manifest(String id, String entrypoint) throws Exception {
        return JSON.writeValueAsString(Map.of("id", id, "name", id, "version", "1.0.0", "entrypoint", entrypoint));
    }

    private static byte[] archive(Map<String, String> entries) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private HttpResponse<String> install(String id, String path) throws Exception {
        return request(
                "POST",
                PLUGINS + "/install/",
                JSON.writeValueAsString(Map.of("id", id, "version", "1.0.0", "url", upstreamUrl + path)),
                null);
    }

    private HttpResponse<String> request(String method, String path, String body, String accept) throws Exception {
        HttpRequest.Builder request =
                HttpRequest.newBuilder(URI.create(server.getBaseUrl() + path)).timeout(Duration.ofSeconds(15));
        if (accept != null) {
            request.header("Accept", accept);
        }
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        return http.send(
                request.method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode data(HttpResponse<String> response) throws Exception {
        assertStatus(response, 200);
        return JSON.readTree(response.body()).path("data");
    }

    private static void assertError(HttpResponse<String> response, int status, String message) throws Exception {
        assertStatus(response, status);
        assertThat(JSON.readTree(response.body()).path("error").asText()).contains(message);
    }

    private static void assertStatus(HttpResponse<String> response, int status) {
        assertThat(response.statusCode())
                .as("Response body: %s", response.body())
                .isEqualTo(status);
    }
}
