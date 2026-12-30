package dev.bethge.shipir.compose;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BuildTargetsTest {

    @TempDir
    Path temp;

    private Path dir;

    private BuildTargets targets(String services) throws IOException {
        dir = Files.createDirectories(temp.resolve("deployment"));
        Files.createDirectories(dir.resolve("repo/app"));
        Files.writeString(dir.resolve("repo/app/Dockerfile"), "FROM scratch\n");
        Files.writeString(dir.resolve("repo/Other.Dockerfile"), "FROM scratch\n");
        JsonNode config = JsonMapper.builder().build().readTree("{\"services\": {" + services.replace("DIR", dir.toString()) + "}}");
        return BuildTargets.of(config, dir);
    }

    private static String service(String name, String image, String build) {
        return "\"" + name + "\": {" + (image == null ? "" : "\"image\": \"" + image + "\", ") + "\"build\": " + build + "}";
    }

    @Test
    void aServiceWithoutImageIsAlwaysBuilt() throws IOException {
        BuildTargets targets = targets(service("app", null, "{\"context\": \"DIR/missing\"}")
                + ", \"plain\": {\"image\": \"nginx\"}");

        assertThat(targets.build()).isEqualTo(new BuildTargets.All());
        assertThat(targets.skipped()).isEmpty();
    }

    @Test
    void noBuildSectionOrOnlyLeftOutServicesMeansNothingAndNeverAll() throws IOException {
        assertThat(targets("\"plain\": {\"image\": \"nginx\"}").build()).isEqualTo(new BuildTargets.Nothing());
        assertThat(targets(service("pasted", "a", "{\"context\": \"DIR/missing\"}")).build())
                .isEqualTo(new BuildTargets.Nothing());
        assertThatThrownBy(() -> new BuildTargets.Only(java.util.List.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void namesThatCannotBeArgumentsAreBuiltWithAllAndRefusedNextToALeftOutService() throws IOException {
        String longName = "w".repeat(64);
        String odd = String.join(", ", service(longName, null, "{\"context\": \"DIR\"}"),
                service(".dot", null, "{\"context\": \"DIR\"}"), service("-dash", null, "{\"context\": \"DIR\"}"));

        assertThat(targets(odd).build()).isEqualTo(new BuildTargets.All());
        assertThat(targets(odd + ", " + service("pasted", "a", "{\"context\": \"DIR/missing\"}")).build())
                .isEqualTo(new BuildTargets.Unnameable(java.util.List.of(longName, ".dot", "-dash")));
        // a left out service is never named, so its name does not matter
        assertThat(targets(service("app", null, "{\"context\": \"DIR\"}") + ", "
                + service(".pasted", "a", "{\"context\": \"DIR/missing\"}")).build())
                .isEqualTo(new BuildTargets.Only(java.util.List.of("app")));
    }

    @Test
    void aServiceWithImageIsBuiltOnlyWhenContextAndDockerfileAreThere() throws IOException {
        BuildTargets targets = targets(String.join(", ",
                service("there", "a", "{\"context\": \"DIR/repo/app\"}"),
                service("parent", "b", "{\"context\": \"DIR/repo/app\", \"dockerfile\": \"../Other.Dockerfile\"}"),
                service("inline", "c", "{\"context\": \"DIR/repo\", \"dockerfile_inline\": \"FROM scratch\"}"),
                service("noContext", "d", "{\"context\": \"DIR/nope\"}"),
                service("noDockerfile", "e", "{\"context\": \"DIR/repo\"}"),
                service("otherName", "f", "{\"context\": \"DIR/repo/app\", \"dockerfile\": \"Nope\"}"),
                service("inlineNoContext", "g", "{\"context\": \"DIR/nope\", \"dockerfile_inline\": \"FROM scratch\"}")));

        assertThat(targets.build()).isEqualTo(new BuildTargets.Only(java.util.List.of("there", "parent", "inline")));
        assertThat(targets.skipped()).containsExactly("noContext", "noDockerfile", "otherName", "inlineNoContext");
    }

    @Test
    void remoteContextsAndPathsThatLeaveTheDirectoryCountAsPresent() throws IOException {
        Path outside = Files.createDirectories(temp.resolve("outside"));
        dir = Files.createDirectories(temp.resolve("deployment"));
        Files.createSymbolicLink(dir.resolve("link"), outside);
        Files.createSymbolicLink(dir.resolve("dangling"), temp.resolve("nowhere"));

        BuildTargets targets = targets(String.join(", ",
                service("url", "a", "{\"context\": \"https://example.com/repo.git#main\"}"),
                service("outside", "b", "{\"context\": \"" + temp.resolve("absent") + "\"}"),
                service("dotdot", "c", "{\"context\": \"DIR/../absent\"}"),
                service("link", "d", "{\"context\": \"DIR/link\"}"),
                service("dangling", "e", "{\"context\": \"DIR/dangling/app\"}")));

        assertThat(targets.build()).isEqualTo(new BuildTargets.All());
        assertThat(targets.skipped()).isEmpty();
    }
}
