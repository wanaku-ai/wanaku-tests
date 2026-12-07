package ai.wanaku.test.camel;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.quarkiverse.mcp.server.ToolResponse;
import ai.wanaku.test.base.BaseIntegrationTest;
import ai.wanaku.test.client.ForwardsClient;
import ai.wanaku.test.client.McpTestClient;
import ai.wanaku.test.client.SessionIdProxy;
import ai.wanaku.test.fixtures.TestFixtures;
import ai.wanaku.test.managers.CamelCapabilityManager;

import static org.awaitility.Awaitility.await;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;

public abstract class CamelCapabilityTestBase extends BaseIntegrationTest {

    private static final Logger LOG = LoggerFactory.getLogger(CamelCapabilityTestBase.class);

    private static final Path FIXTURES_TARGET_DIR = Path.of("target", "test-fixtures");

    protected final List<CamelCapabilityManager> camelManagers = new ArrayList<>();
    private final List<String> registeredForwards = new ArrayList<>();
    private String currentNamespace = "default";

    @BeforeEach
    void setupCamelTestInfrastructure(TestInfo testInfo) throws IOException {
        Files.createDirectories(FIXTURES_TARGET_DIR);
    }

    @AfterEach
    void teardownCamelInfrastructure() {
        ForwardsClient forwardsClient = new ForwardsClient(getServerBaseUrl(), null);
        for (String name : registeredForwards) {
            try {
                forwardsClient.remove(name);
            } catch (Exception e) {
                LOG.warn("Failed to remove forward {}: {}", name, e.getMessage());
            }
        }
        registeredForwards.clear();
        for (CamelCapabilityManager manager : camelManagers) {
            try {
                manager.stop();
            } catch (Exception e) {
                LOG.warn("Failed to stop CIC instance: {}", e.getMessage());
            }
        }
        camelManagers.clear();
    }

    protected CamelCapabilityManager startCapability(String serviceName, String fixtureName, String namespace)
            throws Exception {
        this.currentNamespace = namespace;

        String externalCicUrl = System.getProperty("wanaku.test.external.cic.url");
        if (externalCicUrl != null) {
            LOG.info("Using external CIC at {}", externalCicUrl);
            registerForwardAndWait(serviceName, externalCicUrl, namespace);
            reconnectMcpClient(namespace);
            return null;
        }

        Path fixtureDir = TestFixtures.load(fixtureName, FIXTURES_TARGET_DIR);
        CamelCapabilityManager manager = getManager(serviceName, fixtureDir);
        camelManagers.add(manager);

        registerForwardAndWait(serviceName, manager.getMcpUrl(), namespace);
        reconnectMcpClient(namespace);

        return manager;
    }

    private @NonNull CamelCapabilityManager getManager(String serviceName, Path fixtureDir) throws IOException {
        Path routesRef = fixtureDir.resolve("routes.camel.yaml");
        Path depsRef = fixtureDir.resolve("dependencies.txt");

        CamelCapabilityManager manager = new CamelCapabilityManager(config);
        manager.prepare(
                serviceName,
                "file://" + routesRef.toAbsolutePath(),
                depsRef.toFile().exists() ? "file://" + depsRef.toAbsolutePath() : null);

        manager.setLogContext("camel-capability", getClass().getSimpleName(), serviceName);
        manager.start(serviceName);
        return manager;
    }

    protected void stopAndDeregister(CamelCapabilityManager manager, String serviceName) {
        if (manager != null) {
            manager.stop();
            camelManagers.remove(manager);
        }

        ForwardsClient forwardsClient = new ForwardsClient(getServerBaseUrl(), null);
        forwardsClient.remove(serviceName);
        registeredForwards.remove(serviceName);
        LOG.info("Stopped CIC '{}' and removed forward", serviceName);

        reconnectMcpClient(currentNamespace);
    }

    private void registerForwardAndWait(String name, String address, String namespace) {
        ForwardsClient forwardsClient = new ForwardsClient(getServerBaseUrl(), null);
        forwardsClient.add(name, address, namespace, true);
        registeredForwards.add(name);
        await("Forward " + name + " is available")
                .atMost(config.getDefaultTimeout())
                .until(() -> forwardsClient.list().stream()
                        .anyMatch(forward -> name.equals(forward.path("name").asText())
                                && forward.path("available").asBoolean()));
    }

    private void reconnectMcpClient(String namespace) {
        if (mcpClient != null) {
            try {
                mcpClient.disconnect();
            } catch (Exception e) {
                LOG.debug("MCP disconnect: {}", e.getMessage());
            }
            mcpClient = null;
        }
        try {
            String mcpBaseUrl = getServerMcpBaseUrl() + "/" + namespace;
            SessionIdProxy proxy = new SessionIdProxy(mcpBaseUrl);
            proxy.start();
            mcpClient = new McpTestClient(proxy.getBaseUrl(), null);
            mcpClient.connect();
        } catch (Exception e) {
            LOG.warn("Failed to reconnect MCP client: {}", e.getMessage());
        }
    }

    protected void assertToolCallWithRetry(
            String toolName, Map<String, Object> args, Consumer<ToolResponse> assertions) {
        mcpClient.when().toolsCall(toolName, args, assertions).thenAssertResults();
    }

    protected boolean isCamelCapabilityAvailable() {
        return config != null
                && config.getCamelCapabilityJarPath() != null
                && config.getCamelCapabilityJarPath().toFile().exists();
    }
}
