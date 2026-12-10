package bio.cosy.featurecloud.orchestration.api.orchestration.container;

import bio.cosy.featurecloud.orchestration.api.logging.ContainerLogBO;
import bio.cosy.featurecloud.orchestration.api.orchestration.OrchestrationEntityStatus;
import bio.cosy.featurecloud.orchestration.config.ContainerConfig;
import bio.cosy.featurecloud.orchestration.service.DockerAppService;
import bio.cosy.featurecloud.orchestration.service.DockerCleanupService;
import com.github.dockerjava.api.model.Container;
import io.quarkus.logging.Log;
import io.quarkus.runtime.ShutdownEvent;
import io.smallrye.mutiny.infrastructure.Infrastructure;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import java.util.Optional;
import java.util.stream.Stream;

@ApplicationScoped
public class ContainerLifecycleBO {

    @Inject
    DockerAppService dockerAppService;

    @Inject
    DockerCleanupService dockerCleanupService;

    @Inject
    ContainerRunAO containerRunAO;

    @Inject
    ContainerLogBO containerLogBO;

    @Inject
    ContainerConfig containerConfig;


    void onShutdown(@Observes ShutdownEvent ev) {
        if (!containerConfig.autoStop()) {
            Log.info("Auto-stop is disabled, skipping container shutdown");
            return;
        }
        for (ContainerRunEntity containerRun : containerRunAO.findStarted()) {
            try {
                stopContainer(containerRun.getContainerId(), true);
            } catch (Exception e) {
                Log.errorf(e, "Failed to stop container %s during shutdown", containerRun.getContainerId());
            }
        }
    }

    public void removeLeftovers(Optional<Container> byLabels, String containerName) {
        Stream.concat(byLabels.stream(), dockerAppService.findOwnedByName(containerName).stream())
                .map(Container::getId)
                .distinct()
                .forEach(containerId -> {
                    Log.infof("Removing leftover container %s (name %s)", containerId, containerName);
                    stopContainer(containerId, true);
                });
    }

    public void markStarted(Long runId, String containerId) {
        containerRunAO.updateStatus(runId, containerId, OrchestrationEntityStatus.STARTED);
        dockerAppService.getLogById(containerId)
                .emitOn(Infrastructure.getDefaultExecutor())
                .subscribe()
                .with(log -> containerLogBO.storeLog(runId, containerId, log),
                        failure -> Log.errorf("Log stream of container %s failed: %s", containerId, failure.getMessage()),
                        () -> Log.infof("Log stream of container %s has ended", containerId));
    }

    public void stopContainer(String containerId, boolean removeVolumes) {
        stopContainer(containerId, removeVolumes, OrchestrationEntityStatus.STOPPED);

    }

    public void stopContainer(String containerId, boolean removeVolumes, OrchestrationEntityStatus status) {
        dockerCleanupService.cleanupContainer(containerId, removeVolumes);
        containerRunAO.updateStatusRemoved(containerId, status);
    }
}
