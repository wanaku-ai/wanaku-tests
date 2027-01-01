package ai.wanaku.test.governance;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import ai.wanaku.test.client.AuditClient;
import ai.wanaku.test.config.TestConfiguration;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;

/** Batched audit writes, retention and redaction in redb, from wanaku-ai/wanaku#2427. */
@Timeout(120)
class RedbAuditStorageITCase extends GovernanceTestBase {
    private static final String NAMESPACE = "redb-audit";
    private static final String SECRET = "redb-password-secret";
    /** More than the 128 changes that one audit transaction accepts. */
    private static final int MORE_THAN_ONE_BATCH = 140;

    @Override
    protected void configureGovernedServer(TestConfiguration.Builder builder) {
        builder.persistenceBackend("redb");
    }

    @Test
    @DisplayName("A burst larger than one batch is restored once per event, in sequence, and redacted")
    void shouldRestoreEveryBatchedEventOnce() throws Exception {
        startAuditServer("{\"capture_payloads\":true}");
        List<String> correlations = new ArrayList<>();
        for (int index = 0; index < MORE_THAN_ONE_BATCH; index++) {
            correlations.add("burst-" + index);
        }
        denyConcurrently(correlations);
        List<JsonNode> recorded = decisions();
        assertThat(recorded)
                .extracting(event -> event.path("request_id").asText())
                .containsExactlyInAnyOrderElementsOf(correlations);

        server.stopPreservingState();
        String database = Files.readString(server.getPersistDir().resolve("wanaku.redb"), StandardCharsets.ISO_8859_1);
        assertThat(database.contains(recorded.getFirst().path("event_id").asText()))
                .as("The database stores readable events")
                .isTrue();
        assertThat(database.contains(SECRET))
                .as("The database discloses a redacted value")
                .isFalse();
        assertThat(server.getPersistDir().resolve("audit-events.json")).doesNotExist();
        server.start(getClass().getSimpleName());

        assertThat(decisions()).containsExactlyInAnyOrderElementsOf(recorded);
        long lastSequence = recorded.stream()
                .mapToLong(event -> event.path("sequence").asLong())
                .max()
                .orElseThrow();
        denyConcurrently(List.of("after-restart"));
        try (AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            JsonNode next = AuditRequests.event(audit, "after-restart", "wanaku_action_policy");
            assertThat(next.path("sequence").asLong()).isGreaterThan(lastSequence);
        }
    }

    @Test
    @DisplayName("Events that left the retention window do not return after a restart")
    void shouldKeepRetentionAcrossRestart() throws Exception {
        startAuditServer("{\"max_records\":3}");
        List<String> eventIds = new ArrayList<>();
        try (AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            for (int index = 0; index < 5; index++) {
                String correlation = "retention-" + index;
                denyConcurrently(List.of(correlation));
                eventIds.add(AuditRequests.event(audit, correlation, "wanaku_action_policy")
                        .path("event_id")
                        .asText());
            }
        }

        server.stopPreservingState();
        server.start(getClass().getSimpleName());

        try (AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            JsonNode page = audit.listEvents(Map.of("limit", "100"));
            assertThat(page.path("total").asInt()).isLessThanOrEqualTo(3);
            assertThat(AuditRequests.eventIds(page.path("events")))
                    .contains(eventIds.getLast())
                    .doesNotContain(eventIds.get(0), eventIds.get(1));
        }
    }

    private void startAuditServer(String auditJson) throws Exception {
        startGovernedServer(
                GovernancePolicies.policy(
                        GovernancePolicies.denyTool("redb-deny", CAPTURE_TOOL, "redb audit test denial")),
                GovernancePolicies.enforce("allow"),
                auditJson);
        registerCaptureForward(NAMESPACE);
    }

    private void denyConcurrently(List<String> correlations) throws Exception {
        List<Callable<JsonNode>> requests = new ArrayList<>();
        try (HttpClient http = HttpClient.newHttpClient();
                var executor = Executors.newFixedThreadPool(8)) {
            for (String correlation : correlations) {
                ObjectNode call = AuditRequests.tool(correlation, CAPTURE_TOOL, "visible");
                call.withObject("/params/arguments").put("password", SECRET);
                requests.add(() -> AuditRequests.send(http, server.getMcpBaseUrl(), NAMESPACE, call, correlation));
            }
            for (var response : executor.invokeAll(requests)) {
                assertThat(response.get().path("error").path("code").asInt()).isEqualTo(-32003);
            }
        }
    }

    private List<JsonNode> decisions() {
        List<JsonNode> matching = new ArrayList<>();
        try (AuditClient audit = new AuditClient(server.getBaseUrl(), null)) {
            audit.listEvents(Map.of("limit", "1000")).path("events").forEach(event -> {
                if ("wanaku_action_policy".equals(event.path("filter").asText())
                        && event.path("request_id").asText().startsWith("burst-")) {
                    matching.add(event);
                }
            });
        }
        return matching;
    }
}
