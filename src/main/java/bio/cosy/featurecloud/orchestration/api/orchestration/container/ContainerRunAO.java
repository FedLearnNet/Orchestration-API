package bio.cosy.featurecloud.orchestration.api.orchestration.container;

import bio.cosy.featurecloud.orchestration.api.orchestration.OrchestrationEntityStatus;
import bio.cosy.featurecloud.orchestration.api.orchestration.image.ContainerRunImageEntity;
import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.NotFoundException;

import java.util.List;
import java.util.Optional;

@ApplicationScoped
public class ContainerRunAO implements PanacheRepository<ContainerRunEntity> {


    @Transactional
    public ContainerRunEntity create(String name, ContainerRunImageEntity image) {
        ContainerRunEntity containerRunEntity = new ContainerRunEntity();
        containerRunEntity.setName(name);
        containerRunEntity.setImage(image);
        containerRunEntity.setRemoved(false);
        containerRunEntity.setStatus(OrchestrationEntityStatus.INIT);
        persist(containerRunEntity);
        return containerRunEntity;
    }

    @Transactional
    public List<ContainerRunEntity> findStarted() {
        return find("removed", false).list();
    }

    public Optional<ContainerRunEntity> findByContainerId(String containerId) {
        return find("containerId", containerId).firstResultOptional();
    }

    @Transactional
    public void updateStatus(Long id, String containerId, OrchestrationEntityStatus status) {
        ContainerRunEntity run = findByIdOptional(id)
                .orElseThrow(() -> new NotFoundException("Container run not found"));
        run.setContainerId(containerId);
        run.setStatus(status);
        persist(run);
    }

    @Transactional
    public void updateStatus(String containerId, OrchestrationEntityStatus status) {
        ContainerRunEntity run = findByContainerId(containerId)
                .orElseThrow(() -> new NotFoundException("Container run not found"));
        run.setContainerId(containerId);
        run.setStatus(status);
        persist(run);
    }

    @Transactional
    public void updateStatusRemoved(String containerId, OrchestrationEntityStatus status) {
        ContainerRunEntity run = findByContainerId(containerId)
                .orElseThrow(() -> new NotFoundException("Container run not found"));
        run.setContainerId(containerId);
        run.setStatus(status);
        run.setRemoved(true);
        persist(run);
    }


    @Transactional
    public void recordExit(String containerId, Integer exitCode) {
        find("containerId", containerId).firstResultOptional().ifPresent(run -> {
            run.setExitCode(exitCode);
            run.setStatus(exitCode != null && exitCode == 0 ? OrchestrationEntityStatus.COMPLETED : OrchestrationEntityStatus.FAILED);
        });
    }
}
