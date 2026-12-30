package dev.bethge.shipir.streaming;

import dev.bethge.shipir.audit.AuditService;
import dev.bethge.shipir.auth.Role;
import dev.bethge.shipir.auth.UserRepository;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.client.ExecHandle;
import dev.bethge.shipir.docker.client.ExecService;
import dev.bethge.shipir.docker.dto.ContainerDetailsDto;
import dev.bethge.shipir.host.DockerHost;
import dev.bethge.shipir.host.DockerHostRepository;
import dev.bethge.shipir.host.HostEndpointResolver;
import dev.bethge.shipir.host.ManagedDeploymentLookup;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.session.SessionInformation;
import org.springframework.security.core.session.SessionRegistry;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@link ExecSessionHandler#revalidate}: a throwing predicate ends that console and the others are still checked. */
class ExecRevalidateTest {

    private final ExecService exec = mock(ExecService.class);
    private final DockerHostRepository hosts = mock(DockerHostRepository.class);
    private final SessionRegistry sessionRegistry = mock(SessionRegistry.class);
    private final StreamAccess access = mock(StreamAccess.class);
    private final ExecSessionHandler handler = new ExecSessionHandler(exec, hosts, mock(HostEndpointResolver.class),
            mock(UserRepository.class), access, mock(ContainerService.class),
            mock(ManagedDeploymentLookup.class), mock(StompFrameSender.class), mock(AuditService.class),
            new ExecProperties(Duration.ofMinutes(15), 5, 1024, 1024, Duration.ofSeconds(10), false, 1024),
            JsonMapper.builder().build(), Clock.systemUTC(), sessionRegistry);

    @BeforeEach
    void signedInAdminWithALiveHttpSession() {
        when(hosts.findById(any())).thenReturn(Optional.of(mock(DockerHost.class)));
        when(access.roleOf("alice")).thenReturn(Optional.of(Role.ADMIN));
        when(sessionRegistry.getSessionInformation("h"))
                .thenReturn(new SessionInformation("alice", "h", new java.util.Date()));
    }

    @Test
    void throwingPredicateEndsThatConsoleAndStillChecksTheOthers() {
        ExecHandle broken = mock(ExecHandle.class);
        ExecHandle kept = mock(ExecHandle.class);
        ExecHandle gone = mock(ExecHandle.class);
        when(exec.open(any(), any(), anyString(), anyList(), anyInt(), anyInt(), any(), any()))
                .thenReturn(broken, gone, kept);
        UUID brokenHost = UUID.randomUUID();
        UUID goneHost = UUID.randomUUID();
        UUID keptHost = UUID.randomUUID();
        handler.start(brokenHost, "c1", null, null, null, "alice", Role.ADMIN, "h");
        handler.start(goneHost, "c2", null, null, null, "alice", Role.ADMIN, "h");
        handler.start(keptHost, "c3", null, null, null, "alice", Role.ADMIN, "h");

        handler.revalidate("alice", (host, deployment) -> {
            if (host.equals(brokenHost)) {
                throw new IllegalStateException("db down");
            }
            return host.equals(keptHost);
        });

        try {
            verify(broken).close();
            verify(gone).close();
            verify(kept, never()).close();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void refusesAConsoleForAnHttpSessionThatWasRevokedMeanwhile() {
        SessionInformation revoked = new SessionInformation("alice", "stolen", new java.util.Date());
        revoked.expireNow();
        when(sessionRegistry.getSessionInformation("stolen")).thenReturn(revoked);

        assertRefused("stolen", HttpStatus.UNAUTHORIZED);
    }

    @Test
    void refusesAConsoleForAnHttpSessionTheRegistryNoLongerKnows() {
        assertRefused("destroyed", HttpStatus.UNAUTHORIZED);
    }

    @Test
    void refusesAConsoleWithoutAnHttpSessionId() {
        // the real SessionRegistryImpl rejects a null id
        when(sessionRegistry.getSessionInformation(null)).thenThrow(new IllegalArgumentException("sessionId"));

        assertRefused(null, HttpStatus.UNAUTHORIZED);
    }

    @Test
    void refusesAnAdminConsoleWhenTheUserWasDemotedWhileTheStartWasInFlight() {
        when(access.roleOf("alice")).thenReturn(Optional.of(Role.OPERATOR));

        assertRefused("h", HttpStatus.FORBIDDEN);
    }

    @Test
    void leavesNoConsoleBehindWhenTheRoleCannotBeReadAgain() {
        when(access.roleOf("alice")).thenThrow(new IllegalStateException("db down"));

        assertThatThrownBy(() -> start("h")).isInstanceOf(IllegalStateException.class);

        assertNothingOpened();
    }

    @Test
    void refusesAnOperatorConsoleWhenTheGrantWasRemovedWhileTheStartWasInFlight() {
        DockerHost host = mock(DockerHost.class);
        UUID hostId = UUID.randomUUID();
        when(host.getId()).thenReturn(hostId);
        when(hosts.findById(hostId)).thenReturn(Optional.of(host));
        ContainerService containers = mock(ContainerService.class);
        when(containers.inspect(any(), any(), anyString())).thenReturn(mock(ContainerDetailsDto.class));
        when(access.hostVisible("alice", hostId)).thenReturn(true);
        when(access.containerVisible("alice", hostId, null)).thenReturn(true);
        // granted at the gate, gone when asked again once the console is registered
        when(access.mayExec("alice", hostId, null, true)).thenReturn(true, false);
        ExecSessionHandler operators = handler(containers, true);

        assertThatThrownBy(() -> operators.start(hostId, "c1", null, null, null, "alice", Role.OPERATOR, "h"))
                .isInstanceOfSatisfying(ExecException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.FORBIDDEN));

        verify(exec, never()).open(any(), any(), anyString(), anyList(), anyInt(), anyInt(), any(), any());
        assertThat(operators.consoleEntries()).isZero();
    }

    private ExecSessionHandler handler(ContainerService containers, boolean operatorEnabled) {
        return new ExecSessionHandler(exec, hosts, mock(HostEndpointResolver.class), mock(UserRepository.class),
                access, containers, mock(ManagedDeploymentLookup.class), mock(StompFrameSender.class),
                mock(AuditService.class),
                new ExecProperties(Duration.ofMinutes(15), 5, 1024, 1024, Duration.ofSeconds(10), operatorEnabled, 1024),
                JsonMapper.builder().build(), Clock.systemUTC(), sessionRegistry);
    }

    private String start(String httpSessionId) {
        return handler.start(UUID.randomUUID(), "c1", null, null, null, "alice", Role.ADMIN, httpSessionId);
    }

    private void assertRefused(String httpSessionId, HttpStatus status) {
        assertThatThrownBy(() -> start(httpSessionId))
                .isInstanceOfSatisfying(ExecException.class, e -> assertThat(e.status()).isEqualTo(status));
        assertNothingOpened();
    }

    private void assertNothingOpened() {
        verify(exec, never()).open(any(), any(), anyString(), anyList(), anyInt(), anyInt(), any(), any());
        assertThat(handler.consoleEntries()).isZero();
    }
}
