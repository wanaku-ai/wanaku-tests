package ai.wanaku.test.router;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import ai.wanaku.test.config.TestConfiguration;
import ai.wanaku.test.managers.WanakuServerManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

@Timeout(120)
class McpOAuthMetadataITCase {
    private static final String PUBLIC_ISSUER = "https://issuer.example/realms/wanaku";
    private static final String TOKEN_PATH = "/realms/wanaku/protocol/openid-connect/token";
    private static final String TOKEN_FORM = "grant_type=refresh_token&refresh_token=a%2Bb%3D";
    private static final String TRUNCATED_FORM = "grant_type=refresh_token&refresh_token=truncated";

    @Test
    void redirectsToPublicIssuerAndRelaysTokensThroughInternalIssuer() throws Exception {
        assumeThat(System.getProperty("wanaku.test.external.mgmt.port"))
                .as("OAuth metadata requires a dedicated server with test issuer settings")
                .isNull();
        TestConfiguration config = TestConfiguration.fromSystemProperties();
        assumeThat(config.getServerBinaryPath() != null && Files.isExecutable(config.getServerBinaryPath()))
                .as("A managed Wanaku server binary is required")
                .isTrue();

        HttpServer issuer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<TokenRequest> received = new AtomicReference<>();
        issuer.createContext("/", exchange -> {
            try (exchange) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                received.set(new TokenRequest(
                        exchange.getRequestMethod(),
                        exchange.getRequestURI().toString(),
                        exchange.getRequestHeaders().getFirst("Content-Type"),
                        body));
                if (TRUNCATED_FORM.equals(body)) {
                    // Advertise a longer body than the bytes sent to fail during response reading.
                    exchange.sendResponseHeaders(200, 10);
                    exchange.getResponseBody().write('{');
                    exchange.getResponseBody().flush();
                    return;
                }
                boolean validForm = TOKEN_FORM.equals(body);
                byte[] response = (validForm ? "{\"access_token\":\"fixture-token\"}" : "{\"error\":\"invalid_grant\"}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(validForm ? 200 : 400, response.length);
                exchange.getResponseBody().write(response);
            }
        });

        WanakuServerManager server = new WanakuServerManager(config);
        try (HttpClient http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()) {
            issuer.start();
            server.prepare();
            server.addEnvironmentVariable("WANAKU_AUTH_ISSUER", PUBLIC_ISSUER);
            server.addEnvironmentVariable(
                    "WANAKU_AUTH_UPSTREAM_ISSUER",
                    "http://127.0.0.1:" + issuer.getAddress().getPort() + "/realms/wanaku");
            server.start("mcp-oauth-metadata");
            String mcpBase = server.getMcpBaseUrl();

            String query = "client_id=test&redirect_uri=https%3A%2F%2Fclient.example%2Fcallback&state=a%2Bb";
            assertRedirect(
                    http, mcpBase + "/authorize?" + query, PUBLIC_ISSUER + "/protocol/openid-connect/auth?" + query);
            assertRedirect(http, mcpBase + "/register", PUBLIC_ISSUER + "/clients-registrations/openid-connect");

            assertTokenResponse(postToken(http, mcpBase, TOKEN_FORM), 200, "{\"access_token\":\"fixture-token\"}");
            assertThat(received.get())
                    .isEqualTo(new TokenRequest("POST", TOKEN_PATH, "application/x-www-form-urlencoded", TOKEN_FORM));

            assertTokenResponse(postToken(http, mcpBase, ""), 400, "{\"error\":\"invalid_grant\"}");
            assertThat(received.get())
                    .isEqualTo(new TokenRequest("POST", TOKEN_PATH, "application/x-www-form-urlencoded", ""));

            assertProxyError(postToken(http, mcpBase, TRUNCATED_FORM), "token_proxy_read_error");

            issuer.stop(0);
            assertProxyError(postToken(http, mcpBase, TOKEN_FORM), "token_proxy_unreachable");
        } finally {
            issuer.stop(0);
            server.stop();
        }
    }

    private static void assertRedirect(HttpClient http, String url, String location) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();
        var response = http.send(request, HttpResponse.BodyHandlers.discarding());
        assertThat(response.statusCode()).isEqualTo(302);
        assertThat(response.headers().firstValue("Location")).contains(location);
    }

    private static HttpResponse<String> postToken(HttpClient http, String mcpBase, String form) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(mcpBase + "/token"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void assertTokenResponse(HttpResponse<String> response, int status, String body) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).contains("application/json");
        assertThat(response.body()).isEqualTo(body);
    }

    private static void assertProxyError(HttpResponse<String> response, String error) throws Exception {
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.headers().firstValue("Content-Type")).contains("application/json");
        assertThat(new ObjectMapper().readTree(response.body()).path("error").asText())
                .isEqualTo(error);
    }

    private record TokenRequest(String method, String path, String contentType, String body) {}
}
