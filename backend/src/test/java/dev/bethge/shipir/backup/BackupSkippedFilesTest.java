package dev.bethge.shipir.backup;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A stacks file that is unreadable, vanishes or changes during the walk does not abort the export. */
class BackupSkippedFilesTest extends BackupTestBase {

    @Autowired javax.sql.DataSource dataSource;
    @Autowired dev.bethge.shipir.compose.DeploymentProperties properties;
    @Autowired java.time.Clock clock;
    @Autowired dev.bethge.shipir.audit.AuditService audit;
    @Autowired dev.bethge.shipir.auth.UserRepository userRepository;

    // Built directly: the injected bean is an AOP proxy, so a field set on it would not reach the target.
    private BackupService service;

    @BeforeEach
    void newService() {
        service = new BackupService(dataSource, properties, clock, audit, userRepository);
    }

    private Path locked;

    @AfterEach
    void cleanUp() throws Exception {
        if (locked != null) {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @Test
    void unreadableDirectoryAndVanishedFileAreSkippedAndListedInTheManifest() throws Exception {
        Path host = Files.createDirectories(STACKS.resolve("skip1"));
        Files.writeString(Files.createDirectories(host.resolve("ok")).resolve("compose.yaml"), "services: {}\n");
        locked = Files.createDirectories(host.resolve("locked"));
        Files.writeString(locked.resolve("secret.txt"), "TOPSECRET-CONTENT");
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));
        Assumptions.assumeFalse(Files.isReadable(locked), "running as a user that ignores permissions");
        Path vanishing = Files.writeString(host.resolve("ok/gone.txt"), "soon gone");
        service.beforeFileOpen = p -> {
            if (p.equals(vanishing)) {
                try {
                    Files.delete(p);
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
        };

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<BackupService.Skipped> skipped = service.write(out, PASSPHRASE.toCharArray());

        Map<String, byte[]> files = decryptAndUntar(out.toByteArray(), PASSPHRASE); // MAC and tar trailer are valid
        assertThat(files).containsKey("stacks/skip1/ok/compose.yaml").doesNotContainKey("stacks/skip1/ok/gone.txt");
        String manifest = new String(files.get("manifest.json"), StandardCharsets.UTF_8);
        assertThat(JsonPath.<List<String>>read(manifest, "$.skipped[?(@.reason=='unreadable')].path"))
                .containsExactly("stacks/skip1/locked");
        assertThat(JsonPath.<List<String>>read(manifest, "$.skipped[?(@.reason=='vanished')].path"))
                .containsExactly("stacks/skip1/ok/gone.txt");
        assertThat(manifest).doesNotContain("TOPSECRET").doesNotContain("soon gone");
        assertThat(skipped).hasSize(2);
        assertThat(new java.util.ArrayList<>(files.keySet()).indexOf("manifest.json"))
                .as("manifest is written last").isEqualTo(files.size() - 1);
    }

    @Test
    void fileThatShrinksWhileArchivedKeepsTheArchiveValidAndIsListedAsChanged() throws Exception {
        Path host = Files.createDirectories(STACKS.resolve("skip2"));
        Path shrinking = Files.writeString(host.resolve("shrink.txt"), "x".repeat(5000));
        Files.writeString(host.resolve("after.txt"), "after");
        service.beforeFileOpen = p -> {
            if (p.equals(shrinking)) {
                try {
                    Files.writeString(p, "tiny");
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
        };

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        service.write(out, PASSPHRASE.toCharArray());

        Map<String, byte[]> files = decryptAndUntar(out.toByteArray(), PASSPHRASE);
        assertThat(files.get("stacks/skip2/after.txt")).isEqualTo("after".getBytes(StandardCharsets.UTF_8));
        assertThat(JsonPath.<List<String>>read(new String(files.get("manifest.json"), StandardCharsets.UTF_8),
                "$.skipped[?(@.reason=='changed')].path")).containsExactly("stacks/skip2/shrink.txt");
    }

    @Test
    void auditDetailsNameTheSkippedPathsButNoContent() throws Exception {
        Path host = Files.createDirectories(STACKS.resolve("skip3"));
        Path vanishing = Files.writeString(host.resolve("gone.txt"), "CONTENT-MARKER");
        service.beforeFileOpen = p -> {
            if (p.equals(vanishing)) {
                try {
                    Files.delete(p);
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
        };
        jdbc.update("DELETE FROM audit_log WHERE action = 'BACKUP_EXPORT_RESULT'");

        service.export(PASSPHRASE.toCharArray()).writeTo(new ByteArrayOutputStream());

        String details = jdbc.queryForObject("SELECT details::text FROM audit_log "
                + "WHERE action = 'BACKUP_EXPORT_RESULT' AND outcome = 'SUCCESS'", String.class);
        assertThat(details).contains("stacks/skip3/gone.txt").contains("vanished").doesNotContain("CONTENT-MARKER");
    }
}
