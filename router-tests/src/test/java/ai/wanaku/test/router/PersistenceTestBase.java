package ai.wanaku.test.router;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ai.wanaku.test.config.TestConfiguration;
import ai.wanaku.test.managers.WanakuServerManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

/** Gives each persistence test its own server, persistence directory and plugin service. */
abstract class PersistenceTestBase {
    private static final Logger LOG = LoggerFactory.getLogger(PersistenceTestBase.class);

    protected static final String NAMESPACES = "/api/v1/namespaces";
    protected static final String AGENTS = "/api/v1/agents";
    protected static final String BINDINGS = "/api/v1/bindings";
    protected static final String POLICIES = "/api/v1/action-policies";
    protected static final String EVALUATORS = "/api/v1/evaluators";
    protected static final String PLUGIN_CONFIG = "/api/v1/plugins/demo/config";
    protected static final String PLUGIN_SERVICE = "/api/plugins/demo/echo";
    protected static final String DATABASE = "wanaku.redb";
    protected static final Duration EXIT_TIMEOUT = Duration.ofSeconds(30);

    protected final ObjectMapper mapper = new ObjectMapper();
    protected TestConfiguration config;
    protected WanakuServerManager server;
    private HttpClient http;
    private HttpServer pluginService;

    @BeforeEach
    void requireManagedServer() throws Exception {
        config = TestConfiguration.fromSystemProperties();
        boolean available = config.getServerBinaryPath() != null
                && Files.exists(config.getServerBinaryPath())
                && System.getProperty("wanaku.test.external.mgmt.port") == null;
        if (!available) {
            LOG.warn("Skipping persistence tests: no managed Wanaku binary at {}", config.getServerBinaryPath());
        }
        assumeThat(available)
                .as("Persistence tests need a managed Wanaku server binary")
                .isTrue();
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        // The plugin proxy exposes its configured target only through the upstream that it calls.
        pluginService = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        pluginService.createContext("/", exchange -> {
            try (exchange) {
                byte[] path = exchange.getRequestURI().getPath().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, path.length);
                exchange.getResponseBody().write(path);
            }
        });
        pluginService.start();
    }

    @AfterEach
    void stopManagedServer() {
        if (server != null) {
            server.stop();
        }
        if (pluginService != null) {
            pluginService.stop(0);
        }
        if (http != null) {
            http.close();
        }
    }

    /** Prepares a server. A {@code null} backend leaves {@code WANAKU_PERSIST_BACKEND} unset. */
    protected WanakuServerManager prepareServer(String backend) {
        WanakuServerManager prepared = new WanakuServerManager(
                config.toBuilder().persistenceBackend(backend).build());
        prepared.prepare();
        return prepared;
    }

    protected void startServer(String backend) throws Exception {
        server = prepareServer(backend);
        server.start("persistence");
    }

    /** Restarts after SIGKILL: only the state that the server committed can survive. */
    protected void crashAndRestart() throws Exception {
        server.killPreservingState();
        server.start("persistence-restarted");
    }

    protected HttpResponse<String> createNamespace(String name) throws Exception {
        return request("POST", NAMESPACES, Map.of("name", name));
    }

    protected HttpResponse<String> updatePolicy(String ruleId) throws Exception {
        Map<String, Object> rule = Map.of(
                "id",
                ruleId,
                "effect",
                "deny",
                "reason_code",
                "policy_error",
                "message",
                ruleId,
                "selectors",
                Map.of("operation", "prompts/get"));
        return request("PUT", POLICIES, Map.of("policy", Map.of("rules", List.of(rule))));
    }

    protected HttpResponse<String> configurePlugin(String targetPath) throws Exception {
        String target = "http://127.0.0.1:" + pluginService.getAddress().getPort() + targetPath;
        return request("PUT", PLUGIN_CONFIG, Map.of("services", Map.of("echo", Map.of("target", target))));
    }

    protected void assertPluginTarget(String targetPath) throws Exception {
        HttpResponse<String> response = request("GET", PLUGIN_SERVICE, null);
        assertStatus(response, 200);
        assertThat(response.body()).isEqualTo(targetPath);
    }

    protected String activePolicyRule() throws Exception {
        return data(request("GET", POLICIES + "/revisions/active", null))
                .path("policy")
                .path("rules")
                .path(0)
                .path("id")
                .asText();
    }

    protected List<String> namespaceNames() throws Exception {
        return data(request("GET", NAMESPACES, null)).findValuesAsText("name");
    }

    protected JsonNode data(HttpResponse<String> response) throws Exception {
        assertStatus(response, 200);
        return mapper.readTree(response.body()).path("data");
    }

    protected static void assertStatus(HttpResponse<String> response, int expected) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(expected);
    }

    protected HttpResponse<String> request(String method, String path, Object body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(server.getBaseUrl() + path))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .method(
                        method,
                        body == null
                                ? HttpRequest.BodyPublishers.noBody()
                                : HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
