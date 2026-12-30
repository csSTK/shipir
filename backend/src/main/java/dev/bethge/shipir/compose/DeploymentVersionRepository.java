package dev.bethge.shipir.compose;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface DeploymentVersionRepository extends JpaRepository<DeploymentVersion, UUID> {

    /** Newest saved first. Ordered by {@code seq}, not by creation time, despite the method name. */
    @Query("select v from DeploymentVersion v where v.deploymentId = :deploymentId order by v.seq desc")
    List<DeploymentVersion> findByDeploymentIdOrderByCreatedAtDesc(@Param("deploymentId") UUID deploymentId);

    /** Only the YAML of each version, newest first: skips the encrypted env and other columns (shipr-0qbh.79). */
    @Query("select v.yamlContent from DeploymentVersion v where v.deploymentId = :deploymentId order by v.seq desc")
    List<String> findYamlContentByDeploymentId(@Param("deploymentId") UUID deploymentId);
}
