package dev.bethge.shipir.proxy;

import dev.bethge.shipir.compose.generator.model.ProxyType;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bundled Compose files for the managed reverse proxies (Traefik, Caddy). The resource names are a fixed map keyed by
 * {@link ProxyType}, never a path built from input. Both files join the external {@code shipir-proxy} network and keep
 * their configuration and certificate data in named volumes; neither mounts the Docker socket.
 */
@Component
public class ManagedProxyTemplates {

    private static final Pattern PINNED_IMAGE =
            Pattern.compile("(?m)^[ \\t]*image:[ \\t]*([^\\s@]+)@(sha256:[0-9a-f]{64})[ \\t]*$");

    private static final Map<ProxyType, String> RESOURCES = Map.of(
            ProxyType.TRAEFIK, "templates/proxy/managed-traefik.yaml",
            ProxyType.CADDY, "templates/proxy/managed-caddy.yaml");

    /** @throws IllegalArgumentException if the proxy type has no managed template */
    public String yaml(ProxyType type) {
        String resource = RESOURCES.get(Objects.requireNonNull(type, "type"));
        if (resource == null) {
            throw new IllegalArgumentException("No managed template for " + type);
        }
        try (InputStream in = new ClassPathResource(resource).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * A compose file stored before the templates named a digest runs whatever local image carries the tag: puts the
     * template's digest on that exact tag. Any other image (another version, or one an admin chose) stays as it is.
     */
    String pinImage(ProxyType type, String storedYaml) {
        Matcher pinned = PINNED_IMAGE.matcher(yaml(type));
        if (!pinned.find()) {
            return storedYaml;
        }
        String tagged = pinned.group(1);
        Pattern unpinned = Pattern.compile("(?m)^([ \\t]*image:[ \\t]*)([\"']?)" + Pattern.quote(tagged)
                + "\\2([ \\t]*(?:#.*)?)$");
        return unpinned.matcher(storedYaml)
                .replaceAll("$1$2" + Matcher.quoteReplacement(tagged + "@" + pinned.group(2)) + "$2$3");
    }
}
