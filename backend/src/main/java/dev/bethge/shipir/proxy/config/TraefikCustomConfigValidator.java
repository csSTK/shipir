package dev.bethge.shipir.proxy.config;

import dev.bethge.shipir.compose.generator.model.ProxyType;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.ViewerErrorCodes;
import dev.bethge.shipir.docker.client.ContainerFileService;
import dev.bethge.shipir.docker.dto.ContainerFileWrite;
import dev.bethge.shipir.proxy.ProxyException;
import dev.bethge.shipir.proxy.ProxyHostAccess;
import dev.bethge.shipir.proxy.ProxySyncService;
import dev.bethge.shipir.proxy.render.RenderedFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.api.lowlevel.Parse;
import org.snakeyaml.engine.v2.events.AliasEvent;
import org.snakeyaml.engine.v2.events.Event;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Traefik reads the custom file from its dynamic (file provider) directory. Only the dynamic sections are allowed: the
 * static configuration (entry points, providers, API, ...) lives in the Traefik command line and must not be changed
 * from a file that is merged at runtime. The content must be one YAML mapping without duplicate keys or aliases.
 * Traefik evaluates Go templates ({@code {{ ... }}}) in dynamic files (it can read environment variables with them), so
 * the delimiter is rejected altogether.
 * <p>
 * The schema below the four sections is Traefik's own business: one unknown field or wrong type in any file makes its
 * file provider drop the whole directory, the generated routes included, and only its log says so. So the candidate is
 * copied to a throw-away directory outside the watched one inside the running proxy container and loaded there by a
 * second, short-lived Traefik (no ports, only a loopback entry point on a random port). Its log holds nothing but this
 * attempt. The script is fixed text and the directory (generated here) its only argument.
 */
@Component
class TraefikCustomConfigValidator implements CustomConfigValidator {

    static final Set<String> ALLOWED_KEYS = Set.of("http", "tcp", "udp", "tls");
    private static final int MAX_MESSAGE = 300;
    private static final long COPY_LIMIT = 1024L * 1024;
    private static final String PROBE_PARENT = "/tmp";
    private static final int REFUSED = 3;
    /** A valid file next to the candidate, so Traefik reports a loaded configuration even for an empty candidate. */
    private static final String PLACEHOLDER = """
            http:
              services:
                shipir-validate:
                  loadBalancer:
                    servers:
                      - url: http://127.0.0.1:1
            """;
    /**
     * Exit 0: loaded; {@link #REFUSED}: not loadable, Traefik's error is printed; anything else: no verdict within
     * 10 seconds. Ends as soon as Traefik has judged (well under a second).
     */
    static final String PROBE = """
            # the output is shown to the user: only Traefik's error line below, no message of the shell or its tools
            exec 2>/dev/null
            d="$1"
            # the log must exist before the first grep: the redirection of the background child may come later;
            # if it cannot be written there is no verdict
            true >"$d/log" || exit 4
            traefik --log.level=DEBUG --log.noColor=true --global.checknewversion=false \
              --global.sendanonymoususage=false --entrypoints.validate.address=127.0.0.1:0 \
              --providers.file.directory="$d/conf" --providers.file.watch=true >"$d/log" 2>&1 &
            pid=$!
            # anchored to level and message: the DEBUG line quotes the candidate (line breaks escaped), so its text
            # must never read as a verdict
            bad='^[^ ]* ERR [^>]*> Error while building configuration .*providerName=file$'
            good='^[^ ]* DBG [^>]*> Configuration received .*providerName=file$'
            i=0
            while [ $i -lt 100 ] && ! grep -q -e "$bad" -e "$good" "$d/log"; do
              sleep 0.1
              i=$((i+1))
            done
            kill -9 $pid 2>/dev/null
            # reap it here: orphaned it would stay a zombie of the proxy's Traefik (PID 1), which reaps nothing
            wait $pid 2>/dev/null
            if grep -q "$bad" "$d/log"; then
              grep -m1 "$bad" "$d/log" | sed 's/^[^"]* error="//; s/" providerName=file$//'
              exit 3
            fi
            grep -q "$good" "$d/log"
            """;
    private static final Logger log = LoggerFactory.getLogger(TraefikCustomConfigValidator.class);
    private static final YAMLMapper YAML = YAMLMapper.builder()
            .enable(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    private final ProxySyncService sync;
    private final ContainerFileService files;
    private final ProxyHostAccess access;

    TraefikCustomConfigValidator(ProxySyncService sync, ContainerFileService files, ProxyHostAccess access) {
        this.sync = sync;
        this.files = files;
        this.access = access;
    }

    @Override
    public ProxyType type() {
        return ProxyType.TRAEFIK;
    }

    @Override
    public void validate(UUID hostId, String content, List<RenderedFile> managed) {
        CustomConfigValidator.checkSize(content);
        if (content.contains("{{")) {
            throw CustomConfigValidator.invalid("Go templates (\"{{\") are not allowed, Traefik would evaluate them");
        }
        if (content.isBlank()) {
            return;
        }
        checkTopLevel(content);
        // also for "only comments": Traefik ends a comment at U+0085, U+2028 and U+2029, the parser above does not
        tryLoading(hostId, content);
    }

    private static void checkTopLevel(String content) {
        rejectAliases(content);
        JsonNode root;
        try {
            root = YAML.readTree(content);
        } catch (RuntimeException e) {
            throw CustomConfigValidator.invalid("The custom configuration is not valid YAML: " + firstLine(e.getMessage()));
        }
        if (root == null || root.isMissingNode() || root.isNull()) {
            return; // only comments
        }
        if (!root.isObject()) {
            throw CustomConfigValidator.invalid("The custom configuration must be a YAML mapping with the keys "
                    + "http, tcp, udp or tls");
        }
        for (String key : root.propertyNames()) {
            if (!ALLOWED_KEYS.contains(key)) {
                throw CustomConfigValidator.invalid("The top-level key \"" + key + "\" is not allowed here, only http, tcp, "
                        + "udp and tls (dynamic configuration) are");
            }
        }
    }

    private void tryLoading(UUID hostId, String content) {
        String name = "shipir-validate-" + UUID.randomUUID();
        String dir = PROBE_PARENT + "/" + name;
        String containerId = sync.proxyContainerId(hostId, ProxyType.TRAEFIK);
        try {
            files.writeFiles(hostId, access.endpoint(hostId), containerId, PROBE_PARENT, List.of(
                    new ContainerFileWrite(name + "/conf/custom.yml", content.getBytes(StandardCharsets.UTF_8), 0644),
                    new ContainerFileWrite(name + "/conf/placeholder.yml", PLACEHOLDER.getBytes(StandardCharsets.UTF_8), 0644)),
                    COPY_LIMIT);
            ProxySyncService.ExecOutcome result = sync.execInProxy(hostId, ProxyType.TRAEFIK,
                    List.of("sh", "-c", PROBE, "sh", dir));
            if (result.exitCode() == REFUSED) {
                throw CustomConfigValidator.invalid("Traefik cannot load the configuration: "
                        + result.output().replace(dir + "/conf/", "").replace("\\\"", "\""));
            }
            if (result.exitCode() != 0) {
                throw notValidated("Traefik gave no answer");
            }
        } catch (DockerConnectionException e) {
            throw notValidated(ViewerErrorCodes.forViewer(e.getCode(), access.isAdmin()));
        } finally {
            cleanUp(hostId, dir);
        }
    }

    private static ProxyException notValidated(String reason) {
        return new ProxyException(HttpStatus.BAD_GATEWAY, "PROXY_SYNC_FAILED",
                "The configuration could not be validated (" + reason + ")");
    }

    private void cleanUp(UUID hostId, String dir) {
        try {
            sync.execInProxy(hostId, ProxyType.TRAEFIK, List.of("rm", "-rf", "--", dir));
        } catch (RuntimeException e) {
            log.warn("Could not remove the validation copy {} on host {}: {}", dir, hostId, e.getClass().getSimpleName());
        }
    }

    /** Aliases allow exponential expansion ("billion laughs"); a proxy file has no use for them. */
    private static void rejectAliases(String content) {
        try {
            for (Event event : new Parse(LoadSettings.builder().build()).parseString(content)) {
                if (event instanceof AliasEvent) {
                    throw CustomConfigValidator.invalid("YAML aliases (*name) are not allowed in the custom configuration");
                }
            }
        } catch (ProxyException e) {
            throw e;
        } catch (RuntimeException e) {
            throw CustomConfigValidator.invalid("The custom configuration is not valid YAML: " + firstLine(e.getMessage()));
        }
    }

    private static String firstLine(String message) {
        if (message == null) {
            return "syntax error";
        }
        String line = message.lines().findFirst().orElse("syntax error").trim();
        return line.length() <= MAX_MESSAGE ? line : line.substring(0, MAX_MESSAGE) + "...";
    }
}
