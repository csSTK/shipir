package dev.bethge.shipir.host;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Deleting an environment removes the deployment directories (decrypted {@code .env}, Git checkouts) and the stored
 * volume backups of that host from disk. Hosts are inserted with SQL (TCP, never contacted): no Docker needed.
 */
class HostDeleteFilesTest extends HostApiTestBase {

    private static final Path STACKS = tempDir("shipir-host-delete-stacks");
    private static final Path BACKUPS = tempDir("shipir-host-delete-backups");
    private static final Path OUTSIDE = tempDir("shipir-host-delete-outside");

    @DynamicPropertySource
    static void dirs(DynamicPropertyRegistry registry) {
        registry.add("shipir.stacks.base-dir", STACKS::toString);
        registry.add("shipir.volume-backup.dir", BACKUPS::toString);
    }

    private static Path tempDir(String prefix) {
        try {
            return Files.createTempDirectory(prefix);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM audit_log");
    }

    private UUID insertTcpHost(String name) {
        return jdbc.queryForObject("""
                INSERT INTO docker_hosts (name, connection_type, host, port, tls_ca_encrypted, tls_cert_encrypted,
                    tls_key_encrypted, owner_user_id)
                SELECT ?, 'TCP', 'docker.invalid', 2376, '\\x01'::bytea, '\\x01'::bytea, '\\x01'::bytea, id
                FROM users WHERE username = 'admin' RETURNING id
                """, UUID.class, name);
    }

    private static Path write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content);
    }

    @Test
    void deletingAHostRemovesItsStacksAndStoredVolumeBackups() throws Exception {
        UUID host = insertTcpHost("doomed");
        UUID other = insertTcpHost("kept");
        write(STACKS.resolve(host + "/app/.env"), "SECRET=1");
        write(STACKS.resolve(host + "/app/compose.yaml"), "services: {}");
        write(STACKS.resolve(host + "/app/repo/.git/config"), "[core]");
        write(STACKS.resolve(host + "/.staging/app/.env"), "SECRET=2");
        write(BACKUPS.resolve(host + "/data/data-20260101T000000Z.tar"), "tar");
        write(STACKS.resolve(other + "/app/.env"), "SECRET=3");
        write(BACKUPS.resolve(other + "/data/data-20260101T000000Z.tar"), "tar");

        mvc.perform(login("admin").write(delete("/api/hosts/" + host)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.leftovers").isEmpty());

        assertThat(STACKS.resolve(host.toString())).doesNotExist();
        assertThat(BACKUPS.resolve(host.toString())).doesNotExist();
        assertThat(STACKS.resolve(other + "/app/.env")).exists();
        assertThat(BACKUPS.resolve(other + "/data/data-20260101T000000Z.tar")).exists();
    }

    @Test
    void symlinkInsideTheHostDirIsRemovedAsLinkAndItsTargetIsUntouched() throws Exception {
        UUID host = insertTcpHost("linked");
        Path target = write(OUTSIDE.resolve("precious/keep.txt"), "keep");
        write(STACKS.resolve(host + "/app/.env"), "SECRET=1");
        Files.createSymbolicLink(STACKS.resolve(host + "/app/escape"), target.getParent());
        Files.createSymbolicLink(STACKS.resolve(host + "/escape-dir"), target.getParent());
        write(BACKUPS.resolve(host + "/placeholder/x"), "x");
        Files.createSymbolicLink(BACKUPS.resolve(host + "/linked-volume"), target.getParent());

        mvc.perform(login("admin").write(delete("/api/hosts/" + host)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.leftovers").isEmpty());

        assertThat(STACKS.resolve(host.toString())).doesNotExist();
        assertThat(BACKUPS.resolve(host.toString())).doesNotExist();
        assertThat(target).hasContent("keep");
    }

    @Test
    void hostWhoseStacksDirIsASymlinkLeavesTheTargetAloneAndDeletesTheLink() throws Exception {
        UUID host = insertTcpHost("linked-root");
        Path target = write(OUTSIDE.resolve("root-target/keep.txt"), "keep");
        Files.createSymbolicLink(STACKS.resolve(host.toString()), target.getParent());

        mvc.perform(login("admin").write(delete("/api/hosts/" + host)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.leftovers").isEmpty());

        assertThat(target).hasContent("keep");
        assertThat(Files.exists(STACKS.resolve(host.toString()), java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
    }

    @Test
    void deletingAHostWithoutFilesOnDiskStillSucceeds() throws Exception {
        UUID host = insertTcpHost("empty");
        mvc.perform(login("admin").write(delete("/api/hosts/" + host)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.leftovers").isEmpty());
    }

    @Test
    void undeletableDirectoryDoesNotBlockTheDeleteAndIsListedAsLeftoverAndAudited() throws Exception {
        UUID host = insertTcpHost("stuck");
        Path locked = STACKS.resolve(host + "/app");
        write(locked.resolve(".env"), "SECRET=1");
        write(BACKUPS.resolve(host + "/data/data-20260101T000000Z.tar"), "tar");
        Path lockedBackups = BACKUPS.resolve(host + "/data");
        java.util.Set<java.nio.file.attribute.PosixFilePermission> readOnly =
                java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x");
        java.util.Set<java.nio.file.attribute.PosixFilePermission> writable =
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x");
        Files.setPosixFilePermissions(locked, readOnly);
        Files.setPosixFilePermissions(lockedBackups, readOnly);
        try {
            mvc.perform(login("admin").write(delete("/api/hosts/" + host)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.leftovers[0]").value("deployment directories"))
                    .andExpect(jsonPath("$.leftovers[1]").value("volume backups"));

            assertThat(jdbc.queryForObject("SELECT count(*) FROM docker_hosts WHERE id = ?", Integer.class, host))
                    .isZero();
            assertThat(jdbc.queryForObject(
                    "SELECT details->'leftovers'::text FROM audit_log WHERE action = 'HOST_DELETE'", String.class))
                    .contains("deployment directories").contains("volume backups");
        } finally {
            Files.setPosixFilePermissions(locked, writable);
            Files.setPosixFilePermissions(lockedBackups, writable);
        }
    }

    @Test
    void failingDeleteTransactionLeavesNoMarkerInEitherDirectory() throws Exception {
        UUID host = insertTcpHost("rollback");
        write(STACKS.resolve(host + "/app/.env"), "SECRET=1");
        write(BACKUPS.resolve(host + "/data/data-20260101T000000Z.tar"), "tar");
        jdbc.execute("CREATE FUNCTION fail_host_delete() RETURNS trigger LANGUAGE plpgsql AS "
                + "$$ BEGIN RAISE EXCEPTION 'blocked'; END $$");
        jdbc.execute("CREATE TRIGGER fail_host_delete BEFORE DELETE ON docker_hosts "
                + "FOR EACH ROW EXECUTE FUNCTION fail_host_delete()");
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> mvc.perform(login("admin").write(delete("/api/hosts/" + host)))); // 5xx: the delete failed
        } finally {
            jdbc.execute("DROP TRIGGER fail_host_delete ON docker_hosts");
            jdbc.execute("DROP FUNCTION fail_host_delete()");
        }

        assertThat(STACKS.resolve(host + "/app/.env")).exists();
        assertThat(STACKS.resolve(host + "/.shipir-deleted")).doesNotExist();
        assertThat(BACKUPS.resolve(host + "/.shipir-deleted")).doesNotExist();
    }

    @Test
    void deletingAnUnknownHostMarksNothing() throws Exception {
        UUID unknown = UUID.randomUUID();
        write(STACKS.resolve(unknown + "/app/.env"), "SECRET=1");
        write(BACKUPS.resolve(unknown + "/data/x.tar"), "tar");

        mvc.perform(login("admin").write(delete("/api/hosts/" + unknown))).andExpect(status().is4xxClientError());

        assertThat(STACKS.resolve(unknown + "/.shipir-deleted")).doesNotExist();
        assertThat(BACKUPS.resolve(unknown + "/.shipir-deleted")).doesNotExist();
    }

    @Test
    void leftoverDirectoriesOfASuccessfulDeleteCarryTheMarker() throws Exception {
        UUID host = insertTcpHost("stuck-marked");
        Path app = STACKS.resolve(host + "/app");
        write(app.resolve(".env"), "SECRET=1");
        Path data = BACKUPS.resolve(host + "/data");
        write(data.resolve("data-20260101T000000Z.tar"), "tar");
        java.util.Set<java.nio.file.attribute.PosixFilePermission> readOnly =
                java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x");
        java.util.Set<java.nio.file.attribute.PosixFilePermission> writable =
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x");
        Files.setPosixFilePermissions(app, readOnly);
        Files.setPosixFilePermissions(data, readOnly);
        try {
            mvc.perform(login("admin").write(delete("/api/hosts/" + host))).andExpect(status().isOk());

            assertThat(STACKS.resolve(host + "/.shipir-deleted")).exists();
            assertThat(BACKUPS.resolve(host + "/.shipir-deleted")).exists();
        } finally {
            Files.setPosixFilePermissions(app, writable);
            Files.setPosixFilePermissions(data, writable);
        }
    }
}
