package ai.wanaku.test.router;

import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import ai.wanaku.test.managers.WanakuServerManager;
import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;

/** Backend selection, commit durability and startup failures from wanaku-ai/wanaku#2427. */
@Timeout(120)
class PersistenceBackendITCase extends PersistenceTestBase {
    private static final List<String> JSON_STORES =
            List.of("registry.json", "action-policy-revisions.json", "evaluator-revisions.json", "plugins-config.json");

    static Stream<Arguments> backends() {
        return Stream.of(
                Arguments.of("unset", null, "registry.json"),
                Arguments.of("file", "file", "registry.json"),
                Arguments.of("redb", "redb", DATABASE),
                Arguments.of("none", "none", null));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    @DisplayName("The backend selects the store, and an acknowledged change survives SIGKILL only in durable modes")
    void shouldSelectConfiguredBackend(String scenario, String backend, String store) throws Exception {
        startServer(backend);
        assertStatus(createNamespace("blue"), 200);

        for (String candidate : List.of("registry.json", DATABASE)) {
            assertThat(Files.exists(server.getPersistDirectory().resolve(candidate)))
                    .as("%s exists with backend %s", candidate, scenario)
                    .isEqualTo(candidate.equals(store));
        }
        crashAndRestart();
        assertThat(namespaceNames().contains("blue"))
                .as("Namespace restored with backend %s", scenario)
                .isEqualTo(store != null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "redb"})
    @DisplayName("Every management store recovers its last acknowledged state after SIGKILL")
    void shouldRecoverEveryStoreAfterCrash(String backend) throws Exception {
        startServer(backend);
        assertStatus(createNamespace("blue"), 200);
        assertStatus(createNamespace("deleted"), 200);
        assertStatus(request("DELETE", NAMESPACES + "/deleted", null), 200);
        assertStatus(
                request(
                        "POST",
                        AGENTS,
                        Map.of("name", "worker", "namespace", "blue", "address", "http://localhost:9000/")),
                200);
        assertStatus(
                request(
                        "POST",
                        BINDINGS,
                        Map.of(
                                "id",
                                "upstream-auth",
                                "forwardId",
                                "upstream",
                                "origin",
                                "http://localhost:9000",
                                "mechanism",
                                Map.of("type", "bearer"),
                                "secretRefs",
                                List.of("env:PERSISTENCE_TEST_TOKEN"),
                                "allowedPurposes",
                                List.of("discovery"))),
                201);
        assertStatus(updatePolicy("first"), 200);
        assertStatus(updatePolicy("second"), 200);
        assertStatus(request("PUT", EVALUATORS, Map.of("evaluators", List.of())), 200);
        assertStatus(configurePlugin("/original"), 200);
        assertStatus(configurePlugin("/replacement"), 200);
        List<String> stateRoutes = List.of(
                AGENTS + "/blue/worker",
                BINDINGS + "/upstream-auth",
                POLICIES + "/revisions",
                POLICIES + "/revisions/active",
                EVALUATORS + "/revisions");
        List<JsonNode> committed = new ArrayList<>();
        for (String route : stateRoutes) {
            committed.add(data(request("GET", route, null)));
        }

        crashAndRestart();

        assertThat(namespaceNames()).contains("blue").doesNotContain("deleted");
        for (int index = 0; index < stateRoutes.size(); index++) {
            assertThat(data(request("GET", stateRoutes.get(index), null)))
                    .as(stateRoutes.get(index))
                    .isEqualTo(committed.get(index));
        }
        assertThat(activePolicyRule()).isEqualTo("second");
        assertPluginTarget("/replacement");
        for (String store : JSON_STORES) {
            assertThat(Files.exists(server.getPersistDirectory().resolve(store)))
                    .as("%s exists with backend %s", store, backend)
                    .isEqualTo("file".equals(backend));
        }
        // The restored revision cursor must continue after the last committed ID.
        long lastRevision = committed.get(3).path("revision").path("id").asLong();
        assertThat(data(updatePolicy("third")).path("revision").path("id").asLong())
                .isEqualTo(lastRevision + 1);
    }

    @Test
    @DisplayName("A failed write is reported and does not change the live state")
    void shouldNotPublishFailedWrites() throws Exception {
        startServer("file");
        assertStatus(createNamespace("before"), 200);
        assertStatus(updatePolicy("before"), 200);
        assertStatus(configurePlugin("/before"), 200);
        JsonNode policyHistory = data(request("GET", POLICIES + "/revisions", null));

        // A directory at the path of the temporary file makes each write fail, also for root.
        List<Path> obstacles = new ArrayList<>();
        for (String store : JSON_STORES) {
            obstacles.add(Files.createDirectory(server.getPersistDirectory().resolve(store + ".tmp")));
        }
        assertStatus(createNamespace("rejected"), 503);
        assertStatus(request("DELETE", NAMESPACES + "/before", null), 503);
        assertStatus(updatePolicy("rejected"), 503);
        assertStatus(request("PUT", EVALUATORS, Map.of("evaluators", List.of())), 503);
        assertStatus(configurePlugin("/rejected"), 500);

        assertThat(namespaceNames()).contains("before").doesNotContain("rejected");
        assertThat(data(request("GET", POLICIES + "/revisions", null))).isEqualTo(policyHistory);
        assertThat(activePolicyRule()).isEqualTo("before");
        assertPluginTarget("/before");

        for (Path obstacle : obstacles) {
            Files.delete(obstacle);
        }
        assertStatus(createNamespace("after"), 200);
        assertStatus(updatePolicy("after"), 200);
        assertStatus(configurePlugin("/after"), 200);
        crashAndRestart();
        assertThat(namespaceNames()).contains("before", "after").doesNotContain("rejected");
        assertThat(activePolicyRule()).isEqualTo("after");
        assertPluginTarget("/after");
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "redb"})
    @DisplayName("Concurrent changes either commit durably or report a conflict")
    void shouldNotLoseConcurrentUpdates(String backend) throws Exception {
        startServer(backend);
        // The server accepts 16 concurrent writes, so eight clients never saturate it.
        Map<String, Integer> outcomes = new TreeMap<>();
        List<Callable<HttpResponse<String>>> requests = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (int index = 0; index < 40; index++) {
            String name = "concurrent-" + index;
            names.add(name);
            requests.add(() -> createNamespace(name));
        }
        try (var executor = Executors.newFixedThreadPool(8)) {
            var responses = executor.invokeAll(requests);
            for (int index = 0; index < names.size(); index++) {
                outcomes.put(names.get(index), responses.get(index).get().statusCode());
            }
        }
        assertThat(outcomes.values()).contains(200).isSubsetOf(200, 409);
        List<String> accepted =
                names.stream().filter(name -> outcomes.get(name) == 200).toList();

        assertThat(concurrentNamespaces()).containsExactlyInAnyOrderElementsOf(accepted);
        crashAndRestart();
        assertThat(concurrentNamespaces()).containsExactlyInAnyOrderElementsOf(accepted);
    }

    @Test
    @DisplayName("A second server cannot open a database that is in use")
    void shouldRejectSecondServerOnSameDatabase() throws Exception {
        startServer("redb");
        WanakuServerManager second = prepareServer("redb");
        try {
            second.addEnvironmentVariable(
                    "WANAKU_PERSIST_PATH", server.getPersistDirectory().toString());
            assertRejected(second, "Database already open");
        } finally {
            second.stop();
        }
        assertStatus(createNamespace("still-writable"), 200);
        crashAndRestart();
        assertThat(namespaceNames()).contains("still-writable");
    }

    static Stream<Arguments> invalidStores() {
        return Stream.of(
                Arguments.of("malformed JSON", "file", "registry.json", "{", "cannot read registry"),
                Arguments.of(
                        "cyclic namespaces",
                        "file",
                        "registry.json",
                        "{\"namespaces\":[{\"name\":\"a\",\"members\":[\"b\"]},{\"name\":\"b\",\"members\":[\"a\"]}]}",
                        "invalid persisted namespace graph"),
                Arguments.of(
                        "invalid agent",
                        "file",
                        "registry.json",
                        "{\"agents\":[{\"name\":\"worker\",\"address\":\"not a url\"}]}",
                        "invalid persisted agent"),
                Arguments.of(
                        "malformed policy history",
                        "file",
                        "action-policy-revisions.json",
                        "{",
                        "cannot read action policy revisions"),
                Arguments.of("corrupt database", "redb", DATABASE, "not a redb database", "database error"),
                Arguments.of(
                        "JSON policy history without an import",
                        "redb",
                        "action-policy-revisions.json",
                        "{\"revisions\":[],\"active_id\":null,\"next_id\":1}",
                        "import JSON governance files with `wanaku-server import`"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidStores")
    @DisplayName("An unusable store stops startup and stays unchanged")
    void shouldStopStartupWithoutChangingTheStore(
            String scenario, String backend, String file, String content, String diagnostic) throws Exception {
        server = prepareServer(backend);
        Path store = server.getPersistDirectory().resolve(file);
        Files.writeString(store, content);

        assertRejected(server, diagnostic);

        assertThat(store).hasContent(content);
        try (Stream<Path> files = Files.list(server.getPersistDirectory())) {
            assertThat(files).as("No other store may be created").containsExactly(store);
        }
    }

    private List<String> concurrentNamespaces() throws Exception {
        return namespaceNames().stream()
                .filter(name -> name.startsWith("concurrent-"))
                .toList();
    }

    private static void assertRejected(WanakuServerManager rejected, String diagnostic) throws Exception {
        int exitCode = rejected.startExpectingExit("persistence-rejected", EXIT_TIMEOUT);
        String log = Files.readString(rejected.getLogFile().toPath());
        assertThat(exitCode).as("Exit code. Log:%n%s", log).isNotZero();
        assertThat(log).contains(diagnostic);
    }
}
