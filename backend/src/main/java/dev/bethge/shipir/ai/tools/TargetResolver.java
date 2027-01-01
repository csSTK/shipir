package dev.bethge.shipir.ai.tools;

import dev.bethge.shipir.compose.DeploymentRunService;
import dev.bethge.shipir.compose.DeploymentService;
import dev.bethge.shipir.compose.EnvFile;
import dev.bethge.shipir.compose.dto.DeploymentVersionResponse;
import dev.bethge.shipir.compose.dto.EnvEntry;
import dev.bethge.shipir.git.GitCredentialService;
import dev.bethge.shipir.host.HostService;
import dev.bethge.shipir.notification.WebhookService;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Looks up what a write call will act on, so the Confirm card can name it (shipr-sdai.44). Names come from the feature
 * services, called as the user (visibility and permissions as in REST), never from the model's text. A target that does
 * not exist or is not visible fails with the service's own error, so the proposal becomes a tool error and no card.
 * The keys are identifiers the frontend translates: {@code host}, {@code deployment}, {@code version},
 * {@code webhook}, {@code credential}, {@code variables} (env key names only, never values).
 */
@Component
class TargetResolver {

    /** The env argument comes from the model: bound what the card has to show. */
    static final int MAX_KEYS = 30;
    static final int MAX_KEY_CHARS = 64;

    private final HostService hosts;
    private final DeploymentService deployments;
    private final DeploymentRunService runs;
    private final WebhookService webhooks;
    private final GitCredentialService credentials;

    TargetResolver(HostService hosts, DeploymentService deployments, DeploymentRunService runs, WebhookService webhooks,
                   GitCredentialService credentials) {
        this.hosts = hosts;
        this.deployments = deployments;
        this.runs = runs;
        this.webhooks = webhooks;
        this.credentials = credentials;
    }

    /** Environment only. */
    Map<String, String> host(Map<String, Object> args) {
        Map<String, String> targets = new LinkedHashMap<>();
        UUID hostId = UUID.fromString((String) args.get("hostId"));
        targets.put("host", hosts.list().stream().filter(h -> h.id().equals(hostId)).findFirst()
                .orElseThrow(() -> new ToolArgumentException("No such environment")).name());
        return targets;
    }

    /** Environment and deployment. */
    Map<String, String> deployment(Map<String, Object> args) {
        Map<String, String> targets = host(args);
        targets.put("deployment", deployments.get(UUID.fromString((String) args.get("hostId")),
                UUID.fromString((String) args.get("deploymentId"))).name());
        return targets;
    }

    /** Environment, deployment and the version to roll back to. */
    Map<String, String> version(Map<String, Object> args) {
        Map<String, String> targets = deployment(args);
        UUID versionId = UUID.fromString((String) args.get("versionId"));
        DeploymentVersionResponse version = runs.versions(UUID.fromString((String) args.get("hostId")),
                        UUID.fromString((String) args.get("deploymentId"))).stream()
                .filter(v -> v.id().equals(versionId)).findFirst()
                .orElseThrow(() -> new ToolArgumentException("No such version of this deployment"));
        targets.put("version", version.createdAt() + (version.commitSha() == null ? "" : " (" + version.commitSha() + ")"));
        return targets;
    }

    Map<String, String> webhook(Map<String, Object> args) {
        UUID id = UUID.fromString((String) args.get("webhookId"));
        return Map.of("webhook", webhooks.list().stream().filter(w -> w.id().equals(id)).findFirst()
                .orElseThrow(() -> new ToolArgumentException("No such webhook")).name());
    }

    Map<String, String> credential(Map<String, Object> args) {
        UUID id = UUID.fromString((String) args.get("credentialId"));
        return Map.of("credential", credentials.list().stream().filter(c -> c.id().equals(id)).findFirst()
                .orElseThrow(() -> new ToolArgumentException("No such Git credential")).name());
    }

    /** Adds the names of the {@code env} argument's variables (no values) when the call sets any. */
    static Map<String, String> withVariables(Map<String, Object> args, Map<String, String> targets) {
        if (args.get("env") instanceof String text && !text.isBlank()) {
            var names = EnvFile.parse(text).stream().map(EnvEntry::key)
                    .map(k -> k.length() > MAX_KEY_CHARS ? k.substring(0, MAX_KEY_CHARS) + "..." : k).toList();
            String keys = names.stream().limit(MAX_KEYS).collect(Collectors.joining(", "))
                    + (names.size() > MAX_KEYS ? ", ... (+" + (names.size() - MAX_KEYS) + ")" : "");
            if (!keys.isEmpty()) {
                Map<String, String> all = new LinkedHashMap<>(targets);
                all.put("variables", keys);
                return all;
            }
        }
        return targets;
    }
}
