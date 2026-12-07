package ai.wanaku.test.governance;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import ai.wanaku.test.client.EvaluatorClient;
import ai.wanaku.test.config.TestConfiguration;
import ai.wanaku.test.managers.MockMcpServerManager;
import ai.wanaku.test.utils.PortUtils;
import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

class EvaluatorAuthorizedScopeITCase extends GovernanceTestBase {

    private static final String OWNER = "scope-owner";
    private static final String OTHER = "scope-other";
    private static final String CONVERSATION = "wk-shared-scope";
    private static final String OWNER_TEXT = "owner conversation marker";
    private static final String OTHER_TEXT = "other peer conversation marker";
    private static final String ANONYMOUS_TEXT = "anonymous conversation marker";
    private static final String FOREIGN_TOOL = "capture_isolated_tool";
    private static final String SHARED_TOOL = "scope_shared_tool";
    private static final String OWNER_DESCRIPTION = "Records owner scope";
    private static final String FOREIGN_DESCRIPTION = "Foreign namespace duplicate";
    private static final String SHARED_TOOL_PROPERTY = "capture.scope-shared-tool";
    private static final List<String> OWNER_TOOLS = List.of(
            CAPTURE_TOOL,
            SHARED_TOOL,
            "capture_typed_tool",
            "capture_structured_tool",
            "capture_error_tool",
            "capture_star*tool",
            "capture_question?tool");
    private static final char[] STORE_PASSWORD = "fixture".toCharArray();

    @TempDir
    Path files;

    private int secureMcpPort;
    private int mcpWithoutGrantsPort;
    private int inferencePort;
    private String ownerDigest;
    private String otherDigest;

    private static final String EXTERNAL_AUTHORIZATION_BINARY = "wanaku.test.server.external-authorization-binary";

    @Override
    protected void checkAdditionalRequirements(TestConfiguration config) {
        String binary = System.getProperty(EXTERNAL_AUTHORIZATION_BINARY);
        assumeThat(binary)
                .as("Evaluator scope requires the test server adapter (set -D%s)", EXTERNAL_AUTHORIZATION_BINARY)
                .isNotBlank();
        assertThat(Files.isExecutable(Path.of(binary)))
                .as("Executable test server adapter")
                .isTrue();
    }

    @Override
    protected void configureGovernedServer(TestConfiguration.Builder builder) {
        builder.serverBinaryPath(Path.of(System.getProperty(EXTERNAL_AUTHORIZATION_BINARY)));
    }

    @Test
    void evaluatorUsesOnlyCatalogAndHistoryAuthorizedForTheRequest() throws Exception {
        createCertificates();
        ownerDigest = digest("owner");
        otherDigest = digest("other");
        int[] listenerPorts = PortUtils.findAvailablePorts(3);
        secureMcpPort = listenerPorts[0];
        inferencePort = listenerPorts[1];
        mcpWithoutGrantsPort = listenerPorts[2];
        startGovernedServer(GovernancePolicies.policy(), GovernancePolicies.enforce("allow"));
        registerCaptureForward(OWNER);
        registerLabeledCaptureForward(
                OTHER,
                Map.of(),
                startAdditionalCaptureServer(additional -> additional.addSystemProperty(SHARED_TOOL_PROPERTY, "true")));
        registerEvaluator();
        llmStub.respondWithContent("[]");

        try (HttpClient owner = client("owner");
                HttpClient other = client("other");
                HttpClient anonymous = client(null)) {
            capture(owner, OWNER_TEXT);
            capture(other, OTHER_TEXT);
            capture(anonymous, ANONYMOUS_TEXT);

            String secureMcp = "https://localhost:" + secureMcpPort;
            // The action checks its host imports before proposing the shared and foreign-only tools.
            llmStub.respondWithContent("[\"" + SHARED_TOOL + "\",\"" + FOREIGN_TOOL + "\"]");
            JsonNode filteredTools = assertList(owner, secureMcp, OWNER, List.of(SHARED_TOOL));
            assertThat(filteredTools.get(0).path("description").asText()).isEqualTo(OWNER_DESCRIPTION);
            assertThat(llmStub.getLastPrompt())
                    .contains("- " + SHARED_TOOL + ": " + OWNER_DESCRIPTION, OWNER_TEXT)
                    .doesNotContain(FOREIGN_TOOL, FOREIGN_DESCRIPTION, OTHER_TEXT, ANONYMOUS_TEXT);

            llmStub.respondWithContent("[]");
            assertList(other, secureMcp, OWNER, OWNER_TOOLS);
            assertThat(llmStub.getLastPrompt())
                    .contains("- " + CAPTURE_TOOL + ":", OTHER_TEXT)
                    .doesNotContain(FOREIGN_TOOL, OWNER_TEXT, ANONYMOUS_TEXT);

            assertList(owner, secureMcp, OTHER, List.of(SHARED_TOOL, FOREIGN_TOOL));
            assertThat(llmStub.getLastPrompt())
                    .contains("- " + FOREIGN_TOOL + ":", "- " + SHARED_TOOL + ": " + FOREIGN_DESCRIPTION)
                    .doesNotContain(
                            OWNER_DESCRIPTION,
                            CAPTURE_TOOL,
                            "## Conversation Context",
                            OWNER_TEXT,
                            OTHER_TEXT,
                            ANONYMOUS_TEXT);

            assertList(owner, "https://localhost:" + mcpWithoutGrantsPort, OWNER, OWNER_TOOLS);
            assertThat(llmStub.getLastPrompt())
                    .doesNotContain(
                            "## Available Tools", "## Conversation Context", OWNER_TEXT, OTHER_TEXT, ANONYMOUS_TEXT);

            int calls = llmStub.getCallCount();
            assertDenied(list(other, secureMcp, OTHER));
            assertDenied(list(anonymous, secureMcp, OWNER));
            assertThat(llmStub.getCallCount()).isEqualTo(calls);
        }
    }

    @Override
    protected void configureCaptureServer(MockMcpServerManager capture) {
        capture.addSystemProperty(SHARED_TOOL_PROPERTY, "true");
    }

    @Override
    protected void configurePipeline(Path pipeline) throws IOException {
        String original = Files.readString(pipeline);
        String listeners = listener("scoped_mcp", secureMcpPort, "scoped_mcp")
                + listener("scoped_inference", inferencePort, "scoped_inference")
                + listener("mcp_without_grants", mcpWithoutGrantsPort, "mcp_router");
        String chains =
                """
                  - name: scoped_mcp
                    filters:
                      - filter: mcp
                      - filter: wanaku_mcp_id
                      - filter: wanaku_namespace
                      - filter: test_namespace_grants
                        grants:
                          "%s": [%s, %s]
                          "%s": [%s]
                      - filter: wanaku_namespace_authorization
                      - filter: wanaku_action_policy
                      - filter: wanaku_evaluator
                      - filter: wanaku_tool_list
                  - name: scoped_inference
                    filters:
                      - filter: test_namespace_grants
                        grants:
                          "%s": [%s]
                          "%s": [%s]
                      - filter: wanaku_intercept
                        conversation_namespace: %s
                      - filter: router
                        routes:
                          - path_prefix: "/"
                            cluster: inference
                      - filter: load_balancer
                        clusters:
                          - name: inference
                            endpoints: ["%s"]
                """
                        .formatted(
                                ownerDigest,
                                OWNER,
                                OTHER,
                                otherDigest,
                                OWNER,
                                ownerDigest,
                                OWNER,
                                otherDigest,
                                OWNER,
                                OWNER,
                                URI.create(llmStub.getConnectionUrl()).getAuthority());
        String configured = original.replace("listeners:\n", "listeners:\n" + listeners)
                .replace("filter_chains:\n", "filter_chains:\n" + chains);
        // The A2A harness already enables loopback upstreams in the generated pipeline.
        if (!server.getConfig().isA2aEnabled()) {
            configured = configured.replace(
                    "  skip_pipeline_validation: true",
                    "  skip_pipeline_validation: true\n  allow_private_endpoints: true\n  allow_private_upstreams: true");
        }
        Files.writeString(pipeline, configured);
    }

    private String listener(String name, int port, String chain) {
        return """
                  - name: %s
                    address: "127.0.0.1:%d"
                    filter_chains: [%s]
                    tls:
                      certificates:
                        - cert_path: "%s"
                          key_path: "%s"
                          default: true
                      client_cert_mode: request
                      client_ca:
                        ca_path: "%s"
                """
                .formatted(
                        name,
                        port,
                        chain,
                        files.resolve("server.crt"),
                        files.resolve("server.key"),
                        files.resolve("ca.crt"));
    }

    private void registerEvaluator() throws IOException {
        Path processor;
        try (var resource = getClass().getResourceAsStream("/evaluator-authorized-scope/scoped-reads.wat")) {
            assertThat(resource).isNotNull();
            processor = files.resolve("scoped-reads.wat");
            Files.copy(resource, processor);
        }
        var response = new EvaluatorClient(server.getBaseUrl(), null)
                .updateEvaluators(EvaluatorConfigs.llm("scoped-catalog", "tools/list", null, "filter", processor, null)
                        .toString());
        assertThat(response.statusCode())
                .as("Register evaluator: %s", response.body())
                .isEqualTo(200);
    }

    private void capture(HttpClient http, String text) throws Exception {
        var body = MAPPER.createObjectNode();
        var messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", CONVERSATION);
        messages.addObject().put("role", "user").put("content", text);
        var request = HttpRequest.newBuilder(URI.create("https://localhost:" + inferencePort + "/v1/chat/completions"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        assertThat(http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode())
                .isEqualTo(200);
    }

    private JsonNode list(HttpClient http, String baseUrl, String namespace) throws Exception {
        var body = MAPPER.createObjectNode()
                .put("jsonrpc", "2.0")
                .put("id", "scoped-list")
                .put("method", "tools/list");
        body.putObject("params").putObject("arguments").put("x-request-id", CONVERSATION);
        return AuditRequests.send(http, baseUrl, namespace, body, CONVERSATION);
    }

    private JsonNode assertList(HttpClient http, String baseUrl, String namespace, List<String> expectedTools)
            throws Exception {
        int calls = llmStub.getCallCount();
        JsonNode response = list(http, baseUrl, namespace);
        JsonNode tools = response.path("result").path("tools");
        assertThat(tools.findValuesAsText("name"))
                .as("Tool discovery response: %s", response)
                .containsExactlyInAnyOrderElementsOf(expectedTools);
        assertThat(llmStub.getCallCount()).isEqualTo(calls + 1);
        return tools;
    }

    private void assertDenied(JsonNode response) {
        JsonNode error = response.path("error");
        assertThat(List.of(error.path("code").asInt(), error.path("message").asText()))
                .as("JSON-RPC denial: %s", response)
                .containsExactly(-32001, "namespace access denied");
    }

    private void createCertificates() throws Exception {
        generateKey("ca", "bc=ca:true");
        keytool("ca", "-exportcert", "-rfc", "-file", "ca.crt");
        issueCertificate("server", "eku=serverAuth", "san=dns:localhost");
        issueCertificate("owner", "eku=clientAuth");
        issueCertificate("other", "eku=clientAuth");

        KeyStore serverKeys = loadStore("server");
        Files.writeString(
                files.resolve("server.key"),
                """
                -----BEGIN PRIVATE KEY-----
                %s
                -----END PRIVATE KEY-----
                """
                        .formatted(Base64.getMimeEncoder(64, new byte[] {'\n'})
                                .encodeToString(serverKeys
                                        .getKey("server", STORE_PASSWORD)
                                        .getEncoded())));
    }

    private void generateKey(String name, String extension) throws Exception {
        keytool(
                name,
                "-genkeypair",
                "-keyalg",
                "RSA",
                "-keysize",
                "2048",
                "-dname",
                "CN=" + name,
                "-validity",
                "2",
                "-ext",
                extension);
    }

    private void issueCertificate(String name, String... extensions) throws Exception {
        generateKey(name, "bc=ca:false");
        keytool(name, "-certreq", "-file", name + ".csr");
        var signing = new ArrayList<>(
                List.of("-gencert", "-rfc", "-validity", "2", "-infile", name + ".csr", "-outfile", name + ".crt"));
        for (String extension : extensions) {
            signing.addAll(List.of("-ext", extension));
        }
        keytool("ca", signing.toArray(String[]::new));
        keytool(name, "-importcert", "-alias", "test-ca", "-file", "ca.crt", "-noprompt");
        keytool(name, "-importcert", "-file", name + ".crt", "-noprompt");
    }

    private void keytool(String store, String... args) throws Exception {
        var command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-keystore",
                store + ".p12",
                "-storetype",
                "PKCS12",
                "-storepass",
                new String(STORE_PASSWORD)));
        if (!List.of(args).contains("-alias")) {
            command.addAll(List.of("-alias", store));
        }
        command.addAll(List.of(args));
        Path log = files.resolve("keytool.log");
        Process process = new ProcessBuilder(command)
                .directory(files.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("Keytool fixture generation timed out");
        }
        assertThat(process.exitValue())
                .as("Keytool output: %s", Files.readString(log))
                .isZero();
    }

    private KeyStore loadStore(String name) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var stream = Files.newInputStream(files.resolve(name + ".p12"))) {
            store.load(stream, STORE_PASSWORD);
        }
        return store;
    }

    private String digest(String name) throws Exception {
        return HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(loadStore(name).getCertificate(name).getEncoded()));
    }

    private HttpClient client(String name) throws Exception {
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("test-ca", loadStore("ca").getCertificate("ca"));
        var trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManagers.init(trust);

        KeyManager[] keys = new KeyManager[0];
        if (name != null) {
            var keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManagers.init(loadStore(name), STORE_PASSWORD);
            keys = keyManagers.getKeyManagers();
        }
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keys, trustManagers.getTrustManagers(), null);
        return HttpClient.newBuilder()
                .sslContext(tls)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }
}
