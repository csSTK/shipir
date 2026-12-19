package dev.bethge.shipir.proxy;

import dev.bethge.shipir.common.security.EncryptionProperties;
import dev.bethge.shipir.common.security.SecretCipher;
import dev.bethge.shipir.common.security.HostRemovedEvent;
import dev.bethge.shipir.compose.generator.model.ProxyType;
import dev.bethge.shipir.docker.DockerConnectionException;
import dev.bethge.shipir.docker.DockerEndpoint;
import dev.bethge.shipir.docker.DockerErrorCode;
import dev.bethge.shipir.docker.client.ContainerFileService;
import dev.bethge.shipir.docker.client.ContainerService;
import dev.bethge.shipir.docker.client.ExecResult;
import dev.bethge.shipir.docker.client.ExecService;
import dev.bethge.shipir.docker.client.VolumeService;
import dev.bethge.shipir.docker.dto.ContainerDetailsDto;
import dev.bethge.shipir.docker.dto.VolumeDto;
import dev.bethge.shipir.docker.dto.ContainerDto;
import dev.bethge.shipir.docker.dto.ContainerFileWrite;
import dev.bethge.shipir.proxy.render.CaddyConfigRenderer;
import dev.bethge.shipir.proxy.render.TraefikConfigRenderer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Ordering, content and locking of {@link ProxySyncService} against stubbed Docker services. */
class ProxySyncServiceTest {

    private static final UUID HOST = UUID.randomUUID();
    private static final DockerEndpoint ENDPOINT = new DockerEndpoint.Local("unix:///var/run/docker.sock");
    private static final String KEY_PEM = "-----BEGIN PRIVATE KEY-----\nTOP-SECRET-KEY-MATERIAL\n-----END PRIVATE KEY-----\n";

    private final ProxyInstanceRepository instances = mock(ProxyInstanceRepository.class);
    private final ProxyRouteRepository routes = mock(ProxyRouteRepository.class);
    private final ProxyCertificateRepository certificates = mock(ProxyCertificateRepository.class);
    private final ContainerService containers = mock(ContainerService.class);
    private final ContainerFileService fileService = mock(ContainerFileService.class);
    private final ExecService exec = mock(ExecService.class);
    private final VolumeService volumes = mock(VolumeService.class);
    private final ProxyHostAccess access = mock(ProxyHostAccess.class);
    private final SecretCipher cipher = new SecretCipher(
            new EncryptionProperties(Base64.getEncoder().encodeToString(new byte[32])));

    private ProxySyncService service;

    @BeforeEach
    void setUp() {
        service = new ProxySyncService(instances, routes, certificates,
                List.of(new TraefikConfigRenderer(), new CaddyConfigRenderer()), cipher, containers, volumes, fileService,
                exec, access);
        when(access.endpoint(HOST)).thenReturn(ENDPOINT);
        when(routes.findByHostId(HOST)).thenReturn(List.of());
        when(certificates.findByHostId(HOST)).thenReturn(List.of());
        when(volumes.list(HOST, ENDPOINT)).thenReturn(List.of(configVolume(ProxySyncService.PROXY_DEPLOYMENT)));
        when(containers.inspect(eq(HOST), eq(ENDPOINT), any())).thenAnswer(inv -> details(inv.getArgument(2), false));
    }

    private static VolumeDto configVolume(String project) {
        return new VolumeDto(ProxySetupService.CONFIG_VOLUME, "local", "/x", null, true, project);
    }

    /** Inspect result of a container, mounting the proxy's config volume or not. */
    private static ContainerDetailsDto details(String id, boolean mountsConfigVolume) {
        List<ContainerDetailsDto.Mount> mounts = mountsConfigVolume
                ? List.of(new ContainerDetailsDto.Mount("volume", ProxySetupService.CONFIG_VOLUME, "/v", "/etc/shipir-proxy", false))
                : List.of();
        return new ContainerDetailsDto(id, id, "img", "running", Instant.now(), null, 0, null, List.of(), List.of(),
                false, false, List.of(), mounts, Map.of(), List.of(), List.of(), null, null, null);
    }

    private static ContainerDto labelled(String id, String state, String service) {
        return new ContainerDto(id, id, "img", state, "s", null, Instant.now(), List.of(),
                ProxySyncService.PROXY_DEPLOYMENT, service);
    }

    private ProxyInstance instance(ProxyType type) {
        ProxyInstance p = ProxyInstance.create(HOST, type, "ops@example.com", CertMode.ACME_HTTP);
        when(instances.findByHostId(HOST)).thenReturn(Optional.of(p));
        return p;
    }

    private void container(ProxyType type, String state) {
        when(containers.listContainers(HOST, ENDPOINT)).thenReturn(List.of(
                new ContainerDto("other", "x", "nginx", "running", "Up", null, Instant.now(), List.of(), "app", "web"),
                new ContainerDto("proxy1", "shipir-proxy-x-1", "img", state, "s", null, Instant.now(), List.of(),
                        ProxySyncService.PROXY_DEPLOYMENT, type == ProxyType.TRAEFIK ? "traefik" : "caddy")));
        when(containers.inspect(HOST, ENDPOINT, "proxy1")).thenReturn(details("proxy1", true));
    }

    @SuppressWarnings("unchecked")
    private List<ContainerFileWrite> writes() {
        ArgumentCaptor<List<ContainerFileWrite>> captor = ArgumentCaptor.forClass(List.class);
        verify(fileService).writeFiles(eq(HOST), eq(ENDPOINT), eq("proxy1"), eq("/etc/shipir-proxy"), captor.capture(), anyLong());
        return captor.getValue();
    }

    private static String text(ContainerFileWrite w) {
        return new String(w.content(), StandardCharsets.UTF_8);
    }

    /** Lets the stubbed non-TTY exec finish with {@code exitCode} and {@code output}. */
    private void execRuns(int exitCode, String output) {
        when(exec.run(eq(HOST), eq(ENDPOINT), eq("proxy1"), any(), any())).thenReturn(new ExecResult(exitCode, output));
    }


    @Test
    void aRouteBoundToAContainerThatIsGoneOrNowHeldByAnotherIsNotRendered() {
        instance(ProxyType.TRAEFIK);
        container(ProxyType.TRAEFIK, "running");
        ProxyRoute bound = routeTo("bound.example.com", "x", "other");
        ProxyRoute gone = routeTo("gone.example.com", "x", "recreated-elsewhere");
        ProxyRoute renamed = routeTo("renamed.example.com", "was-called-something-else", "other");
        ProxyRoute legacy = routeTo("legacy.example.com", "x", null);
        when(routes.findByHostId(HOST)).thenReturn(List.of(bound, gone, renamed, legacy));

        service.sync(HOST);

        String managed = writes().stream().map(ProxySyncServiceTest::text).reduce("", String::concat);
        assertThat(managed).contains("bound.example.com", "legacy.example.com")
                .doesNotContain("gone.example.com", "renamed.example.com");
    }

    private static ProxyRoute routeTo(String hostname, String containerName, String containerId) {
        ProxyRoute r = ProxyRoute.create(HOST, hostname, List.of(), containerName, 80, BackendScheme.HTTP, null, null,
                CertMode.ACME_HTTP, null, true, Map.of(), Map.of());
        r.setContainerId(containerId);
        return r;
    }
    @Test
    void traefikWritesCustomFileEvenWhenEmptyAndTheManagedFileLastAndNeverExecs() {
        instance(ProxyType.TRAEFIK);
        container(ProxyType.TRAEFIK, "running");

        service.sync(HOST);

        List<ContainerFileWrite> w = writes();
        assertThat(w).extracting(ContainerFileWrite::path).containsExactly("custom.yml", "managed.yml");
        assertThat(text(w.get(0))).isEmpty();
        verify(exec, never()).run(any(), any(), any(), any(), any());
    }

    @Test
    void caddyAlwaysWritesTheImportedCustomFileAndReloadsAfterTheWrite() {
        ProxyInstance p = instance(ProxyType.CADDY);
        p.setCustomConfig("respond /x 200");
        container(ProxyType.CADDY, "running");
        execRuns(0, "loaded\n");

        service.sync(HOST);

        assertThat(writes()).extracting(ContainerFileWrite::path).containsExactly("custom.caddy", "Caddyfile");
        assertThat(text(writes().get(0))).isEqualTo("respond /x 200");
        InOrder order = inOrder(fileService, exec);
        order.verify(fileService).writeFiles(any(), any(), any(), any(), any(), anyLong());
        ArgumentCaptor<List<String>> cmd = ArgumentCaptor.forClass(List.class);
        order.verify(exec).run(eq(HOST), eq(ENDPOINT), eq("proxy1"), cmd.capture(), any());
        assertThat(cmd.getValue()).containsExactly("caddy", "reload", "--config", "/etc/shipir-proxy/Caddyfile",
                "--adapter", "caddyfile");
    }

    @Test
    void caddyReloadFailureSurfacesTheProxyMessage() {
        instance(ProxyType.CADDY);
        container(ProxyType.CADDY, "running");
        execRuns(1, "Error: adapting config using caddyfile: unknown directive 'bogus'\n");

        assertThatThrownBy(() -> service.sync(HOST)).isInstanceOfSatisfying(ProxyException.class, e -> {
            assertThat(e.code()).isEqualTo("PROXY_SYNC_FAILED");
            assertThat(e.status().value()).isEqualTo(502);
            assertThat(e.getMessage()).contains("unknown directive 'bogus'");
        });
    }

    @Test
    void caddyReloadThatCannotBeRunIsABadGateway() {
        instance(ProxyType.CADDY);
        container(ProxyType.CADDY, "running");
        when(exec.run(any(), any(), any(), any(), any()))
                .thenThrow(new DockerConnectionException(DockerErrorCode.TIMEOUT, "x", null));

        assertThatThrownBy(() -> service.sync(HOST)).isInstanceOfSatisfying(ProxyException.class,
                e -> assertThat(e.code()).isEqualTo("PROXY_SYNC_FAILED"));
    }

    @Test
    void execInProxyPassesTheArgumentListUntouchedWithoutAShell() {
        instance(ProxyType.CADDY);
        container(ProxyType.CADDY, "running");
        execRuns(0, "fine\n");
        String hostile = "x; rm -rf / $(id) `id` \"'";

        ProxySyncService.ExecOutcome outcome = service.execInProxy(HOST, ProxyType.CADDY, List.of("caddy", "validate", hostile));

        assertThat(outcome.exitCode()).isZero();
        ArgumentCaptor<List<String>> cmd = ArgumentCaptor.forClass(List.class);
        verify(exec).run(eq(HOST), eq(ENDPOINT), eq("proxy1"), cmd.capture(), any());
        assertThat(cmd.getValue()).containsExactly("caddy", "validate", hostile);
    }

    @Test
    void aCaddyThatIsNotRunningIsRestartedInsteadOfReloaded() {
        instance(ProxyType.CADDY);
        container(ProxyType.CADDY, "exited");

        service.sync(HOST);

        InOrder order = inOrder(fileService, containers);
        order.verify(fileService).writeFiles(any(), any(), eq("proxy1"), any(), any(), anyLong());
        order.verify(containers).restartContainer(eq(HOST), eq(ENDPOINT), eq("proxy1"), anyInt());
        verify(exec, never()).run(any(), any(), any(), any(), any());
    }

    @Test
    void aRestartingContainerIsStoppedBeforeTheWriteAndStartedAfterIt() {
        instance(ProxyType.TRAEFIK);
        container(ProxyType.TRAEFIK, "restarting");

        service.sync(HOST);

        InOrder order = inOrder(containers, fileService);
        order.verify(containers).stopContainer(eq(HOST), eq(ENDPOINT), eq("proxy1"), anyInt());
        order.verify(fileService).writeFiles(any(), any(), eq("proxy1"), any(), any(), anyLong());
        order.verify(containers).restartContainer(eq(HOST), eq(ENDPOINT), eq("proxy1"), anyInt());
    }

    @Test
    void aFailedWriteAfterStoppingARestartingContainerStillStartsItAgain() {
        instance(ProxyType.TRAEFIK);
        container(ProxyType.TRAEFIK, "restarting");
        doThrow(new DockerConnectionException(DockerErrorCode.UNREACHABLE, "x", null))
                .when(fileService).writeFiles(any(), any(), any(), any(), any(), anyLong());

        assertThatThrownBy(() -> service.sync(HOST)).isInstanceOfSatisfying(ProxyException.class,
                e -> assertThat(e.code()).isEqualTo("PROXY_SYNC_FAILED"));

        InOrder order = inOrder(containers, fileService);
        order.verify(containers).stopContainer(eq(HOST), eq(ENDPOINT), eq("proxy1"), anyInt());
        order.verify(fileService).writeFiles(any(), any(), any(), any(), any(), anyLong());
        order.verify(containers).restartContainer(eq(HOST), eq(ENDPOINT), eq("proxy1"), anyInt());
    }

    @Test
    void aFailedStartAfterAFailedWriteDoesNotHideTheWriteFailure() {
        instance(ProxyType.TRAEFIK);
        container(ProxyType.TRAEFIK, "restarting");
        doThrow(new DockerConnectionException(DockerErrorCode.UNREACHABLE, "x", null))
                .when(fileService).writeFiles(any(), any(), any(), any(), any(), anyLong());
        doThrow(new DockerConnectionException(DockerErrorCode.UNREACHABLE, "y", null))
                .when(containers).restartContainer(any(), any(), any(), anyInt());

        assertThatThrownBy(() -> service.sync(HOST)).isInstanceOfSatisfying(ProxyException.class, e -> {
            assertThat(e.code()).isEqualTo("PROXY_SYNC_FAILED");
            assertThat(e.getMessage()).contains("could not be written");
        });
    }

    @Test
    void aRepairSyncStartsAProxyThatAFailedWriteAndFailedStartLeftExited() {
        instance(ProxyType.TRAEFIK);
        container(ProxyType.TRAEFIK, "restarting");
        doThrow(new DockerConnectionException(DockerErrorCode.UNREACHABLE, "x", null))
                .doNothing()
                .when(fileService).writeFiles(any(), any(), any(), any(), any(), anyLong());
        doThrow(new DockerConnectionException(DockerErrorCode.UNREACHABLE, "y", null))
                .doNothing()
                .when(containers).restartContainer(any(), any(), any(), anyInt());
        assertThatThrownBy(() -> service.sync(HOST)).isInstanceOf(ProxyException.class);

        container(ProxyType.TRAEFIK, "exited");
        service.sync(HOST);

        // 1st restart failed inside the failed sync, 2nd is the repair
        verify(containers, times(2)).restartContainer(eq(HOST), eq(ENDPOINT), eq("proxy1"), anyInt());
    }

    @Test
    void anExitedTraefikThatShipirDidNotStopStaysStopped() {
        instance(ProxyType.TRAEFIK);
        container(ProxyType.TRAEFIK, "exited");

        service.sync(HOST);

        verify(containers, never()).restartContainer(any(), any(), any(), anyInt());
    }

    @Test
    void aFailedPurgeWriteAfterStoppingARestartingContainerStillStartsItAgain() {
        instance(ProxyType.TRAEFIK);
        container(ProxyType.TRAEFIK, "restarting");
        doThrow(new DockerConnectionException(DockerErrorCode.UNREACHABLE, "x", null))
                .when(fileService).writeFiles(any(), any(), any(), any(), any(), anyLong());

        assertThatThrownBy(() -> service.purgeCertificateFiles(HOST, List.of(UUID.randomUUID())))
                .isInstanceOfSatisfying(ProxyException.class,
                        e -> assertThat(e.code()).isEqualTo("PROXY_SYNC_FAILED"));

        InOrder order = inOrder(containers, fileService);
        order.verify(containers).stopContainer(eq(HOST), eq(ENDPOINT), eq("proxy1"), anyInt());
        order.verify(fileService).writeFiles(any(), any(), any(), any(), any(), anyLong());
        order.verify(containers).restartContainer(eq(HOST), eq(ENDPOINT), eq("proxy1"), anyInt());
        verify(exec, never()).run(any(), any(), any(), any(), any());
    }

    @Test
    void uploadedCertificatesAreWrittenDecryptedBeforeTheFileThatReferencesThem() {
        ProxyInstance p = instance(ProxyType.TRAEFIK);
        container(ProxyType.TRAEFIK, "running");
        ProxyCertificate cert = ProxyCertificate.create(HOST, "wild", "CERT-PEM", cipher.encrypt(KEY_PEM),
                List.of("app.example.com"), Instant.parse("2030-01-01T00:00:00Z"));
        UUID certId = UUID.randomUUID();
        ReflectionTestUtils.setField(cert, "id", certId);
        when(certificates.findByHostId(HOST)).thenReturn(List.of(cert));
        ProxyRoute route = ProxyRoute.create(HOST, "app.example.com", List.of(), "web", 80, BackendScheme.HTTP, null,
                null, CertMode.CUSTOM, certId, true, null, null);
        when(routes.findByHostId(HOST)).thenReturn(List.of(route));

        service.sync(HOST);

        List<ContainerFileWrite> w = writes();
        assertThat(w).extracting(ContainerFileWrite::path)
                .containsExactly("certs/" + certId + ".crt", "certs/" + certId + ".key", "custom.yml", "managed.yml");
        assertThat(text(w.get(0))).isEqualTo("CERT-PEM");
        assertThat(text(w.get(1))).isEqualTo(KEY_PEM);
        assertThat(w.get(1).mode()).isEqualTo(0600);
        assertThat(text(w.get(3))).contains("/etc/shipir-proxy/certs/" + certId + ".crt");
        assertThat(p.getHostId()).isEqualTo(HOST);
    }

    @Test
    void dockerFailuresBecomeSyncFailedWithoutLeakingKeyMaterial() {
        instance(ProxyType.TRAEFIK);
        container(ProxyType.TRAEFIK, "running");
        doAnswer(inv -> {
            throw new DockerConnectionException(DockerErrorCode.UNREACHABLE, KEY_PEM, null);
        }).when(fileService).writeFiles(any(), any(), any(), any(), any(), anyLong());

        assertThatThrownBy(() -> service.sync(HOST)).isInstanceOfSatisfying(ProxyException.class, e -> {
            assertThat(e.code()).isEqualTo("PROXY_SYNC_FAILED");
            assertThat(e.getMessage()).doesNotContain("TOP-SECRET");
        });
    }

    @Test
    void missingProxyContainerIsReported() {
        instance(ProxyType.TRAEFIK);
        when(containers.listContainers(HOST, ENDPOINT)).thenReturn(List.of());

        assertThatThrownBy(() -> service.sync(HOST)).isInstanceOfSatisfying(ProxyException.class,
                e -> assertThat(e.code()).isEqualTo("PROXY_SYNC_FAILED"));
    }

    @Test
    void noInstanceIsNotFound() {
        when(instances.findByHostId(HOST)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.sync(HOST)).isInstanceOfSatisfying(ProxyException.class, e -> {
            assertThat(e.code()).isEqualTo("PROXY_NOT_FOUND");
            assertThat(e.status().value()).isEqualTo(404);
        });
    }

    @Test
    void syncsOfOneHostNeverOverlapButOtherHostsRunInParallel() throws Exception {
        instance(ProxyType.TRAEFIK);
        container(ProxyType.TRAEFIK, "running");
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger maxInside = new AtomicInteger();
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            maxInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
            firstEntered.countDown();
            release.await(5, TimeUnit.SECONDS);
            inside.decrementAndGet();
            return null;
        }).when(fileService).writeFiles(any(), any(), any(), any(), any(), anyLong());

        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            threads.add(Thread.ofVirtual().start(() -> service.sync(HOST)));
        }
        assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(150);
        assertThat(inside.get()).isEqualTo(1);
        // another host is not blocked by the held lock
        UUID other = UUID.randomUUID();
        assertThat(service.exclusive(other, () -> "ran")).isEqualTo("ran");
        release.countDown();
        for (Thread t : threads) {
            t.join(5000);
        }
        assertThat(maxInside.get()).isEqualTo(1);
    }

    @Test
    void connectionCodeInTheSyncFailureIsOnlyShownToAdmin() {
        instance(ProxyType.TRAEFIK);
        container(ProxyType.TRAEFIK, "running");
        doThrow(new DockerConnectionException(DockerErrorCode.TLS_ERROR, "x", null))
                .when(fileService).writeFiles(any(), any(), any(), any(), any(), anyLong());

        when(access.isAdmin()).thenReturn(false);
        assertThatThrownBy(() -> service.sync(HOST)).isInstanceOfSatisfying(ProxyException.class,
                e -> assertThat(e.getMessage()).contains("UNREACHABLE").doesNotContain("TLS_ERROR"));

        when(access.isAdmin()).thenReturn(true);
        assertThatThrownBy(() -> service.sync(HOST)).isInstanceOfSatisfying(ProxyException.class,
                e -> assertThat(e.getMessage()).contains("TLS_ERROR"));
    }

    @Test
    void aStopShipirCouldNotUndoIsForgottenWithTheRemovedHost() {
        instance(ProxyType.TRAEFIK);
        container(ProxyType.TRAEFIK, "restarting");
        doThrow(new DockerConnectionException(DockerErrorCode.UNREACHABLE, "x", null))
                .doNothing()
                .when(fileService).writeFiles(any(), any(), any(), any(), any(), anyLong());
        doThrow(new DockerConnectionException(DockerErrorCode.UNREACHABLE, "y", null))
                .when(containers).restartContainer(any(), any(), any(), anyInt());
        assertThatThrownBy(() -> service.sync(HOST)).isInstanceOf(ProxyException.class);
        assertThat(stoppedByShipir()).contains(HOST);

        service.onHostRemoved(new HostRemovedEvent(HOST));

        assertThat(stoppedByShipir()).isEmpty();
        container(ProxyType.TRAEFIK, "exited");
        service.sync(HOST);
        // only the failed restart inside the failed sync; a proxy that is no longer remembered as ours stays stopped
        verify(containers, times(1)).restartContainer(eq(HOST), eq(ENDPOINT), eq("proxy1"), anyInt());
    }

    @Test
    void theLockOfAnIdleHostIsNotKeptAfterUse() {
        service.exclusive(HOST, () -> "ran");

        assertThat(lockEntries()).isEmpty();
    }

    @Test
    void theLockOfAHostIsReleasedEvenWhenTheActionFails() {
        assertThatThrownBy(() -> service.exclusive(HOST, () -> {
            throw new IllegalStateException("boom");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(lockEntries()).isEmpty();
    }

    @Test
    void aNestedCallKeepsTheLockUntilTheOuterOneReturns() {
        service.exclusive(HOST, () -> {
            service.exclusive(HOST, () -> "inner");
            assertThat(lockEntries()).containsKey(HOST);
            return "outer";
        });

        assertThat(lockEntries()).isEmpty();
    }

    @SuppressWarnings("unchecked")
    private Set<UUID> stoppedByShipir() {
        return (Set<UUID>) ReflectionTestUtils.getField(service, "stoppedByShipir");
    }

    private Map<UUID, ?> lockEntries() {
        return (Map<UUID, ?>) ReflectionTestUtils.getField(service, "locks");
    }

    // ---- trust anchor: the recorded container id (shipr-miho.12) ----

    private void twoLabelledContainers(String service) {
        when(containers.listContainers(HOST, ENDPOINT)).thenReturn(List.of(
                labelled("forged", "running", service), labelled("proxy1", "running", service)));
    }

    @Test
    void writesAndReloadOnlyTargetTheContainerWhoseIdIsRecorded() {
        ProxyInstance p = instance(ProxyType.CADDY);
        p.setContainerId("proxy1");
        twoLabelledContainers("caddy");
        // the forged one is listed first and mounts the volume too: only the record decides
        when(containers.inspect(HOST, ENDPOINT, "forged")).thenReturn(details("forged", true));
        execRuns(0, "ok");

        service.sync(HOST);

        verify(fileService).writeFiles(eq(HOST), eq(ENDPOINT), eq("proxy1"), any(), any(), anyLong());
        verify(fileService, never()).writeFiles(eq(HOST), eq(ENDPOINT), eq("forged"), any(), any(), anyLong());
        verify(exec).run(eq(HOST), eq(ENDPOINT), eq("proxy1"), any(), any());
        verify(exec, never()).run(eq(HOST), eq(ENDPOINT), eq("forged"), any(), any());
    }

    @Test
    void aStaleRecordIsReResolvedToTheContainerMountingTheConfigVolumeAndRecorded() {
        ProxyInstance p = instance(ProxyType.TRAEFIK);
        p.setContainerId("long-gone");
        twoLabelledContainers("traefik");
        when(containers.inspect(HOST, ENDPOINT, "proxy1")).thenReturn(details("proxy1", true));

        service.sync(HOST);

        verify(fileService).writeFiles(eq(HOST), eq(ENDPOINT), eq("proxy1"), any(), any(), anyLong());
        verify(fileService, never()).writeFiles(eq(HOST), eq(ENDPOINT), eq("forged"), any(), any(), anyLong());
        assertThat(p.getContainerId()).isEqualTo("proxy1");
        verify(instances).save(p);
    }

    @Test
    void aMissingRecordIsResolvedTheSameWay() {
        ProxyInstance p = instance(ProxyType.TRAEFIK);
        twoLabelledContainers("traefik");
        when(containers.inspect(HOST, ENDPOINT, "proxy1")).thenReturn(details("proxy1", true));

        service.sync(HOST);

        assertThat(p.getContainerId()).isEqualTo("proxy1");
    }

    @Test
    void aLookalikeThatDoesNotMountTheConfigVolumeNeverReceivesFilesOrExec() {
        instance(ProxyType.CADDY).setContainerId("long-gone");
        when(containers.listContainers(HOST, ENDPOINT)).thenReturn(List.of(labelled("forged", "running", "caddy")));

        assertThatThrownBy(() -> service.sync(HOST)).isInstanceOfSatisfying(ProxyException.class,
                e -> assertThat(e.code()).isEqualTo("PROXY_SYNC_FAILED"));
        assertThatThrownBy(() -> service.execInProxy(HOST, ProxyType.CADDY, List.of("caddy", "version")))
                .isInstanceOf(ProxyException.class);
        assertThatThrownBy(() -> service.proxyContainerId(HOST, ProxyType.CADDY)).isInstanceOf(ProxyException.class);

        verify(fileService, never()).writeFiles(any(), any(), any(), any(), any(), anyLong());
        verify(exec, never()).run(any(), any(), any(), any(), any());
        verify(containers, never()).restartContainer(any(), any(), any(), anyInt());
    }

    @Test
    void moreThanOneContainerMountingTheConfigVolumeFailsClosed() {
        ProxyInstance p = instance(ProxyType.TRAEFIK);
        twoLabelledContainers("traefik");
        when(containers.inspect(HOST, ENDPOINT, "forged")).thenReturn(details("forged", true));
        when(containers.inspect(HOST, ENDPOINT, "proxy1")).thenReturn(details("proxy1", true));

        assertThatThrownBy(() -> service.sync(HOST)).isInstanceOfSatisfying(ProxyException.class,
                e -> assertThat(e.code()).isEqualTo("PROXY_SYNC_FAILED"));

        verify(fileService, never()).writeFiles(any(), any(), any(), any(), any(), anyLong());
        assertThat(p.getContainerId()).isNull();
    }

    @Test
    void aConfigVolumeThatIsNotLabelledAsTheProxysIsNotTrusted() {
        instance(ProxyType.TRAEFIK);
        container(ProxyType.TRAEFIK, "running");
        when(volumes.list(HOST, ENDPOINT)).thenReturn(List.of(configVolume(null)));

        assertThatThrownBy(() -> service.sync(HOST)).isInstanceOf(ProxyException.class);

        verify(fileService, never()).writeFiles(any(), any(), any(), any(), any(), anyLong());
    }

    @Test
    void recordProxyContainerDropsTheOldIdAndRecordsTheNewContainer() {
        ProxyInstance p = instance(ProxyType.TRAEFIK);
        p.setContainerId("replaced");
        when(containers.listContainers(HOST, ENDPOINT)).thenReturn(List.of(
                labelled("replaced", "exited", "traefik"), labelled("proxy1", "running", "traefik")));
        when(containers.inspect(HOST, ENDPOINT, "proxy1")).thenReturn(details("proxy1", true));

        service.recordProxyContainer(HOST);

        assertThat(p.getContainerId()).isEqualTo("proxy1");
        verify(instances).save(p);
        verify(fileService, never()).writeFiles(any(), any(), any(), any(), any(), anyLong());
    }
}
