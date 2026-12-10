package bio.cosy.featurecloud.orchestration.api.orchestration.container;

import bio.cosy.featurecloud.orchestration.service.DockerCleanupService;
import bio.cosy.featurecloud.orchestration.api.orchestration.image.ContainerRunImageEntity;
import bio.cosy.featurecloud.orchestration.docker.ContainerNetworkAccess;
import bio.cosy.featurecloud.orchestration.docker.LabelsHelper;
import bio.cosy.featurecloud.orchestration.service.DockerAppService;
import bio.cosy.featurecloud.orchestration.service.DockerNetworkService;
import bio.cosy.featurecloud.orchestration.service.DockerPullService;
import com.github.dockerjava.api.command.CreateContainerResponse;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.context.ManagedExecutor;

import java.util.List;

@ApplicationScoped
public class ContainerAppBO {

    @Inject
    DockerAppService dockerAppService;

    @Inject
    DockerPullService dockerPullService;

    @Inject
    DockerNetworkService dockerNetworkService;

    @Inject
    ContainerRunAO containerRunAO;

    @Inject
    ContainerLifecycleBO containerLifecycleBO;

    @Inject
    DockerCleanupService dockerCleanupService;

    @Inject
    ManagedExecutor executor;

    public CreateContainerResponse startContainer(StartAppDTO createDTO) {
        Log.infof("Starting container for application %d in group %d", createDTO.getIdentifier(), createDTO.getGroupId());

        ContainerNetworkAccess access = ContainerNetworkAccess.of(
                createDTO.getNeedsInternetAccess(), createDTO.getNeedsHostAccess(), false);
        dockerNetworkService.ensureAccessIsConfigured(access);
        containerLifecycleBO.removeLeftovers(
                dockerAppService.findByLabels(LabelsHelper.createGroupLabels(createDTO.getIdentifier(), createDTO.getGroupId())),
                createDTO.getContainerName());
        ContainerRunImageEntity image = dockerPullService.loadApplicationImage(createDTO.getAppImage());

        ContainerRunEntity run = containerRunAO.create(createDTO.getContainerName(), ContainerRunType.APP,
                image.getId(), createDTO.getExecutionAttemptId());
        CreateContainerResponse response;
        try {
            response = dockerAppService.startApplication(createDTO);
            containerRunAO.setContainerId(run.getId(), response.getId());
            dockerNetworkService.connectContainerToNetworks(response.getId(), access);
        } catch (RuntimeException e) {
            containerLifecycleBO.abortStart(run.getId(), createDTO.getContainerName());
            throw e;
        }
        containerLifecycleBO.markStarted(run.getId(), response.getId(), true);

        Log.infof("Container started successfully with ID: %s", response.getId());
        return response;
    }

    public void stopContainers(List<String> containerIds, boolean removeVolumes) {
        executor.execute(() -> containerIds.forEach(containerId -> {
            try {
                dockerCleanupService.cleanupContainer(containerId, removeVolumes);
            } catch (Exception e) {
                Log.errorf("Failed to stop container %s: %s", containerId, e.getMessage());
            }
        }));
    }
}
