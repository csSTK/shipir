package dev.bethge.shipir.compose;

import dev.bethge.shipir.common.event.ImagesPulledEvent;
import dev.bethge.shipir.compose.execution.ComposeCommand;
import dev.bethge.shipir.compose.execution.ComposeProcessResult;
import dev.bethge.shipir.compose.validation.ComposeSecurityPolicy;
import dev.bethge.shipir.docker.DockerEndpoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Set;

/**
 * Says which images a successful {@code docker compose pull} fetched ({@link ImagesPulledEvent}), so their "update
 * available" flag is dropped. A container that was not recreated afterwards stays flagged through the image it runs.
 */
@Component
class PulledImageFlags {

    private static final Logger log = LoggerFactory.getLogger(PulledImageFlags.class);

    /** The pull step of a run succeeded; {@code services} is null for all services. */
    record ImagesPulled(Deployment deployment, DockerEndpoint endpoint, List<String> services) {
    }

    private final DeploymentService deploymentService;
    private final ApplicationEventPublisher events;

    PulledImageFlags(DeploymentService deploymentService, ApplicationEventPublisher events) {
        this.deploymentService = deploymentService;
        this.events = events;
    }

    /** Never fails the run: a flag that cannot be dropped is corrected by the next update check. */
    @EventListener
    void on(ImagesPulled pulled) {
        try {
            ComposeProcessResult result = deploymentService.runCompose(pulled.deployment(), ComposeCommand.CONFIG_JSON,
                    pulled.endpoint(), line -> { }, null, pulled.services());
            if (result.success()) {
                events.publishEvent(new ImagesPulledEvent(pulled.deployment().getHostId(),
                        pulledImages(ComposeSecurityPolicy.parse(result.output()), pulled.services())));
            }
        } catch (RuntimeException e) {
            // the class only: compose output and messages may carry values of the .env
            log.warn("Could not clear the update flags of deployment {}: {}", pulled.deployment().getId(),
                    e.getClass().getSimpleName());
        }
    }

    /**
     * Image references compose pulled. Left out, so their flag stays: services that are built and services whose
     * {@code pull_policy} lets compose skip an image (never, build, missing, ...).
     */
    private static List<String> pulledImages(JsonNode config, List<String> services) {
        return config.path("services").propertyStream()
                .filter(e -> services == null || services.contains(e.getKey()))
                .map(e -> e.getValue())
                .filter(s -> !s.has("build") && Set.of("", "always").contains(s.path("pull_policy").asString("")))
                .map(s -> s.path("image").asString(""))
                .toList();
    }
}
