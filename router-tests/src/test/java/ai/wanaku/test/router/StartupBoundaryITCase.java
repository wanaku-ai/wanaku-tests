package ai.wanaku.test.router;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ai.wanaku.test.WanakuTestConstants;
import ai.wanaku.test.config.TestConfiguration;
import ai.wanaku.test.managers.WanakuServerManager;
import ai.wanaku.test.utils.HealthCheckUtils;

import static org.awaitility.Awaitility.await;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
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

    @Test
    void unknownBoundaryStillWarnsAboutExposedListeners() throws IOException {
        prepareServer("true", "*");
        server.start("startup-boundary-unknown");

        assertDiagnostic(NON_LOOPBACK, MANAGEMENT, "0.0.0.0:" + server.getHttpPort());
        assertDiagnostic(NON_LOOPBACK, "mcp", "0.0.0.0:" + server.getMcpPort());
        assertThat(diagnostics()).noneMatch(line -> line.contains(WILDCARD_CORS));
    }

    @Test
    void loopbackAddressIsQuietButHostnameExposureIsUnknown() throws IOException {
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
        server.addEnvironmentVariable(AUTH_BOUNDARY_ENV, "");
        server.addEnvironmentVariable("WANAKU_CORS_ORIGIN", RESTRICTED_ORIGIN);
        String hostname = "localhost:" + server.getHttpPort();
        server.addEnvironmentVariable("WANAKU_MGMT_LISTEN", hostname);
        String loopback = "127.0.0.1:" + server.getMcpPort();
        Files.writeString(server.getPipelineConfigFile(), staticPipeline(loopback, RESTRICTED_ORIGIN));
        server.start("startup-boundary-hostname");

        assertDiagnostic(HOSTNAME, MANAGEMENT, hostname);
        assertThat(diagnostics()).hasSize(1);
    }

    @Test
    void developmentDeclarationAcknowledgesExposureEvenWithWildcardCors() throws IOException {
        prepareServer("public_unauthenticated_dev", "*");
        server.start("startup-boundary-development");

        assertThat(diagnostics()).isEmpty();
    }

    @Test
    void trustedProxyWarnsForManagementAndPipelineCorsWithoutRejectingStartup() throws IOException {
        prepareServer("trusted_proxy", "*");
        server.start("startup-boundary-proxy");

        assertDiagnostic(WILDCARD_CORS, MANAGEMENT, "0.0.0.0:" + server.getHttpPort());
        assertDiagnostic(WILDCARD_CORS, "mcp", "0.0.0.0:" + server.getMcpPort());
        assertThat(diagnostics()).hasSize(2);
    }

    @Test
    void trustedProxyDetectsWildcardInCustomStaticResponseWithRestrictedEnvironmentOrigin() throws IOException {
        prepareServer("trusted_proxy", RESTRICTED_ORIGIN);
        String loopback = "127.0.0.1:" + server.getMcpPort();
        Files.writeString(server.getPipelineConfigFile(), staticPipeline(loopback, "*"));
        server.start("startup-boundary-static-cors");

        assertDiagnostic(WILDCARD_CORS, "static-http", loopback);
        assertThat(diagnostics()).hasSize(1);
    }

    @Test
    void trustedProxyIgnoresWildcardInUnrelatedStaticResponseHeader() throws IOException {
        prepareServer("trusted_proxy", RESTRICTED_ORIGIN);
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

    private void prepareServer(String boundary, String origin) {
        server = new WanakuServerManager(config);
        server.prepare();
        server.addEnvironmentVariable(AUTH_BOUNDARY_ENV, boundary);
        server.addEnvironmentVariable("WANAKU_CORS_ORIGIN", origin);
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
}
