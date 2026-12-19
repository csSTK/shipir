package dev.bethge.shipir.streaming;

import dev.bethge.shipir.docker.client.ContainerLogService;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.host.DockerHostRepository;
import dev.bethge.shipir.host.HostEndpointResolver;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Frame identity of the combined deployment log (shipr-miho.14): like the container log, every frame carries the
 * {@code epoch} of its stream, and a stream released by its last viewer comes back with a new epoch and seq 1.
 * The host is unknown, so the stream's first frame is a project-level STATUS ERROR: enough to read seq and epoch.
 */
class DeploymentLogEpochTest {

    private final DockerHostRepository hosts = mock(DockerHostRepository.class);
    private final StompFrameSender sender = mock(StompFrameSender.class);
    private final DeploymentLogStreamService service = new DeploymentLogStreamService(mock(ContainerService.class),
            mock(ContainerLogService.class), hosts, mock(HostEndpointResolver.class), sender,
            new DeploymentLogProperties(100, 1000, 8192, 20, 500, 2000, java.time.Duration.ofSeconds(5)),
            Clock.systemUTC(), mock(StreamViewers.class));
    private final DeploymentLogStreamService.Target target = new DeploymentLogStreamService.Target(UUID.randomUUID(), "shop");
    private final DeploymentLogStreamService.Options options = new DeploymentLogStreamService.Options(100, false);

    private List<DeploymentLogMessage> framesTo(String session, String sub) {
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> verify(sender, atLeastOnce())
                .send(eq(session), eq(sub), any(), any()));
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(sender, atLeastOnce()).send(eq(session), eq(sub), any(), payload.capture());
        List<DeploymentLogMessage> all = new ArrayList<>();
        payload.getAllValues().forEach(p -> all.add((DeploymentLogMessage) p));
        return all;
    }

    @Test
    void resubscribingAfterTheLastViewerLeftStartsANewEpochAtSeqOne() {
        when(hosts.findById(any())).thenReturn(Optional.empty());
        service.subscribe(target, options, "alice", "s1", "a");
        DeploymentLogMessage before = framesTo("s1", "a").get(0);
        service.unsubscribe("s1", null);

        service.subscribe(target, options, "alice", "s2", "b");
        DeploymentLogMessage after = framesTo("s2", "b").get(0);

        assertThat(before.epoch()).isNotBlank();
        assertThat(after.epoch()).isNotBlank().isNotEqualTo(before.epoch());
        assertThat(after.seq()).isEqualTo(before.seq());
    }
}
