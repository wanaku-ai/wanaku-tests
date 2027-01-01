package ai.wanaku.test.governance;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import ai.wanaku.test.config.TestConfiguration;
import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

/** Covers the router-side progress record that the admin UI polls during a Patronus installation. */
class PatronusInstallProgressITCase extends GovernanceTestBase {

    private static final String WOLF = "wolf-defender";
    private static final String TIGER = "tiger-guard";
    // The server names the directory after the model and its pinned Hugging Face revision.
    private static final String WOLF_DIRECTORY = WOLF + "-1e522b77a5ed1e9360feaef583f5a5533fd8278d";
    private static final long MODEL_BYTES = 563_140_601L;
    private static final long TOTAL_BYTES = MODEL_BYTES + 34_363_188L;

    private static final String API = "/api/v1/evaluators/patronus";
    private static final String PROGRESS = API + "/install";
    private static final Duration MANAGEMENT_TIMEOUT = Duration.ofSeconds(30);
    // Hashing the model with a debug server build is slow.
    private static final Duration VERIFY_TIMEOUT = Duration.ofMinutes(3);
    // The server allows ten minutes for each of the two pinned artifacts.
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofMinutes(21);

    // HTTP/1.1 makes a cancelled request close its connection.
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Override
    protected void checkAdditionalRequirements(TestConfiguration config) {
        if (!"true".equals(System.getenv("PATRONUS_INSTALL_PROGRESS_CAPABLE"))) {
            LOG.warn("Patronus progress tests require PATRONUS_INSTALL_PROGRESS_CAPABLE=true and PATRONUS_WOLF_DIR");
        }
        assumeThat(System.getenv("PATRONUS_INSTALL_PROGRESS_CAPABLE"))
                .as("The source build exposes the Patronus installation progress API")
                .isEqualTo("true");
        assertThat(System.getenv("PATRONUS_WOLF_DIR")).as("PATRONUS_WOLF_DIR").isNotBlank();
    }

    @BeforeEach
    void startServer() throws Exception {
        // Progress belongs to the server process, so each test needs a new one.
        startGovernedServer(
                GovernancePolicies.policy(), GovernancePolicies.posture("enforce", "allow", "deny", "basic", null));
    }

    @AfterEach
    void closeHttpClient() {
        http.shutdownNow();
    }

    @Test
    void reportsIdleUntilTheRouterAdmitsAnInstallation() throws Exception {
        JsonNode idle = MAPPER.readTree("{\"stage\":\"idle\",\"downloaded_bytes\":0,\"total_bytes\":0}");

        HttpResponse<String> response = send(request(PROGRESS).GET().build());
        assertThat(data(response)).isEqualTo(idle);
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");

        setDownloads(false);
        assertThat(send(install(WOLF, MANAGEMENT_TIMEOUT)).statusCode()).isEqualTo(403);
        assertThat(progress()).as("Progress after a refused install").isEqualTo(idle);
    }

    @Test
    void keepsTheFailureUntilTheNextInstallationReplacesIt() throws Exception {
        Path installed = Files.createDirectories(
                server.getPersistDirectory().toRealPath().resolve("patronus").resolve(WOLF_DIRECTORY));
        // A wrong size makes the router reject the installed pair without a download.
        Files.writeString(installed.resolve("model.onnx"), "not the pinned model");
        setDownloads(true);

        assertThat(send(install(WOLF, VERIFY_TIMEOUT)).statusCode()).isEqualTo(502);
        // Equality also proves that the response has no error details and no model directory.
        JsonNode failed =
                MAPPER.readTree("{\"model\":\"%s\",\"stage\":\"failed\",\"downloaded_bytes\":0,\"total_bytes\":%d}"
                        .formatted(WOLF, TOTAL_BYTES));
        assertThat(progress()).isEqualTo(failed);

        setDownloads(false);
        assertThat(send(install(TIGER, MANAGEMENT_TIMEOUT)).statusCode()).isEqualTo(403);
        assertThat(progress()).as("Progress after a refused install").isEqualTo(failed);

        Path assets = Path.of(System.getenv("PATRONUS_WOLF_DIR")).toAbsolutePath();
        Files.delete(installed.resolve("model.onnx"));
        for (String artifact : List.of("model.onnx", "tokenizer.json")) {
            Files.createSymbolicLink(installed.resolve(artifact), assets.resolve(artifact));
        }
        setDownloads(true);
        JsonNode result = data(send(install(WOLF, VERIFY_TIMEOUT)));
        assertThat(result.path("model_dir").asText()).isEqualTo(installed.toString());

        JsonNode succeeded = progress();
        assertThat(succeeded.path("stage").asText()).isEqualTo("succeeded");
        assertThat(succeeded.path("model").asText()).isEqualTo(WOLF);
        assertThat(succeeded.path("model_dir").asText()).isEqualTo(installed.toString());
        assertThat(succeeded.path("downloaded_bytes").asLong())
                .as("Verifying installed files downloads nothing")
                .isZero();
        assertThat(succeeded.path("total_bytes").asLong()).isEqualTo(TOTAL_BYTES);
    }

    @Test
    @Timeout(value = 24, unit = TimeUnit.MINUTES)
    void followsADownloadAfterTheInstallClientDisconnects() throws Exception {
        setDownloads(true);
        var installation = http.sendAsync(install(WOLF, DOWNLOAD_TIMEOUT), HttpResponse.BodyHandlers.ofString());

        List<JsonNode> snapshots = new ArrayList<>();
        Awaitility.await("first downloaded bytes")
                .atMost(Duration.ofMinutes(2))
                .pollInterval(Duration.ofMillis(100))
                .until(() -> {
                    JsonNode current = progress();
                    if (!"idle".equals(current.path("stage").asText())) {
                        snapshots.add(current);
                    }
                    return installation.isDone()
                            || current.path("downloaded_bytes").asLong() > 0;
                });
        JsonNode downloading = snapshots.getLast();
        assertThat(downloading.path("stage").asText())
                .as("Progress during the download: %s", downloading)
                .isEqualTo("downloading_model");

        assertThat(send(install(TIGER, MANAGEMENT_TIMEOUT)).statusCode())
                .as("Concurrent install")
                .isEqualTo(409);
        assertThat(installation.cancel(true))
                .as("The client disconnects before the router answers")
                .isTrue();

        // Each snapshot must also describe the Wolf installation, so the refused one cannot replace it.
        Awaitility.await("installation result")
                .atMost(DOWNLOAD_TIMEOUT)
                .pollInterval(Duration.ofMillis(250))
                .until(() -> {
                    JsonNode current = progress();
                    snapshots.add(current);
                    return Set.of("succeeded", "failed")
                            .contains(current.path("stage").asText());
                });

        long previousBytes = 0;
        for (JsonNode snapshot : snapshots) {
            assertConsistent(snapshot);
            long bytes = snapshot.path("downloaded_bytes").asLong();
            assertThat(bytes).as("Bytes never decrease: %s", snapshot).isGreaterThanOrEqualTo(previousBytes);
            previousBytes = bytes;
        }
        // The tokenizer is small, so its download can finish between two polls.
        assertThat(snapshots)
                .extracting(snapshot -> snapshot.path("stage").asText())
                .contains("downloading_model", "verifying");

        JsonNode succeeded = snapshots.getLast();
        assertThat(succeeded.path("stage").asText()).isEqualTo("succeeded");
        Path modelDir = Path.of(succeeded.path("model_dir").asText());
        assertThat(modelDir)
                .isEqualTo(server.getPersistDirectory()
                        .toRealPath()
                        .resolve("patronus")
                        .resolve(WOLF_DIRECTORY));
        assertThat(modelDir.resolve("model.onnx")).hasSize(MODEL_BYTES);
        assertThat(modelDir.resolve("tokenizer.json")).hasSize(TOTAL_BYTES - MODEL_BYTES);
    }

    @Test
    void publishesTheProgressContractInOpenApi() throws Exception {
        HttpResponse<String> response = send(request("/openapi.json").GET().build());
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode document = MAPPER.readTree(response.body());

        JsonNode operation = document.required("paths").required(PROGRESS);
        assertThat(operation.fieldNames()).toIterable().containsExactly("get");
        assertThat(operation
                        .at("/get/responses/200/content/application~1json/schema/$ref")
                        .asText())
                .isEqualTo("#/components/schemas/WanakuResponse_PatronusInstallProgress");

        JsonNode schemas = document.at("/components/schemas");
        assertThat(schemas.at("/PatronusInstallProgress/required"))
                .extracting(JsonNode::asText)
                .containsExactlyInAnyOrder("stage", "downloaded_bytes", "total_bytes");
        assertThat(schemas.at("/PatronusInstallStage/enum"))
                .extracting(JsonNode::asText)
                .containsExactlyInAnyOrder(
                        "idle", "downloading_model", "downloading_tokenizer", "verifying", "succeeded", "failed");
    }

    /** Checks that the model, the stage, the byte counts and the model directory agree in one response. */
    private static void assertConsistent(JsonNode snapshot) {
        assertThat(snapshot.path("model").asText()).as("Model in %s", snapshot).isEqualTo(WOLF);
        assertThat(snapshot.path("total_bytes").asLong())
                .as("Total in %s", snapshot)
                .isEqualTo(TOTAL_BYTES);
        String stage = snapshot.path("stage").asText();
        assertThat(snapshot.has("model_dir"))
                .as("Only a successful installation has a directory: %s", snapshot)
                .isEqualTo("succeeded".equals(stage));

        var bytes = assertThat(snapshot.path("downloaded_bytes").asLong()).as("Bytes in %s", snapshot);
        switch (stage) {
            case "downloading_model" -> bytes.isBetween(0L, MODEL_BYTES);
            case "downloading_tokenizer" -> bytes.isBetween(MODEL_BYTES, TOTAL_BYTES);
            // The router verifies each file after its download. Zero is the state before the first download.
            case "verifying" -> bytes.isIn(0L, MODEL_BYTES, TOTAL_BYTES);
            case "succeeded" -> bytes.isEqualTo(TOTAL_BYTES);
            default -> throw new AssertionError("Unexpected stage in " + snapshot);
        }
    }

    private JsonNode progress() throws Exception {
        return data(send(request(PROGRESS).GET().build()));
    }

    private void setDownloads(boolean enabled) throws Exception {
        data(send(request(API + "/downloads")
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"enabled\":" + enabled + "}"))
                .build()));
    }

    private HttpRequest install(String model, Duration timeout) {
        return request(API + "/models/" + model + "/install")
                .timeout(timeout)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(server.getBaseUrl() + path)).timeout(MANAGEMENT_TIMEOUT);
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode data(HttpResponse<String> response) throws Exception {
        assertThat(response.statusCode())
                .as("Patronus management response: %s", response.body())
                .isEqualTo(200);
        return MAPPER.readTree(response.body()).path("data");
    }
}
