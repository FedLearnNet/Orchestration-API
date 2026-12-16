package bio.cosy.featurecloud.orchestration.api.orchestration.container;

import bio.cosy.featurecloud.orchestration.api.logging.ContainerLogBO;
import bio.cosy.featurecloud.orchestration.config.ContainerConfig;
import bio.cosy.featurecloud.orchestration.service.DockerAppService;
import bio.cosy.featurecloud.orchestration.service.DockerCleanupService;
import bio.cosy.featurecloud.orchestration.service.DockerNetworkService;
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
    DockerNetworkService dockerNetworkService;

    @Inject
    ContainerRunAO containerRunAO;

    @Inject
    ContainerLogBO containerLogBO;

    @Inject
    ContainerRunBO containerRunBO;

    @Inject
    ContainerConfig containerConfig;


    void onShutdown(@Observes ShutdownEvent ev) {
        if (!containerConfig.autoStop()) {
            Log.info("Auto-stop is disabled, skipping container shutdown");
            return;
        }
        for (ContainerRunEntity containerRun : containerRunAO.findStarted()) {
            try {
                dockerCleanupService.cleanupContainer(containerRun.getContainerId(), true);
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
                    dockerCleanupService.cleanupContainer(containerId, true);
                });
    }

    public void markStarted(Long runId, String containerId, boolean storeLogs) {
        containerRunAO.setStatusStarted(runId, containerId);
        if (!storeLogs) {
            return;
        }
        dockerAppService.getLogById(containerId)
                .emitOn(Infrastructure.getDefaultExecutor())
                .subscribe()
                .with(log -> containerLogBO.storeLog(runId, containerId, log),
                        failure -> Log.errorf("Log stream of container %s failed: %s", containerId, failure.getMessage()),
                        () -> Log.infof("Log stream of container %s has ended", containerId));
    }

    public void abortStart(Long runId, String containerName) {
        try {
            containerRunBO.findContainerIdByDatabaseOrLabel(runId, containerName)
                    .ifPresent(containerId -> dockerCleanupService.cleanupContainer(containerId, false));
        } catch (Exception e) {
            Log.errorf(e, "Failed to remove the container of aborted run %d", runId);
        }
        try {
            // A network created for a published port exists before its container, which may never have been created
            dockerNetworkService.removeTrackedNetworksOfRun(runId);
        } catch (Exception e) {
            Log.errorf(e, "Failed to remove the networks of aborted run %d", runId);
        }
        containerRunAO.markAborted(runId);
    }

    public void finish(String containerId, Integer exitCode, boolean pipelineLabel) {
        containerRunAO.recordExit(containerId, exitCode);
        Optional<ContainerRunType> type = containerRunAO.findTypeOfContainer(containerId);
        if (type.isEmpty() && !pipelineLabel) {
            // untracked, e.g. started before the tracking
            return;
        }
        if (type.map(ContainerRunType.PIPELINE::equals).orElse(true)) {
            dockerCleanupService.cleanupContainer(containerId, true);
        } else {
            dockerCleanupService.releaseNetworks(containerId);
        }
    }

    public void markGone(String containerId) {
        dockerNetworkService.removeDedicatedNetworksOf(containerId);
        containerRunAO.markRemoved(containerId);
    }
}
