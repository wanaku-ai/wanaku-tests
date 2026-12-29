package ai.wanaku.test.router;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

/** Offline import of JSON files into redb, from wanaku-ai/wanaku#2427. */
@Timeout(120)
class RedbImportITCase extends PersistenceTestBase {
    private static final Logger LOG = LoggerFactory.getLogger(RedbImportITCase.class);

    @TempDir
    Path temporaryDirectory;

    private Path importer;

    @BeforeEach
    void requireImporter() {
        // Cargo puts the example next to the server binary.
        importer = config.getServerBinaryPath().resolveSibling("examples").resolve("wanaku-import");
        if (!Files.isExecutable(importer)) {
            LOG.warn("Skipping redb import tests: importer unavailable at {}", importer);
        }
        assumeThat(Files.isExecutable(importer))
                .as("The importer must be built at %s", importer)
                .isTrue();
    }

    @Test
    @DisplayName("An import restores every JSON store, keeps the sources, and refuses a second run")
    void shouldImportJsonStores() throws Exception {
        startServer("file");
        assertStatus(createNamespace("imported"), 200);
        assertStatus(updatePolicy("first"), 200);
        assertStatus(updatePolicy("second"), 200);
        assertStatus(request("PUT", EVALUATORS, Map.of("evaluators", List.of())), 200);
        assertStatus(configurePlugin("/imported"), 200);
        JsonNode policyHistory = data(request("GET", POLICIES + "/revisions", null));
        JsonNode evaluatorHistory = data(request("GET", EVALUATORS + "/revisions", null));
        server.stopPreservingState();
        Path directory = server.getPersistDirectory();
        Map<String, String> sources = jsonFiles(directory);
        assertThat(sources)
                .containsKeys(
                        "registry.json",
                        "audit-events.json",
                        "action-policy-revisions.json",
                        "evaluator-revisions.json",
                        "plugins-config.json");
        List<String> auditEventIds =
                mapper.readTree(sources.get("audit-events.json")).findValuesAsText("event_id");
        assertThat(auditEventIds).isNotEmpty();

        ImportResult imported = runImporter(directory);
        assertThat(imported.exitCode()).as(imported.output()).isZero();
        assertThat(jsonFiles(directory)).isEqualTo(sources);

        byte[] database = Files.readAllBytes(directory.resolve(DATABASE));
        ImportResult repeated = runImporter(directory);
        assertThat(repeated.exitCode()).isNotZero();
        assertThat(repeated.output()).contains("wanaku.redb already exists");
        assertThat(Files.readAllBytes(directory.resolve(DATABASE))).isEqualTo(database);

        server.addEnvironmentVariable("WANAKU_PERSIST_BACKEND", "redb");
        server.start("redb-import");
        assertThat(namespaceNames()).contains("imported");
        assertThat(data(request("GET", POLICIES + "/revisions", null))).isEqualTo(policyHistory);
        assertThat(activePolicyRule()).isEqualTo("second");
        assertThat(data(request("GET", EVALUATORS + "/revisions", null))).isEqualTo(evaluatorHistory);
        assertPluginTarget("/imported");
        for (String eventId : auditEventIds) {
            assertStatus(request("GET", "/api/v1/audit/events/" + eventId, null), 200);
        }
        // After the switch, changes go to the database only.
        assertStatus(createNamespace("after-import"), 200);
        assertThat(jsonFiles(directory)).isEqualTo(sources);
        crashAndRestart();
        assertThat(namespaceNames()).contains("imported", "after-import");
    }

    @Test
    @DisplayName("A base database supplies the registry when only the feature files are JSON")
    void shouldImportFeatureFilesOverBaseDatabase() throws Exception {
        startServer("redb");
        assertStatus(createNamespace("from-base"), 200);
        server.killPreservingState();
        Path base = Files.copy(server.getPersistDirectory().resolve(DATABASE), temporaryDirectory.resolve("base.redb"));
        byte[] baseContent = Files.readAllBytes(base);
        Files.delete(server.getPersistDirectory().resolve(DATABASE));
        Files.writeString(
                server.getPersistDirectory().resolve("plugins-config.json"),
                "{\"demo\":{\"echo\":{\"target\":\"http://127.0.0.1:9/echo\"}}}");

        ImportResult imported = runImporter(server.getPersistDirectory(), "--base-database", base.toString());

        assertThat(imported.exitCode()).as(imported.output()).isZero();
        assertThat(Files.readAllBytes(base)).isEqualTo(baseContent);
        server.start("redb-import-base");
        assertThat(namespaceNames()).contains("from-base");
        // Nothing listens on the target: 502 shows that the mapping exists, 404 that it does not.
        assertStatus(request("GET", PLUGIN_SERVICE, null), 502);
    }

    static Stream<Arguments> invalidSources() {
        return Stream.of(
                Arguments.of("malformed JSON", "registry.json", "{", "invalid registry.json"),
                Arguments.of("unknown field", "registry.json", "{\"future\":1}", "unsupported fields"),
                Arguments.of(
                        "duplicate record",
                        "registry.json",
                        "{\"forwards\":[{\"name\":\"a\",\"address\":\"a\"},{\"name\":\"a\",\"address\":\"b\"}]}",
                        "duplicate record"),
                Arguments.of(
                        "unknown namespace member",
                        "registry.json",
                        "{\"namespaces\":[{\"name\":\"a\",\"members\":[\"missing\"]}]}",
                        "invalid namespace graph"),
                Arguments.of("no records", "registry.json", "{}", "no records to import"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidSources")
    @DisplayName("An invalid source never produces a database")
    void shouldRejectInvalidSource(String scenario, String file, String content, String diagnostic) throws Exception {
        Path source = Files.writeString(temporaryDirectory.resolve(file), content);

        ImportResult rejected = runImporter(temporaryDirectory);

        assertThat(rejected.exitCode()).as(rejected.output()).isNotZero();
        assertThat(rejected.output()).contains(diagnostic);
        assertThat(source).hasContent(content);
        try (Stream<Path> files = Files.list(temporaryDirectory)) {
            assertThat(files).containsExactly(source);
        }
    }

    private static Map<String, String> jsonFiles(Path directory) throws Exception {
        Map<String, String> contents = new TreeMap<>();
        for (File file : directory.toFile().listFiles((parent, name) -> name.endsWith(".json"))) {
            contents.put(file.getName(), Files.readString(file.toPath()));
        }
        return contents;
    }

    private ImportResult runImporter(Path directory, String... options) throws Exception {
        List<String> command = new ArrayList<>(List.of(importer.toString(), directory.toString()));
        command.addAll(List.of(options));
        // The importer prints at most one short diagnostic, so the pipe cannot fill before it exits.
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        if (!process.waitFor(EXIT_TIMEOUT.toSeconds(), TimeUnit.SECONDS)) {
            process.destroyForcibly().waitFor();
            throw new IllegalStateException("wanaku-import did not exit within " + EXIT_TIMEOUT);
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new ImportResult(process.exitValue(), output);
    }

    private record ImportResult(int exitCode, String output) {}
}
