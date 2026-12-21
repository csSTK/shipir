package dev.bethge.shipir.compose.validation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Lifecycle hooks (shipr-miho.6): a privileged post_start/pre_stop hook is a privileged docker exec and needs ADMIN. */
class ComposeSecurityPolicyHooksTest {

    @TempDir
    Path dir;

    private List<String> check(String hookKey, String hook) {
        String json = "{\"services\":{\"web\":{\"image\":\"alpine\",\"" + hookKey + "\":[" + hook + "]}}}";
        return ComposeSecurityPolicy.violationsOf(JsonMapper.builder().build().readTree(json), dir);
    }

    @ParameterizedTest
    @ValueSource(strings = {"post_start", "pre_stop"})
    void deniesPrivilegedHook(String key) {
        assertThat(check(key, "{\"command\":[\"id\"],\"privileged\":true}")).containsExactly("web: " + key + " privileged");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"true\"", "\"True\"", "\" true \"", "\"1\"", "\"yes\"", "1"})
    void deniesPrivilegedHookGivenAsInterpolatedString(String value) {
        assertThat(check("post_start", "{\"command\":[\"id\"],\"privileged\":" + value + "}"))
                .containsExactly("web: post_start privileged");
    }

    @Test
    void deniesWhenOnlyTheSecondHookIsPrivileged() {
        assertThat(check("pre_stop", "{\"command\":[\"a\"]},{\"command\":[\"b\"],\"privileged\":true}"))
                .containsExactly("web: pre_stop privileged");
    }

    @Test
    void allowsHookWithRootUserButNotPrivileged() {
        assertThat(check("post_start", "{\"command\":[\"id\"],\"user\":\"root\"}")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"false", "\"false\"", "\"0\"", "null"})
    void allowsHookWithPrivilegedFalse(String value) {
        assertThat(check("pre_stop", "{\"command\":[\"id\"],\"privileged\":" + value + "}")).isEmpty();
    }
}
