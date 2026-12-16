package bio.cosy.featurecloud.orchestration.api.orchestration.network;

import bio.cosy.featurecloud.orchestration.api.orchestration.OrchestrationEntityStatus;
import bio.cosy.featurecloud.orchestration.api.orchestration.container.ContainerRunAO;
import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;

import java.util.List;
import java.util.Optional;

@ApplicationScoped
public class ContainerRunNetworkAO implements PanacheRepository<ContainerRunNetworkEntity> {

    @Inject
    ContainerRunAO containerRunAO;

    @Transactional
    public ContainerRunNetworkEntity create(String name, String containerId) {
        ContainerRunNetworkEntity network = new ContainerRunNetworkEntity();
        network.setName(name);
        network.setRemoved(false);
        network.setStatus(OrchestrationEntityStatus.INIT);
        persist(network);
        containerRunAO.addNetwork(containerId, network);
        return network;
    }

    /** For a network created before its container exists (published port): linked by the run instead. */
    @Transactional
    public ContainerRunNetworkEntity createForRun(String name, Long runId) {
        ContainerRunNetworkEntity network = new ContainerRunNetworkEntity();
        network.setName(name);
        network.setRemoved(false);
        network.setStatus(OrchestrationEntityStatus.INIT);
        persist(network);
        containerRunAO.addNetworkToRun(runId, network);
        return network;
    }

    @Transactional
    public void updateStatus(String name, OrchestrationEntityStatus status, boolean removed) {
        findActiveLocked(name).ifPresent(network -> {
            network.setStatus(status);
            network.setRemoved(removed);
        });
    }

    @Transactional
    public List<String> findOrphanedNames() {
        return find("removed = false and not exists (select r.id from this.containerRuns r where r.removed = false)")
                .stream()
                .map(ContainerRunNetworkEntity::getName)
                .toList();
    }

    /** Networks recorded for the runs of a container and not removed yet - also those created before it existed. */
    @Transactional
    public List<String> findActiveNamesOfContainer(String containerId) {
        return find("removed = false and exists (select r.id from this.containerRuns r where r.containerId = ?1)", containerId)
                .stream()
                .map(ContainerRunNetworkEntity::getName)
                .toList();
    }

    /** Networks recorded for a run and not removed yet - its container may never have been created. */
    @Transactional
    public List<String> findActiveNamesOfRun(Long runId) {
        return find("removed = false and exists (select r.id from this.containerRuns r where r.id = ?1)", runId)
                .stream()
                .map(ContainerRunNetworkEntity::getName)
                .toList();
    }

    private Optional<ContainerRunNetworkEntity> findActiveLocked(String name) {
        return find("name = ?1 and removed = false", name).withLock(LockModeType.PESSIMISTIC_WRITE).firstResultOptional();
    }
}
