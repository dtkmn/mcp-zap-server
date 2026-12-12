package mcp.server.zap.core.service;

import mcp.server.zap.core.gateway.TimeoutZapClientApi;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.zaproxy.clientapi.core.ClientApi;
import org.zaproxy.clientapi.core.ClientApiException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

final class ZapDockerTestSupport {
    // ZAP 2.17.1 multi-platform image. Testcontainers rejects a tag combined with a digest.
    private static final String DEFAULT_ZAP_IMAGE =
            "zaproxy/zap-stable@sha256:d0fa70b1d435b883ed66ab97f8b50a5406dc75e9fbaeef80a8884293c8f9437c";
    private static final int ZAP_PORT = 8090;
    private static final Duration ZAP_CONTAINER_STARTUP_TIMEOUT = Duration.ofMinutes(2);
    private static final Duration ZAP_API_READY_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration ZAP_API_READY_POLL_INTERVAL = Duration.ofMillis(500);

    private ZapDockerTestSupport() {
    }

    static ClientApi clientApi(GenericContainer<?> zap) {
        return clientApi(zap, 10000);
    }

    static ClientApi clientApi(GenericContainer<?> zap, int readTimeoutMs) {
        return new TimeoutZapClientApi(zap.getHost(), zap.getMappedPort(ZAP_PORT), null, 5000, readTimeoutMs);
    }

    private static DockerImageName zapImage() {
        String configuredImage = System.getenv("ZAP_TEST_IMAGE");
        return DockerImageName.parse(configuredImage == null || configuredImage.isBlank()
                ? DEFAULT_ZAP_IMAGE
                : configuredImage.trim());
    }

    static GenericContainer<?> zapContainer(String... extraArgs) {
        // The image's health check reads ZAP_PORT, while zap.sh listens on the port passed to -port.
        String port = Integer.toString(ZAP_PORT);
        // Exercise the add-ons bundled with the test image, even when the marketplace is reachable.
        List<String> command = new ArrayList<>(List.of(
                "zap.sh", "-daemon", "-host", "0.0.0.0", "-port", port,
                "-config", "start.checkForUpdates=false",
                "-config", "api.disablekey=true",
                "-config", "api.addrs.addr.name=.*",
                "-config", "api.addrs.addr.regex=true"));
        command.addAll(List.of(extraArgs));
        return new GenericContainer<>(zapImage())
                .withEnv("ZAP_PORT", port)
                .withExposedPorts(ZAP_PORT)
                .withCommand(command.toArray(String[]::new))
                .waitingFor(Wait.forListeningPort().withStartupTimeout(ZAP_CONTAINER_STARTUP_TIMEOUT));
    }

    static void awaitZapApiReady(ClientApi clientApi) throws InterruptedException {
        long deadline = System.nanoTime() + ZAP_API_READY_TIMEOUT.toNanos();
        ClientApiException lastFailure = null;
        while (System.nanoTime() < deadline) {
            try {
                clientApi.core.version();
                return;
            } catch (ClientApiException e) {
                lastFailure = e;
                Thread.sleep(ZAP_API_READY_POLL_INTERVAL.toMillis());
            }
        }
        throw new IllegalStateException(
                "ZAP API did not become ready within " + ZAP_API_READY_TIMEOUT.toSeconds() + " seconds",
                lastFailure);
    }
}
