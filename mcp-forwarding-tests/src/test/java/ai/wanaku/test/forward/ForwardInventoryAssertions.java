package ai.wanaku.test.forward;

import java.util.List;
import java.util.stream.StreamSupport;
import ai.wanaku.test.client.RawMcpClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

final class ForwardInventoryAssertions {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ForwardInventoryAssertions() {}

    static List<String> readInventory(RawMcpClient client, String method, String field, String namePrefix)
            throws Exception {
        var request = MAPPER.createObjectNode()
                .put("jsonrpc", "2.0")
                .put("id", "inventory")
                .put("method", method);
        var response = client.send(request.toString());
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode entries = MAPPER.readTree(response.body()).path("result").path(field);
        assertThat(entries.isArray())
                .as("%s response: %s", method, response.body())
                .isTrue();
        return StreamSupport.stream(entries.spliterator(), false)
                .map(entry -> entry.path("name").asText())
                .filter(name -> name.startsWith(namePrefix))
                .sorted()
                .toList();
    }
}
