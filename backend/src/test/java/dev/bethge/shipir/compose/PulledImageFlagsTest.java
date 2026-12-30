package dev.bethge.shipir.compose;

import com.jayway.jsonpath.JsonPath;
import dev.bethge.shipir.docker.client.ImageService;
import dev.bethge.shipir.docker.dto.ImageDto;
import dev.bethge.shipir.host.ImageUpdateFlags;
import dev.bethge.shipir.host.ImageUpdates;
import dev.bethge.shipir.streaming.ComposeOutputStreamService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A successful compose pull drops the "update available" flag of exactly the images it pulled. */
@Timeout(60)
class PulledImageFlagsTest extends DeploymentTestBase {

    private static final String NGINX = "docker.io/library/nginx:latest";
    private static final String REDIS = "docker.io/library/redis:7";
    private static final String BUILT = "docker.io/library/built:latest";
    private static final String NEVER = "docker.io/library/never:latest";
    private static final String GATED = "docker.io/library/gated:latest";
    private static final Set<String> ALL = Set.of(NGINX, REDIS, BUILT, NEVER, GATED);
    private static final String MIXED_YAML = """
            services:
              web:
                image: nginx
              cache:
                image: redis:7
              app:
                image: built
                build: .
              local:
                image: never
                pull_policy: never
              debug:
                image: gated
                profiles: [debug]
            """;

    @MockitoBean
    ComposeOutputStreamService streams;
    @MockitoBean
    ImageService images;
    @Autowired
    ImageUpdates updates;
    @Autowired
    DeploymentRunService runs;

    private final UUID otherHost = UUID.randomUUID();

    @BeforeEach
    void stubStreams() {
        when(streams.start(any())).thenReturn((Consumer<String>) line -> { });
    }

    private String deployed(Login l, String yaml) throws Exception {
        String body = mvc.perform(l.write(post(url())).contentType(APPLICATION_JSON).content(createJson("web", yaml, null)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(body, "$.id");
        mvc.perform(l.write(post(url() + "/" + id + "/deploy"))).andExpect(status().isAccepted());
        awaitResults(1);
        commands.clear();
        ImageUpdateFlags.flag(updates, hostId, ALL);
        ImageUpdateFlags.flag(updates, otherHost, ALL);
        return id;
    }

    private void awaitResults(int n) {
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE action LIKE '%\\_RESULT'", Integer.class))
                        .isEqualTo(n));
    }

    private void act(Login l, String path) throws Exception {
        mvc.perform(l.write(post(url() + "/" + path))).andExpect(status().isAccepted());
        awaitResults(2);
    }

    private Set<String> flagged(UUID host) {
        return ALL.stream().filter(k -> updates.hasUpdate(host, k)).collect(java.util.stream.Collectors.toSet());
    }

    @Test
    void imagesPageShowsNoUpdateAfterPullAndRedeploy() throws Exception {
        Login op = login("operator");
        String id = deployed(op, YAML);
        when(images.list(any(), any())).thenReturn(List.of(
                new ImageDto("a", List.of("nginx:latest"), 1L, null, true),
                new ImageDto("b", List.of("redis:7"), 1L, null, true)));

        act(op, id + "/pull-update");

        String body = mvc.perform(get("/api/hosts/" + hostId + "/images").session(op.session()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<List<Boolean>>read(body, "$[*].updateAvailable")).containsExactly(false, true);
        assertThat(flagged(otherHost)).isEqualTo(ALL);
    }

    @Test
    void failedPullKeepsTheFlags() throws Exception {
        Login op = login("operator");
        String id = deployed(op, YAML);
        pullFails = true;

        act(op, id + "/pull-update");

        assertThat(flagged(hostId)).isEqualTo(ALL);
    }

    @Test
    void failedUpAfterASuccessfulPullStillClearsWhatWasPulled() throws Exception {
        Login op = login("operator");
        String id = deployed(op, YAML);
        upFails = true;

        act(op, id + "/pull-update");

        assertThat(flagged(hostId)).doesNotContain(NGINX).contains(REDIS);
    }

    @Test
    void servicesThatComposeDoesNotPullKeepTheirFlag() throws Exception {
        Login admin = login("admin");
        String id = deployed(admin, MIXED_YAML);

        act(admin, id + "/pull-update");

        assertThat(flagged(hostId)).containsExactlyInAnyOrder(BUILT, NEVER, GATED);
    }

    @Test
    void pullOfOneServiceClearsOnlyItsImage() throws Exception {
        Login admin = login("admin");
        String id = deployed(admin, MIXED_YAML);

        act(admin, id + "/services/cache/pull");

        assertThat(flagged(hostId)).containsExactlyInAnyOrder(NGINX, BUILT, NEVER, GATED);
        assertThat(flagged(otherHost)).isEqualTo(ALL);
    }

    @Test
    void automaticUpdateLeavesTheFlagToItsScheduler() throws Exception {
        Login op = login("operator");
        String id = deployed(op, YAML);

        assertThat(runs.autoPullUpdate(UUID.fromString(id)).get(10, TimeUnit.SECONDS).success()).isTrue();

        assertThat(flagged(hostId)).isEqualTo(ALL);
    }
}
