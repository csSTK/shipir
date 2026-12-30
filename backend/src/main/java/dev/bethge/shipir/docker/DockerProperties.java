package dev.bethge.shipir.docker;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/** Bound from {@code shipir.docker.*}. */
@ConfigurationProperties("shipir.docker")
public record DockerProperties(
        @DefaultValue("unix:///var/run/docker.sock") String localSocket,
        @DefaultValue("3s") Duration connectTimeout,
        @DefaultValue("10s") Duration readTimeout,
        /** {@code /system/df} walks every volume and often needs far longer than other calls. */
        @DefaultValue("45s") Duration diskUsageTimeout) {

    @ConstructorBinding
    public DockerProperties {
    }

    /** With the default disk usage timeout. */
    public DockerProperties(String localSocket, Duration connectTimeout, Duration readTimeout) {
        this(localSocket, connectTimeout, readTimeout, Duration.ofSeconds(45));
    }
}
