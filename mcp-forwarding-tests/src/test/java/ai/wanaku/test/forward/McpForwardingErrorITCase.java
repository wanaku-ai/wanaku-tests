package ai.wanaku.test.forward;

import io.quarkus.test.junit.QuarkusTest;
import ai.wanaku.test.client.ForwardsClient;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

@QuarkusTest
class McpForwardingErrorITCase extends McpForwardingTestBase {

    @BeforeEach
    void assumeInfrastructureAvailable() {
        assumeThat(isServerRunning()).as("Router must be available").isTrue();
        assumeThat(testNamespaceName).as("Test namespace must be available").isNotNull();
    }

    @DisplayName("Router handles a forward pointing to an unreachable server")
    @Test
    void shouldHandleUnreachableServerForward() {
        try {
            forwardsClient.add("unreachable-fwd", "http://localhost:1/mcp/", testNamespaceName);
            assertThat(forwardsClient.exists("unreachable-fwd")).isTrue();
        } catch (ForwardsClient.ForwardsClientException e) {
            assertThat(e.getMessage()).contains("500");
        }
    }
}
