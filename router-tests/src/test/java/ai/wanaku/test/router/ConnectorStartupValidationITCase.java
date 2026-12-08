package ai.wanaku.test.router;

import java.nio.file.Files;
import java.time.Duration;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ai.wanaku.test.config.TestConfiguration;
import ai.wanaku.test.managers.WanakuServerManager;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

@Timeout(120)
class ConnectorStartupValidationITCase {
    private static final Logger LOG = LoggerFactory.getLogger(ConnectorStartupValidationITCase.class);
    private static final String PROFILE =
            """
            connector_profiles:
              - identity: {name: partner, version: 1}
                provider_key: partner
                transport: mcp_streamable_http
                configuration:
                  region: {choices: [east, west], default: east, required: true}
                  tier: {choices: [standard, premium], required: true}
                  format: {choices: [json]}
            connector_instances:
              - profile: {name: partner, version: %d}
                name: partner-instance
                namespace: default
                address: '%s'
                configuration: %s
            """;
    private static final String ADDRESS = "https://example.com/mcp";
    private static final String UNKNOWN_VERSION = "selects an unknown profile version";

    private TestConfiguration config;
    private WanakuServerManager server;

    @BeforeEach
    void requireManagedServer() {
        config = TestConfiguration.fromSystemProperties();
        boolean executable = config.getServerBinaryPath() != null && Files.isExecutable(config.getServerBinaryPath());
        if (!executable) {
            LOG.warn(
                    "Skipping connector startup validation because the server binary is unavailable at {}",
                    config.getServerBinaryPath());
        }
        assumeThat(executable).as("A managed server binary is required").isTrue();
        assumeThat(System.getProperty("wanaku.test.external.mgmt.port"))
                .as("Startup validation needs a managed server")
                .isNull();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void acceptsProfileDefaultInstanceChoiceAndOmittedOptionalField() throws Exception {
        prepare(PROFILE.formatted(1, ADDRESS, "{tier: premium}"));

        server.start("valid-connector-configuration");

        assertThat(server.isRunning()).isTrue();
    }

    static Stream<Arguments> invalidConfigurations() {
        return Stream.of(
                Arguments.of(
                        "connector-default-override",
                        "{region: east, tier: premium}",
                        "instance cannot override a profile default"),
                Arguments.of(
                        "connector-invalid-choice",
                        "{tier: submitted-invalid-choice}",
                        "value must be an allowed choice"),
                Arguments.of("connector-missing-required-value", "{}", "value is required"),
                Arguments.of(
                        "connector-undeclared-field",
                        "{undeclared: submitted-invalid-choice}",
                        "contains an undeclared field"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidConfigurations")
    void rejectsInvalidConfigurationBeforeStarting(String scenario, String configuration, String diagnostic)
            throws Exception {
        prepare(PROFILE.formatted(1, ADDRESS, configuration));

        assertThat(rejectedStartupLog(scenario))
                .contains("connector_instances[0]", diagnostic)
                .doesNotContain("submitted-invalid-choice");
    }

    static Stream<Arguments> bindAddresses() {
        return Stream.of(
                Arguments.of("bind-ipv4-loopback", "127.0.0.1:8080", null),
                Arguments.of("bind-mapped-ipv4-loopback", "[::ffff:127.0.0.1]:8080", null),
                Arguments.of("bind-ipv4-wildcard", "0.0.0.0:8080", "unacknowledged_non_loopback"),
                Arguments.of("bind-ipv6-wildcard", "[::]:8080", "unacknowledged_non_loopback"),
                Arguments.of("bind-hostname", "example.invalid:8080", "unacknowledged_hostname_bind"),
                Arguments.of("bind-port-out-of-range", "127.0.0.1:65536", "invalid_listener_address"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("bindAddresses")
    void reportsManagementBindDiagnostics(String scenario, String address, String diagnostic) throws Exception {
        // Listener diagnostics precede connector validation, which stops startup before any socket is opened.
        prepare(PROFILE.formatted(2, ADDRESS, "{tier: premium}"));
        server.addEnvironmentVariable("WANAKU_MGMT_LISTEN", address);
        server.addEnvironmentVariable("WANAKU_AUTH_BOUNDARY", "");

        String log = rejectedStartupLog(scenario);
        assertThat(log).contains("connector_instances[0]", UNKNOWN_VERSION);
        assertThat(log.lines())
                .filteredOn(line ->
                        line.contains("startup listener configuration warning") && line.contains("wanaku-management"))
                .satisfies(lines -> {
                    if (diagnostic == null) {
                        assertThat(lines).isEmpty();
                    } else {
                        assertThat(lines).singleElement().satisfies(line -> assertThat(line)
                                .contains(diagnostic, address));
                    }
                });
    }

    private void prepare(String connectorConfig) {
        server = new WanakuServerManager(
                config.toBuilder().extraWanakuConfig(connectorConfig).build());
        server.prepare();
    }

    private String rejectedStartupLog(String scenario) throws Exception {
        int exitCode = server.startExpectingExit(scenario, Duration.ofSeconds(30));
        String log = Files.readString(server.getLogFile().toPath());
        assertThat(exitCode).as("Startup log:%n%s", log).isNotZero();
        return log;
    }
}
