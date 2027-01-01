package ai.wanaku.test.router;

import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import ai.wanaku.test.managers.WanakuServerManager;
import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;

/** Effective plugin service mappings that the admin UI dialog reads, from wanaku-ai/wanaku#2468. */
@Timeout(120)
class PluginConfigITCase extends PersistenceTestBase {
    private static final String OTHER_PLUGIN_CONFIG = "/api/v1/plugins/other/config";
    private static final String YAML_CHAT = "http://yaml-chat.example:8080";
    private static final String YAML_SEARCH = "http://yaml-search.example:8080";
    private static final String YAML_OTHER = "http://yaml-other.example:8080";
    private static final String SAVED_CHAT = "http://saved-chat.example:8080";
    private static final String SAVED_EXTRA = "http://saved-extra.example:8080";

    @ParameterizedTest
    @ValueSource(strings = {"file", "redb"})
    @DisplayName("After a restart, saved mappings override wanaku.yaml and the other YAML mappings stay")
    void shouldMergeYamlAndSavedMappingsAfterRestart(String backend) throws Exception {
        startServerWithYamlMappings(backend);
        assertStatus(saveServices(Map.of("chat", SAVED_CHAT, "extra", SAVED_EXTRA)), 200);

        crashAndRestart();

        assertThat(configuredServices(PLUGIN_CONFIG))
                .isEqualTo(Map.of("chat", SAVED_CHAT, "search", YAML_SEARCH, "extra", SAVED_EXTRA));
        assertThat(configuredServices(OTHER_PLUGIN_CONFIG)).isEqualTo(Map.of("chat", YAML_OTHER));
    }

    @Test
    @DisplayName("YAML mappings are readable without persistence, and a save replaces all mappings of one plugin")
    void shouldReplaceAllMappingsOfOnlyTheSavedPlugin() throws Exception {
        startServerWithYamlMappings("none");
        assertThat(configuredServices(PLUGIN_CONFIG)).isEqualTo(Map.of("chat", YAML_CHAT, "search", YAML_SEARCH));

        assertStatus(saveServices(Map.of("extra", SAVED_EXTRA)), 200);
        assertThat(configuredServices(PLUGIN_CONFIG)).isEqualTo(Map.of("extra", SAVED_EXTRA));

        assertStatus(saveServices(Map.of()), 200);
        assertThat(configuredServices(PLUGIN_CONFIG)).isEmpty();
        assertThat(configuredServices(OTHER_PLUGIN_CONFIG)).isEqualTo(Map.of("chat", YAML_OTHER));
    }

    @Test
    @DisplayName("The response body can be saved again without a change to the mappings")
    void shouldAcceptTheReadConfigurationAsASaveRequest() throws Exception {
        startServerWithYamlMappings("file");
        JsonNode configuration = data(request("GET", PLUGIN_CONFIG, null));

        assertStatus(request("PUT", PLUGIN_CONFIG, configuration), 200);

        assertThat(data(request("GET", PLUGIN_CONFIG, null))).isEqualTo(configuration);
    }

    @Test
    @DisplayName("A rejected or failed save leaves the reported targets unchanged")
    void shouldReportPreviousTargetsAfterAnUnsuccessfulSave() throws Exception {
        startServerWithYamlMappings("file");
        Map<String, String> yamlServices = Map.of("chat", YAML_CHAT, "search", YAML_SEARCH);

        assertStatus(request("PUT", PLUGIN_CONFIG, Map.of("services", Map.of("chat", Map.of()))), 400);
        assertThat(configuredServices(PLUGIN_CONFIG)).isEqualTo(yamlServices);

        // A directory at the path of the temporary file makes the write fail, also for root.
        Files.createDirectory(server.getPersistDirectory().resolve("plugins-config.json.tmp"));
        assertStatus(saveServices(Map.of("chat", SAVED_CHAT)), 500);
        assertThat(configuredServices(PLUGIN_CONFIG)).isEqualTo(yamlServices);
    }

    @Test
    @DisplayName("An unreadable saved configuration is an error, and a save does not replace it")
    void shouldReportAnErrorWhenTheSavedConfigurationCannotBeRead() throws Exception {
        startServerWithYamlMappings("file");
        assertStatus(saveServices(Map.of("chat", SAVED_CHAT)), 200);
        Path store = server.getPersistDirectory().resolve("plugins-config.json");
        String saved = Files.readString(store);

        Files.writeString(store, "{");
        assertStatus(request("GET", PLUGIN_CONFIG, null), 500);
        assertStatus(saveServices(Map.of("extra", SAVED_EXTRA)), 500);
        assertThat(store).hasContent("{");

        Files.writeString(store, saved);
        assertThat(configuredServices(PLUGIN_CONFIG)).isEqualTo(Map.of("chat", SAVED_CHAT));
    }

    @Test
    @DisplayName("A plugin without mappings has an empty services object, and a malformed path is not found")
    void shouldHandleUnconfiguredPluginsAndMalformedPaths() throws Exception {
        startServerWithYamlMappings("none");

        JsonNode services = data(request("GET", "/api/v1/plugins/unconfigured/config", null))
                .path("services");
        assertThat(services.isObject()).as("services: %s", services).isTrue();
        assertThat(services).isEmpty();

        assertThat(configuredServices(PLUGIN_CONFIG + "/")).isEqualTo(configuredServices(PLUGIN_CONFIG));
        assertStatus(request("GET", "/api/v1/plugins/config", null), 404);
        assertStatus(request("GET", "/api/v1/plugins/demo/nested/config", null), 404);
    }

    @Test
    @DisplayName("The startup log shows an admin UI address that a browser can open, not the wildcard listen address")
    void shouldLogTheAdminUiAddressAtStartup() throws Exception {
        startServerWithYamlMappings("none");

        assertThat(Files.readString(server.getLogFile().toPath()))
                .contains("Wanaku admin UI available at http://127.0.0.1:" + server.getHttpPort() + "/admin/");
    }

    private void startServerWithYamlMappings(String backend) throws Exception {
        List<Map<String, Object>> plugins = List.of(
                Map.of("id", "demo", "services", targets(Map.of("chat", YAML_CHAT, "search", YAML_SEARCH))),
                Map.of("id", "other", "services", targets(Map.of("chat", YAML_OTHER))));
        server = new WanakuServerManager(config.toBuilder()
                .persistenceBackend(backend)
                .extraWanakuConfig("plugins: " + mapper.writeValueAsString(plugins))
                .build());
        server.prepare();
        server.start("plugin-config");
    }

    private HttpResponse<String> saveServices(Map<String, String> services) throws Exception {
        return request("PUT", PLUGIN_CONFIG, Map.of("services", targets(services)));
    }

    private Map<String, String> configuredServices(String path) throws Exception {
        Map<String, String> services = new LinkedHashMap<>();
        data(request("GET", path, null))
                .required("services")
                .properties()
                .forEach(service -> services.put(
                        service.getKey(), service.getValue().required("target").asText()));
        return services;
    }

    private static Map<String, Map<String, String>> targets(Map<String, String> services) {
        Map<String, Map<String, String>> targets = new LinkedHashMap<>();
        services.forEach((service, target) -> targets.put(service, Map.of("target", target)));
        return targets;
    }
}
