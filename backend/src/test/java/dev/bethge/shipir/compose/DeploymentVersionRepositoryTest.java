package dev.bethge.shipir.compose;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** "Newest first" is the order in which versions were saved, whatever the clock said. */
class DeploymentVersionRepositoryTest extends DeploymentTestBase {

    @Autowired
    DeploymentVersionRepository versions;
    @Autowired
    PlatformTransactionManager transactions;

    @Test
    void listsVersionsNewestSavedFirstWhenTheClockStepsBackwards() {
        UUID user = jdbc.queryForObject("SELECT id FROM users WHERE username = 'admin'", UUID.class);
        UUID deployment = jdbc.queryForObject("INSERT INTO deployments (name, host_id, compose_file_path, created_by, status) "
                + "VALUES ('web', ?, 'web/compose.yaml', ?, 'STOPPED') RETURNING id", UUID.class, hostId, user);
        Instant start = Instant.parse("2026-03-01T10:00:00Z");

        // one transaction: the list is read before anything was committed
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            for (int i = 0; i < 3; i++) {
                versions.save(new DeploymentVersion(deployment, "v" + i, null, user, start.minus(Duration.ofHours(i))));
            }

            assertThat(versions.findByDeploymentIdOrderByCreatedAtDesc(deployment))
                    .extracting(DeploymentVersion::getYamlContent).containsExactly("v2", "v1", "v0");
            assertThat(versions.findYamlContentByDeploymentId(deployment)).isEqualTo(List.of("v2", "v1", "v0"));
        });
    }
}
