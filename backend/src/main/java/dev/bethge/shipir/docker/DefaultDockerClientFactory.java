package dev.bethge.shipir.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.core.SSLConfig;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import dev.bethge.shipir.docker.tls.PemSslConfig;
import org.apache.hc.client5.http.DnsResolver;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;

/** Builds docker-java clients over the httpclient5 transport with the configured timeouts. */
final class DefaultDockerClientFactory implements DockerClientFactory {

    /**
     * Transport idle timeout of call clients: longer than any call deadline, so it never cuts a call short. Response
     * bodies read after a call returned use {@link #create}, i.e. the read timeout. Only TCP honors it.
     */
    private static final Duration CALL_IDLE_TIMEOUT = Duration.ofMinutes(10);

    private final DockerProperties properties;
    private final DnsResolver dns;

    /** @param dns resolves TCP host names; production passes the egress policy's pinned resolver */
    DefaultDockerClientFactory(DockerProperties properties, DnsResolver dns) {
        this.properties = properties;
        this.dns = dns;
    }

    @Override
    public DockerClient create(DockerEndpoint endpoint) {
        return create(endpoint, properties.readTimeout());
    }

    @Override
    public DockerClient createForCalls(DockerEndpoint endpoint) {
        return create(endpoint, CALL_IDLE_TIMEOUT);
    }

    private DockerClient create(DockerEndpoint endpoint, Duration responseTimeout) {
        return switch (endpoint) {
            case DockerEndpoint.Local local -> build(URI.create(local.socketPath()), null, responseTimeout);
            case DockerEndpoint.Tcp tcp -> buildTcp(tcpUri(tcp),
                    tcp.tls() == null ? null : new PemSslConfig(tcp.tls()), responseTimeout);
        };
    }

    private static URI tcpUri(DockerEndpoint.Tcp tcp) {
        String host = tcp.host();
        if (host != null && host.contains(":") && !host.startsWith("[")) {
            host = "[" + host + "]"; // IPv6 literal
        }
        try {
            return new URI("tcp", null, host, tcp.port(), null, null, null);
        } catch (URISyntaxException | RuntimeException e) {
            throw new DockerConnectionException(DockerErrorCode.UNREACHABLE, "The Docker host address is invalid.", null);
        }
    }

    /** TCP goes through the pinned transport: the name is resolved once, by {@code dns}, and TLS still verifies the name. */
    private DockerClient buildTcp(URI dockerHost, SSLConfig sslConfig, Duration responseTimeout) {
        DockerClientConfig config = clientConfig(dockerHost);
        return DockerClientImpl.getInstance(config, new PinnedTcpDockerHttpClient(dockerHost, sslConfig,
                properties.connectTimeout(), responseTimeout, dns));
    }

    private static DockerClientConfig clientConfig(URI dockerHost) {
        // Ignore DOCKER_HOST / DOCKER_TLS_VERIFY etc. from the process environment: the endpoint is explicit.
        return DefaultDockerClientConfig.createDefaultConfigBuilder()
                .withDockerHost(dockerHost.toString())
                .withDockerTlsVerify(false)
                .withDockerCertPath(null)
                .build();
    }

    private DockerClient build(URI dockerHost, SSLConfig sslConfig, Duration responseTimeout) {
        DockerClientConfig config = clientConfig(dockerHost);
        ApacheDockerHttpClient httpClient = new ApacheDockerHttpClient.Builder()
                .dockerHost(config.getDockerHost())
                .sslConfig(sslConfig)
                .connectionTimeout(properties.connectTimeout())
                .responseTimeout(responseTimeout)
                .build();
        return DockerClientImpl.getInstance(config, httpClient);
    }
}
