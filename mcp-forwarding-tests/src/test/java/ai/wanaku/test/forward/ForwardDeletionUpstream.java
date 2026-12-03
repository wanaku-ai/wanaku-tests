package ai.wanaku.test.forward;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import ai.wanaku.test.managers.ProcessManager;
import ai.wanaku.test.utils.HealthCheckUtils;
import ai.wanaku.test.utils.PortUtils;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.databind.ObjectMapper;

final class ForwardDeletionUpstream extends ProcessManager implements AutoCloseable {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);

    private final int port = PortUtils.findAvailablePort();
    private final String baseUrl = "http://127.0.0.1:" + port;
    private final HttpClient controlClient = HttpClient.newHttpClient();

    @Override
    protected String getProcessName() {
        return "forward-deletion-upstream";
    }

    @Override
    protected Path getExecutablePath() {
        return Path.of(System.getProperty("java.home"), "bin", "java");
    }

    @Override
    protected List<String> getProcessArguments() {
        return List.of(Integer.toString(port));
    }

    @Override
    protected List<String> buildCommand() {
        String classpath = Stream.of(
                        ForwardDeletionUpstreamMain.class, ObjectMapper.class, JsonFactory.class, JsonProperty.class)
                .map(ForwardDeletionUpstream::classLocation)
                .distinct()
                .collect(Collectors.joining(File.pathSeparator));
        return List.of(
                getExecutablePath().toString(),
                "-cp",
                classpath,
                ForwardDeletionUpstreamMain.class.getName(),
                getProcessArguments().getFirst());
    }

    private static String classLocation(Class<?> type) {
        try {
            return Path.of(type.getProtectionDomain()
                            .getCodeSource()
                            .getLocation()
                            .toURI())
                    .toString();
        } catch (URISyntaxException e) {
            throw new IllegalStateException("Cannot locate " + type.getName(), e);
        }
    }

    @Override
    protected void configureDataIsolation() {
        // The fixture keeps all request state in memory.
    }

    @Override
    protected boolean performHealthCheck() {
        return HealthCheckUtils.waitForHealthy(baseUrl + "/health", Duration.ofSeconds(10));
    }

    String endpoint() {
        return baseUrl + "/mcp";
    }

    void pauseOn(String method) throws IOException, InterruptedException {
        control("/control/pause", method);
    }

    boolean awaitPaused() throws IOException, InterruptedException {
        return Boolean.parseBoolean(control("/control/await-paused", ""));
    }

    void releaseResponse() throws IOException, InterruptedException {
        control("/control/release", "");
    }

    int toolCalls() throws IOException, InterruptedException {
        return Integer.parseInt(control("/control/tool-calls", ""));
    }

    private String control(String path, String requestBody) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(REQUEST_TIMEOUT)
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();
        HttpResponse<String> response = controlClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("Fixture control " + path + " returned HTTP " + response.statusCode());
        }
        return response.body();
    }

    @Override
    public void close() {
        stop();
        controlClient.close();
    }
}
