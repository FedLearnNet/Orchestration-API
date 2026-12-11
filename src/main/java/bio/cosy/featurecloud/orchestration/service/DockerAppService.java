package bio.cosy.featurecloud.orchestration.service;

import bio.cosy.featurecloud.orchestration.api.orchestration.container.StartAppDTO;
import bio.cosy.featurecloud.orchestration.api.orchestration.container.StartPipelineDTO;
import bio.cosy.featurecloud.orchestration.api.orchestration.workflow.StartWorkflowNodeDTO;
import bio.cosy.featurecloud.orchestration.config.ContainerConfig;
import bio.cosy.featurecloud.orchestration.docker.DockerLabels;
import bio.cosy.featurecloud.orchestration.docker.DockerVolumeType;
import bio.cosy.featurecloud.orchestration.docker.LabelsHelper;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.PullImageResultCallback;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.model.*;
import io.quarkus.logging.Log;
import io.smallrye.mutiny.Multi;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import org.apache.commons.lang3.StringUtils;

import java.util.*;

import static bio.cosy.featurecloud.orchestration.service.DockerVolumeService.volumeMount;

@ApplicationScoped
public class DockerAppService {

    private static final int REMOVAL_WAIT_SECONDS = 30;
    private static final String DOCKER_SOCKET = "/var/run/docker.sock";
    private static final String APP_ID_ENV = "APP_ID=";

    @Inject
    DockerClient dockerClient;

    @Inject
    ContainerConfig containerConfig;


    public void loadApplicationImage(String imageName) throws Exception {
        Log.infof("Pulling Docker image: %s", imageName);
        try {
            dockerClient.pullImageCmd(imageName)
                    .exec(new PullImageResultCallback())
                    .awaitCompletion();
            Log.infof("Successfully pulled Docker image: %s", imageName);
        } catch (Exception e) {
            Log.errorf("Failed to pull Docker image %s: %s", imageName, e.getMessage());
            throw e;
        }
    }

    public boolean removeApplication(String containerId) {
        Log.infof("Removing container with ID: %s", containerId);
        try {
            dockerClient.removeContainerCmd(containerId).exec();
            Log.infof("Successfully removed container: %s", containerId);
            return true;
        } catch (com.github.dockerjava.api.exception.NotFoundException e) {
            Log.warnf("Container %s is already removed", containerId);
            return true;
        } catch (ConflictException e) {
            if (e.getMessage() == null || !e.getMessage().contains("already in progress")) {
                Log.errorf(e, "Failed to remove container %s: %s", containerId, e.getMessage());
                return false;
            }
            Log.warnf("Removal of container %s is already in progress, waiting for it", containerId);
            return awaitRemoved(containerId);
        } catch (Exception e) {
            Log.errorf(e, "Failed to remove container %s: %s", containerId, e.getMessage());
            return false;
        }
    }

    private boolean awaitRemoved(String containerId) {
        for (int second = 0; second < REMOVAL_WAIT_SECONDS; second++) {
            try {
                dockerClient.inspectContainerCmd(containerId).exec();
            } catch (com.github.dockerjava.api.exception.NotFoundException e) {
                Log.infof("Container %s was removed", containerId);
                return true;
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        Log.errorf("Container %s was not removed within %d s", containerId, REMOVAL_WAIT_SECONDS);
        return false;
    }

    public void stopContainer(String containerId) {
        Log.infof("Stopping container: %s", containerId);
        try {
            dockerClient.stopContainerCmd(containerId).exec();
            Log.infof("Container stopped successfully: %s", containerId);
        } catch (com.github.dockerjava.api.exception.NotModifiedException e) {
            Log.warnf("Container %s is already stopped", containerId);
        } catch (com.github.dockerjava.api.exception.NotFoundException e) {
            Log.warnf("Container %s is already removed", containerId);
        } catch (Exception e) {
            Log.errorf(e, "Failed to stop container %s", containerId);
            throw e;
        }
    }

    public List<Container> listOwned() {
        return listByLabels(LabelsHelper.createLabels());
    }

    public List<Container> listByLabels(Map<String, String> labels) {
        List<Container> containers = dockerClient.listContainersCmd()
                .withLabelFilter(labels)
                .withShowAll(true)
                .exec();
        Log.debugf("Found %d containers for labels=%s", containers.size(), labels);
        return containers;
    }

    public Optional<Container> findByLabels(Map<String, String> labels) {
        return listByLabels(labels).stream().findFirst();
    }

    public Optional<Container> findOwnedByName(String name) {
        return dockerClient.listContainersCmd()
                .withNameFilter(List.of(name))
                .withLabelFilter(LabelsHelper.createLabels())
                .withShowAll(true)
                .exec()
                .stream()
                .filter(container -> container.getNames() != null
                        && Arrays.asList(container.getNames()).contains("/" + name))
                .findFirst();
    }

    public Optional<InspectContainerResponse> findInspected(String containerId) {
        try {
            return Optional.of(dockerClient.inspectContainerCmd(containerId).exec());
        } catch (com.github.dockerjava.api.exception.NotFoundException e) {
            return Optional.empty();
        }
    }

    public Container getById(String id) {
        return dockerClient.listContainersCmd()
                .withIdFilter(List.of(id))
                .withShowAll(true)
                .exec()
                .stream()
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Container with ID " + id + " not found"));
    }

    public CreateContainerResponse startApplication(StartWorkflowNodeDTO dto, String inputVolumeName, String outputVolumeName) {
        return startApplication(dto, inputVolumeName, outputVolumeName, null);
    }

    /**
     * @param attachNetworkId when set, the container is created directly attached to this network
     *                        instead of "none" - required for a published port
     *                        (dto.getPublishContainerPort()) to actually work, since Docker fixes
     *                        port forwarding to whatever network exists at container start and never
     *                        rewires it on a later network change. See
     *                        DockerNetworkService#createDedicatedNetworkForPublishedPort for how this
     *                        network must be created (before this call) and why.
     */
    public CreateContainerResponse startApplication(StartWorkflowNodeDTO dto, String inputVolumeName, String outputVolumeName,
                                                    String attachNetworkId) {
        Log.infof("Creating container for node %d in workflow %d", dto.getWorkflowNodeId(), dto.getWorkflowId());

        List<Mount> mounts = new ArrayList<>();
        if (StringUtils.isNotBlank(inputVolumeName)) {
            mounts.add(volumeMount(inputVolumeName, DockerVolumeType.INPUT));
        }
        if (StringUtils.isNotBlank(outputVolumeName)) {
            mounts.add(volumeMount(outputVolumeName, DockerVolumeType.OUTPUT));
        }
        // without "none" docker attaches the default bridge with internet access; dedicated networks follow later -
        // unless attachNetworkId is set, in which case that network IS the dedicated one, created ahead of time so a
        // published port survives container start (see DockerNetworkService#createDedicatedNetworkForPublishedPort)
        HostConfig hostConfig = limitedHostConfig(dto.getNeedsHostAccess())
                .withMounts(mounts)
                .withNetworkMode(attachNetworkId != null ? attachNetworkId : "none");

        // Port publishing happens at the Docker host/netfilter level and applies regardless of
        // which bridge network the container ends up attached to later (connectContainerToNetworks
        // detaches it from "none" and attaches the dedicated network) - so this is independent of
        // that internet-access restriction, not in conflict with it.
        ExposedPort exposedPort = null;
        if (dto.getPublishContainerPort() != null) {
            exposedPort = ExposedPort.tcp(dto.getPublishContainerPort());
            Ports portBindings = new Ports();
            Ports.Binding binding = dto.getPublishHostPort() != null
                    ? Ports.Binding.bindPort(dto.getPublishHostPort())
                    : Ports.Binding.empty();
            portBindings.bind(exposedPort, binding);
            hostConfig.withPortBindings(portBindings);
            Log.infof("Publishing container port %d%s", dto.getPublishContainerPort(),
                    dto.getPublishHostPort() != null
                            ? " to host port " + dto.getPublishHostPort()
                            : " to a Docker-assigned host port");
        }

        Map<String, String> labels = LabelsHelper.createLabelsForWorkflowNode(dto.getWorkflowId(), dto.getWorkflowNodeId());
        dto.getEnvironments().stream()
                .filter(env -> env.startsWith(APP_ID_ENV))
                .findFirst()
                .ifPresent(env -> labels.put(DockerLabels.FEATURE_CLOUD_WORKFLOW_STEP.toString(), env.substring(APP_ID_ENV.length())));

        return createAndStart(dto.getAppImage(), dto.getContainerName(), labels, dto.getEnvironments(), hostConfig, exposedPort);
    }

    public CreateContainerResponse startApplication(StartAppDTO dto) {
        Log.infof("Creating container for group %d in id %d", dto.getGroupId(), dto.getIdentifier());

        HostConfig hostConfig = limitedHostConfig(dto.getNeedsHostAccess());
        containerConfig.enable().autokill().ifPresent(hostConfig::withAutoRemove);

        Map<String, String> labels = LabelsHelper.createGroupLabels(dto.getIdentifier(), dto.getGroupId());
        return createAndStart(dto.getAppImage(), dto.getContainerName(), labels, dto.getEnvironments(), hostConfig);
    }

    public CreateContainerResponse createPipeline(StartPipelineDTO dto, Boolean hostRemove) {
        Log.infof("Creating container for pipeline %d", dto.getPipelineId());

        HostConfig hostConfig = limitedHostConfig(false)
                .withMounts(List.of(new Mount()
                        .withType(MountType.BIND)
                        .withSource(DOCKER_SOCKET)
                        .withTarget(DOCKER_SOCKET)))
                .withAutoRemove(hostRemove == null || hostRemove);

        Map<String, String> labels = LabelsHelper.createLabelsForPipeline(dto.getPipelineId());
        Log.infof("Creating container image=%s name=%s labels=%s", dto.getAppImage(), dto.getContainerName(), labels);
        return dockerClient.createContainerCmd(dto.getAppImage())
                .withLabels(labels)
                .withUser("0:0")
                .withName(dto.getContainerName())
                .withEnv(dto.getEnvironments())
                .withHostConfig(hostConfig)
                .exec();
    }

    public String startFlnet(String image, String directory, Map<String, String> labels, List<String> command) {
        HostConfig hostConfig = HostConfig.newHostConfig()
                .withBinds(new Bind(DOCKER_SOCKET, new Volume(DOCKER_SOCKET)), new Bind(directory, new Volume(directory)))
                .withAutoRemove(true);
        String containerId = dockerClient.createContainerCmd(image)
                .withLabels(labels)
                .withCmd(command)
                .withHostConfig(hostConfig)
                .exec()
                .getId();
        startContainer(containerId);
        return containerId;
    }

    public void startContainer(String containerId) {
        Log.infof("Starting container with ID: %s", containerId);
        dockerClient.startContainerCmd(containerId).exec();
        Log.infof("Container %s successfully started and running", containerId);
    }

    // limits from container.memory, container.cpu and container.enable
    private HostConfig limitedHostConfig(Boolean needsHostAccess) {
        HostConfig hostConfig = HostConfig.newHostConfig();
        if (Boolean.TRUE.equals(needsHostAccess)) {
            hostConfig.withExtraHosts("host.docker.internal:host-gateway");
        }
        containerConfig.memory().limit().ifPresent(hostConfig::withMemory);
        containerConfig.memory().swap().ifPresent(hostConfig::withMemorySwap);
        containerConfig.cpu().shares().ifPresent(hostConfig::withCpuShares);
        containerConfig.enable().oomkillDisable().ifPresent(hostConfig::withOomKillDisable);
        return hostConfig;
    }

    private CreateContainerResponse createAndStart(String image, String name, Map<String, String> labels,
                                                   List<String> environments, HostConfig hostConfig) {
        return createAndStart(image, name, labels, environments, hostConfig, null);
    }

    private CreateContainerResponse createAndStart(String image, String name, Map<String, String> labels,
                                                   List<String> environments, HostConfig hostConfig,
                                                   ExposedPort exposedPort) {
        Log.infof("Creating container image=%s name=%s labels=%s", image, name, labels);
        var createCmd = dockerClient.createContainerCmd(image)
                .withLabels(labels)
                .withName(name)
                .withEnv(environments)
                .withHostConfig(hostConfig);
        if (exposedPort != null) {
            createCmd = createCmd.withExposedPorts(exposedPort);
        }
        CreateContainerResponse container = createCmd.exec();
        startContainer(container.getId());
        return container;
    }

    public Multi<String> getLogById(String id) {
        Log.infof("Retrieving logs from container: %s", id);
        return Multi.createFrom().emitter(emitter -> {
            try {
                Log.debug("Setting up log streaming connection");
                dockerClient.logContainerCmd(id)
                        .withFollowStream(true)
                        .withSince(200)
                        .withStdOut(true)
                        .withStdErr(true)
                        .exec(new ResultCallback.Adapter<Frame>() {
                            @Override
                            public void onNext(Frame frame) {
                                if (frame != null) {
                                    emitter.emit(new String(frame.getPayload()));
                                }
                            }

                            @Override
                            public void onComplete() {
                                Log.infof("Log streaming completed for container: %s", id);
                                emitter.complete();
                            }

                            @Override
                            public void onError(Throwable throwable) {
                                Log.errorf("Error streaming logs from container %s: %s", id, throwable.getMessage());
                                emitter.fail(throwable);
                            }
                        });
            } catch (Exception e) {
                Log.errorf("Failed to set up log streaming for container %s: %s", id, e.getMessage());
                emitter.fail(e);
            }
        });
    }
}
