package ai.wanaku.test.router;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ai.wanaku.test.WanakuTestConstants;
import ai.wanaku.test.client.RawMcpClient;
import ai.wanaku.test.config.TestConfiguration;
import ai.wanaku.test.managers.WanakuServerManager;
import ai.wanaku.test.utils.HealthCheckUtils;
import ai.wanaku.test.utils.PortUtils;

import static org.awaitility.Awaitility.await;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

@Timeout(120)
class StartupBoundaryITCase {
    private static final Logger LOG = LoggerFactory.getLogger(StartupBoundaryITCase.class);
    private static final String AUTH_BOUNDARY_ENV = "WANAKU_AUTH_BOUNDARY";
    private static final String NON_LOOPBACK = "unacknowledged_non_loopback";
    private static final String HOSTNAME = "unacknowledged_hostname_bind";
    private static final String INVALID_ADDRESS = "invalid_listener_address";
    private static final String WILDCARD_CORS = "wildcard_cors_with_trusted_proxy";
    private static final String RESTRICTED_ORIGIN = "https://client.example";
    private static final String MANAGEMENT = "wanaku-management";
    private static final String UNDECLARED_BOUNDARY = "listeners without a declared authentication boundary";
    private static final String DEVELOPMENT = "public_unauthenticated_dev";
    private static final Duration EXIT_TIMEOUT = Duration.ofSeconds(30);
    private static final Map<String, String> EMBEDDED_LISTENERS = Map.of(
            "WANAKU_MGMT_LISTEN", MANAGEMENT,
            "WANAKU_MCP_LISTEN", "mcp",
            "WANAKU_INFERENCE_LISTEN", "inference",
            "WANAKU_A2A_LISTEN", "a2a");

    private static TestConfiguration config;
    private WanakuServerManager server;

    @BeforeAll
    static void requireStartupBoundarySupport() throws IOException {
        config = TestConfiguration.fromSystemProperties().toBuilder()
                .a2aEnabled(false)
                .build();
        Path binary = config.getServerBinaryPath();
        boolean binaryAvailable = binary != null && Files.isExecutable(binary);
        if (!binaryAvailable) {
            LOG.warn("Skipping startup boundary checks: Wanaku binary unavailable at {}", config.getServerBinaryPath());
        }
        assumeThat(binaryAvailable)
                .as("A managed Wanaku server binary is required")
                .isTrue();

        boolean supportsAuthBoundary = containsBoundarySetting(binary);
        if (!supportsAuthBoundary) {
            LOG.warn("Skipping startup boundary checks: Wanaku binary at {} predates {}", binary, AUTH_BOUNDARY_ENV);
        }
        assumeThat(supportsAuthBoundary)
                .as("Wanaku binary must support %s", AUTH_BOUNDARY_ENV)
                .isTrue();
    }

    private static boolean containsBoundarySetting(Path binary) throws IOException {
        // Check the parser's environment key independently of the diagnostic output under test.
        // Latin-1 preserves ASCII strings in the native executable and permits a bounded scan.
        try (var reader = Files.newBufferedReader(binary, StandardCharsets.ISO_8859_1)) {
            char[] buffer = new char[8192];
            String overlap = "";
            int count;
            while ((count = reader.read(buffer)) != -1) {
                String chunk = overlap + new String(buffer, 0, count);
                if (chunk.contains(AUTH_BOUNDARY_ENV)) {
                    return true;
                }
                overlap = chunk.substring(Math.max(0, chunk.length() - AUTH_BOUNDARY_ENV.length() + 1));
            }
            return false;
        }
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop();
        }
    }

    @ParameterizedTest(name = "boundary: \"{0}\"")
    @ValueSource(strings = {"", "true", "TRUSTED_PROXY"})
    void exposedListenersWithoutKnownBoundaryStopStartup(String boundary) throws Exception {
        prepareExposedServer(boundary, "*");

        String management = "0.0.0.0:" + server.getHttpPort();
        String mcp = "0.0.0.0:" + server.getMcpPort();
        assertThat(refusedStartupMessage("startup-boundary-unknown"))
                .contains(MANAGEMENT + " (" + management + ")", "mcp (" + mcp + ")")
                .contains(AUTH_BOUNDARY_ENV, "trusted_proxy", DEVELOPMENT);
        assertDiagnostic(NON_LOOPBACK, MANAGEMENT, management);
        assertDiagnostic(NON_LOOPBACK, "mcp", mcp);
        assertThat(diagnostics()).hasSize(2);
    }

    @Test
    void exposedCustomPipelineListenerStopsStartupAlthoughManagementIsLoopback() throws Exception {
        server = new WanakuServerManager(config);
        server.prepare();
        server.addEnvironmentVariable(AUTH_BOUNDARY_ENV, "");
        String exposed = "0.0.0.0:" + server.getMcpPort();
        Files.writeString(server.getPipelineConfigFile(), staticPipeline(exposed, RESTRICTED_ORIGIN));

        assertThat(refusedStartupMessage("startup-boundary-custom-pipeline"))
                .contains("static-http (" + exposed + ")")
                .doesNotContain(MANAGEMENT);
    }

    @Test
    void undeclaredLocalhostBindStopsStartupBecauseNamesAreNotResolved() throws Exception {
        server = new WanakuServerManager(config);
        server.prepare();
        server.addEnvironmentVariable(AUTH_BOUNDARY_ENV, "");
        String hostname = "localhost:" + server.getHttpPort();
        server.addEnvironmentVariable("WANAKU_MGMT_LISTEN", hostname);

        assertThat(refusedStartupMessage("startup-boundary-hostname")).contains(MANAGEMENT + " (" + hostname + ")");
        assertDiagnostic(HOSTNAME, MANAGEMENT, hostname);
        assertThat(diagnostics()).hasSize(1);
    }

    @Test
    void declaredLocalhostBindStartsWithoutWarnings() throws IOException {
        server = new WanakuServerManager(config) {
            @Override
            protected boolean performHealthCheck() {
                // Wanaku and the JVM may resolve localhost in different orders.
                String endpoint = ":" + getHttpPort() + WanakuTestConstants.SERVER_HEALTH_PATH;
                await().atMost(config.getDefaultTimeout())
                        .until(() -> HealthCheckUtils.checkHealth("http://127.0.0.1" + endpoint)
                                || HealthCheckUtils.checkHealth("http://[::1]" + endpoint));
                return true;
            }
        };
        server.prepare();
        server.addEnvironmentVariable(AUTH_BOUNDARY_ENV, DEVELOPMENT);
        server.addEnvironmentVariable("WANAKU_MGMT_LISTEN", "localhost:" + server.getHttpPort());
        server.start("startup-boundary-declared-hostname");

        assertThat(diagnostics()).isEmpty();
    }

    @Test
    void embeddedDefaultListenersAreLoopbackAndNeedNoDeclaration() throws Exception {
        server = new EmbeddedPipelineServer(config);
        server.prepare();
        // The default ports are fixed and can be in use. An invalid wanaku.yaml stops the server after
        // the listener check and before it opens a socket.
        Files.writeString(server.getWanakuConfigFile(), "- not-a-mapping\n");

        assertThat(rejectedStartupLog("startup-boundary-embedded-defaults"))
                .contains("wanaku configuration must be a YAML mapping")
                .doesNotContain(UNDECLARED_BOUNDARY);
    }

    @Test
    void embeddedListenVariablesMoveEveryListenerWithoutDeclarationOnLoopback() throws Exception {
        Map<String, String> addresses = prepareEmbeddedServer("127.0.0.1");
        server.start("startup-boundary-embedded-loopback");

        assertThat(diagnostics()).isEmpty();
        assertEmbeddedListenersAnswer(addresses);
    }

    @ParameterizedTest
    @ValueSource(strings = {"WANAKU_MGMT_LISTEN", "WANAKU_MCP_LISTEN", "WANAKU_INFERENCE_LISTEN", "WANAKU_A2A_LISTEN"})
    void oneExposedEmbeddedListenerStopsStartup(String exposedVariable) throws Exception {
        Map<String, String> addresses = prepareEmbeddedServer("127.0.0.1");
        String exposed = "0.0.0.0:" + port(addresses.get(exposedVariable));
        server.addEnvironmentVariable(exposedVariable, exposed);
        String listener = EMBEDDED_LISTENERS.get(exposedVariable);

        String refusal = refusedStartupMessage("startup-boundary-embedded-" + listener);
        assertThat(refusal).contains(listener + " (" + exposed + ")");
        // The message names only the exposed listener. The embedded pipeline queues its log, so the
        // warnings can be lost when the server exits.
        assertThat(refusal).containsOnlyOnce("0.0.0.0:");
    }

    @Test
    void containerImageListenAddressesNeedDeclaration() throws Exception {
        Map<String, String> addresses = prepareEmbeddedServer("0.0.0.0");

        String refusal = refusedStartupMessage("startup-boundary-container-undeclared");
        EMBEDDED_LISTENERS.forEach(
                (variable, listener) -> assertThat(refusal).contains(listener + " (" + addresses.get(variable) + ")"));
    }

    @Test
    void containerImageListenAddressesStartWithDevelopmentDeclaration() throws Exception {
        Map<String, String> addresses = prepareEmbeddedServer("0.0.0.0");
        server.addEnvironmentVariable(AUTH_BOUNDARY_ENV, DEVELOPMENT);
        server.start("startup-boundary-container-declared");

        assertThat(diagnostics()).isEmpty();
        assertEmbeddedListenersAnswer(addresses);
    }

    @Test
    void importCommandNeedsNoDeclarationBecauseItOpensNoListener() throws Exception {
        server = new WanakuServerManager(config) {
            @Override
            protected List<String> buildCommand() {
                return List.of(
                        getExecutablePath().toAbsolutePath().toString(),
                        "import",
                        getPersistDirectory().toString());
            }
        };
        server.prepare();
        server.addEnvironmentVariable(AUTH_BOUNDARY_ENV, "");
        server.addEnvironmentVariable("WANAKU_MGMT_LISTEN", "0.0.0.0:" + server.getHttpPort());
        Files.writeString(
                server.getPersistDirectory().resolve("registry.json"), "{\"namespaces\":[{\"name\":\"imported\"}]}");

        int exitCode = server.startExpectingExit("startup-boundary-import", EXIT_TIMEOUT);

        assertThat(exitCode)
                .as("Import log:%n%s", Files.readString(server.getLogFile().toPath()))
                .isZero();
        assertThat(server.getPersistDirectory().resolve("wanaku.redb")).isNotEmptyFile();
    }

    @Test
    void developmentDeclarationAcknowledgesExposureEvenWithWildcardCors() throws IOException {
        prepareExposedServer(DEVELOPMENT, "*");
        server.start("startup-boundary-development");

        assertThat(diagnostics()).isEmpty();
    }

    @Test
    void trustedProxyWarnsForManagementAndPipelineCorsWithoutRejectingStartup() throws IOException {
        prepareExposedServer("trusted_proxy", "*");
        server.start("startup-boundary-proxy");

        assertDiagnostic(WILDCARD_CORS, MANAGEMENT, "0.0.0.0:" + server.getHttpPort());
        assertDiagnostic(WILDCARD_CORS, "mcp", "0.0.0.0:" + server.getMcpPort());
        assertThat(diagnostics()).hasSize(2);
    }

    @Test
    void trustedProxyDetectsWildcardInCustomStaticResponseWithRestrictedEnvironmentOrigin() throws IOException {
        prepareExposedServer("trusted_proxy", RESTRICTED_ORIGIN);
        String loopback = "127.0.0.1:" + server.getMcpPort();
        Files.writeString(server.getPipelineConfigFile(), staticPipeline(loopback, "*"));
        server.start("startup-boundary-static-cors");

        assertDiagnostic(WILDCARD_CORS, "static-http", loopback);
        assertThat(diagnostics()).hasSize(1);
    }

    @Test
    void trustedProxyIgnoresWildcardInUnrelatedStaticResponseHeader() throws IOException {
        prepareExposedServer("trusted_proxy", RESTRICTED_ORIGIN);
        String loopback = "127.0.0.1:" + server.getMcpPort();
        Files.writeString(server.getPipelineConfigFile(), staticPipeline(loopback, RESTRICTED_ORIGIN));
        server.start("startup-boundary-static-restricted");

        assertThat(diagnostics()).isEmpty();
    }

    @Test
    void trustedProxyStillReportsMalformedHostnamePort() throws IOException {
        server = new WanakuServerManager(config) {
            @Override
            protected boolean performHealthCheck() {
                // The startup diagnostic precedes socket binding. The malformed listener cannot
                // serve requests, so wait for the end of bootstrap setup instead of HTTP health.
                await().atMost(config.getDefaultTimeout())
                        .until(() -> Files.readString(getLogFile().toPath()).contains("starting wanaku server"));
                return true;
            }
        };
        server.prepare();
        server.addEnvironmentVariable(AUTH_BOUNDARY_ENV, "trusted_proxy");
        server.addEnvironmentVariable("WANAKU_CORS_ORIGIN", RESTRICTED_ORIGIN);
        String malformed = "localhost:65536";
        server.addEnvironmentVariable("WANAKU_MGMT_LISTEN", malformed);
        server.start("startup-boundary-invalid-address");

        assertDiagnostic(INVALID_ADDRESS, MANAGEMENT, malformed);
        assertThat(diagnostics()).noneMatch(line -> line.contains(HOSTNAME));
    }

    /** Binds the management API and the custom MCP pipeline to all interfaces. */
    private void prepareExposedServer(String boundary, String origin) throws IOException {
        server = new WanakuServerManager(config);
        server.prepare();
        server.addEnvironmentVariable("WANAKU_MGMT_LISTEN", "0.0.0.0:" + server.getHttpPort());
        Path pipeline = server.getPipelineConfigFile();
        String mcpPort = ":" + server.getMcpPort();
        Files.writeString(pipeline, Files.readString(pipeline).replace("127.0.0.1" + mcpPort, "0.0.0.0" + mcpPort));
        server.addEnvironmentVariable(AUTH_BOUNDARY_ENV, boundary);
        server.addEnvironmentVariable("WANAKU_CORS_ORIGIN", origin);
    }

    /**
     * Binds every listener of the embedded pipeline to the host, without a boundary declaration.
     *
     * @return the listen address for each environment variable
     */
    private Map<String, String> prepareEmbeddedServer(String host) {
        server = new EmbeddedPipelineServer(config);
        server.prepare();
        int[] ports = PortUtils.findAvailablePorts(2);
        // The health check uses the management port of the manager.
        Map<String, String> addresses = Map.of(
                "WANAKU_MGMT_LISTEN", host + ":" + server.getHttpPort(),
                "WANAKU_MCP_LISTEN", host + ":" + server.getMcpPort(),
                "WANAKU_INFERENCE_LISTEN", host + ":" + ports[0],
                "WANAKU_A2A_LISTEN", host + ":" + ports[1]);
        addresses.forEach(server::addEnvironmentVariable);
        return addresses;
    }

    private void assertEmbeddedListenersAnswer(Map<String, String> addresses) throws Exception {
        for (String address : addresses.values()) {
            assertThat(HealthCheckUtils.waitForPort("127.0.0.1", port(address), config.getDefaultTimeout()))
                    .as("Listener %s accepts connections", address)
                    .isTrue();
        }
        try (RawMcpClient client = new RawMcpClient(server.getMcpBaseUrl() + "/default/mcp")) {
            client.initialize();
        }
    }

    private static int port(String address) {
        return Integer.parseInt(address.substring(address.lastIndexOf(':') + 1));
    }

    private String rejectedStartupLog(String scenario) throws Exception {
        int exitCode = server.startExpectingExit(scenario, EXIT_TIMEOUT);
        String log = Files.readString(server.getLogFile().toPath());
        assertThat(exitCode).as("Startup log:%n%s", log).isNotZero();
        return log;
    }

    private String refusedStartupMessage(String scenario) throws Exception {
        String log = rejectedStartupLog(scenario);
        return log.lines()
                .filter(line -> line.contains(UNDECLARED_BOUNDARY))
                .findFirst()
                .orElseThrow(() -> new AssertionError("No boundary refusal in the startup log:\n" + log));
    }

    private List<String> diagnostics() throws IOException {
        return Files.readAllLines(server.getLogFile().toPath()).stream()
                .filter(line -> line.contains("startup listener configuration warning"))
                .toList();
    }

    private void assertDiagnostic(String code, String listener, String address) throws IOException {
        assertThat(diagnostics()).anySatisfy(line -> assertThat(line).contains(code, listener, address));
    }

    private String staticPipeline(String address, String origin) {
        return """
                listeners:
                  - name: static-http
                    address: "%s"
                    filter_chains: [response]
                filter_chains:
                  - name: response
                    filters:
                      - filter: static_response
                        status: 200
                        headers:
                          - name: X-Example
                            value: "*"
                          - name: AcCeSs-CoNtRoL-AlLoW-OrIgIn
                            value: "%s"
                insecure_options:
                  skip_pipeline_validation: true
                """
                .formatted(address, origin);
    }

    /** Runs the embedded pipeline. Only the variables that a test sets configure the listeners. */
    private static final class EmbeddedPipelineServer extends WanakuServerManager {
        private EmbeddedPipelineServer(TestConfiguration config) {
            super(config);
        }

        @Override
        public void prepare() {
            super.prepare();
            environment.remove("WANAKU_MGMT_LISTEN");
        }

        @Override
        protected List<String> buildCommand() {
            return List.of(
                    getExecutablePath().toAbsolutePath().toString(),
                    "--wanaku-config",
                    getWanakuConfigFile().toAbsolutePath().toString());
        }

        @Override
        protected void configureEnvironment(Map<String, String> processEnvironment) {
            processEnvironment.keySet().removeAll(EMBEDDED_LISTENERS.keySet());
            processEnvironment.remove(AUTH_BOUNDARY_ENV);
            super.configureEnvironment(processEnvironment);
        }
    }
}
