package dev.bethge.shipir.proxy;

import dev.bethge.shipir.compose.SystemManagedImagePin;
import dev.bethge.shipir.compose.generator.model.ProxyType;
import dev.bethge.shipir.host.ImageReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
public class ManagedProxyTemplates implements SystemManagedImagePin {

    private static final Logger log = LoggerFactory.getLogger(ManagedProxyTemplates.class);

    /**
     * Every image the managed templates have named, with its digest. A version bump ADDS the new tag and keeps the old
     * ones: stored files of earlier releases still name them.
     */
    static final Map<ProxyType, Map<String, String>> SHIPPED = Map.of(
            ProxyType.TRAEFIK, Map.of("traefik:v3.5.3",
                    "sha256:d6be8725d21b45bdd84b93ea01438256e0e3c94aa8fa51834fe87f37cd5d4af8"),
            ProxyType.CADDY, Map.of("caddy:2.10.2-alpine",
                    "sha256:4c6e91c6ed0e2fa03efd5b44747b625fec79bc9cd06ac5235a779726618e530d"));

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

    /** {@link #pinImage} for every proxy type; applied to every run of the system-managed proxy deployment. */
    @Override
    public String pin(String storedYaml) {
        String result = storedYaml;
        for (Map<String, String> shipped : SHIPPED.values()) {
            result = pin(result, shipped);
        }
        return result;
    }

    /**
     * A compose file stored before the templates named a digest runs whatever local image carries the tag: puts the
     * digest on that exact tag, for every tag the templates of this type ever named. Any other image (another version,
     * or one an admin chose) stays as it is.
     */
    String pinImage(ProxyType type, String storedYaml) {
        return pin(storedYaml, SHIPPED.get(type));
    }

    /** A literal {@code image:} value in block or flow style, plain, quoted or anchored; never a variable or a digest. */
    private static final Pattern IMAGE_VALUE = Pattern.compile("(?m)((?:^|[{,])[ \\t]*[\"']?image[\"']?[ \\t]*:[ \\t]*"
            + "(?:&[^\\s,\\[\\]{}]+[ \\t]+)?)([\"']?)([A-Za-z0-9._/:-]+)\\2(?=[ \\t]*(?:#.*)?$|[ \\t]*[,}\\]])");
    /** The ways to write Docker Hub in front of an official image. */
    private static final String HUB_PREFIX =
            "(?:(?:(?:index\\.|registry-1\\.|registry\\.hub\\.)?docker\\.(?:io|com)/)?(?:library/)?)";

    /** Puts the digest on every spelling of a shipped tag; a spelling it cannot rewrite is only logged. */
    static String pin(String storedYaml, Map<String, String> shipped) {
        String result = storedYaml;
        for (Map.Entry<String, String> image : shipped.entrySet()) {
            String tag = image.getKey();
            String canonical = ImageReference.parse(tag).key();
            result = IMAGE_VALUE.matcher(result).replaceAll(match -> {
                ImageReference named = ImageReference.parse(match.group(3));
                String value = named != null && named.key().equals(canonical)
                        ? match.group(3) + "@" + image.getValue() : match.group(3);
                return Matcher.quoteReplacement(match.group(1) + match.group(2) + value + match.group(2));
            });
            Pattern bare = Pattern.compile("(?m)^[^#\\n]*(?<![\\w./-])" + HUB_PREFIX + Pattern.quote(tag) + "(?![\\w.@-])");
            if (bare.matcher(result).find()) {
                log.warn("A proxy compose file names {} in a form Shipir does not pin", tag);
            }
        }
        return result;
    }
}
