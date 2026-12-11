package bio.cosy.featurecloud.orchestration.service;

import bio.cosy.featurecloud.orchestration.api.orchestration.image.ContainerImageBO;
import bio.cosy.featurecloud.orchestration.api.orchestration.image.ContainerRunImageEntity;
import bio.cosy.featurecloud.orchestration.config.ContainerConfig;
import bio.cosy.featurecloud.orchestration.config.PipelineConfig;
import bio.cosy.featurecloud.orchestration.config.UpdaterConfig;
import bio.cosy.featurecloud.orchestration.docker.client.NamedDockerClient;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.PullImageResultCallback;
import com.github.dockerjava.api.exception.NotFoundException;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.WebApplicationException;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@ApplicationScoped
public class DockerPullService {

    @Inject
    @NamedDockerClient("private")
    DockerClient dockerClientPrivate;

    @Inject
    @NamedDockerClient("ghcr")
    DockerClient dockerClientGhcr;

    @Inject
    PipelineConfig pipelineConfig;

    @Inject
    UpdaterConfig updaterConfig;

    @Inject
    ContainerConfig containerConfig;

    @Inject
    ContainerImageBO containerImageBO;

    public ContainerRunImageEntity loadApplicationImage(String imageName) {
        try {
            return loadAllowedApplicationImage(imageName);
        } catch (Exception e) {
            throw pullFailure(imageName, e);
        }
    }

    public ContainerRunImageEntity loadPipelineImage(String imageName) {
        try {
            return loadOwnImage(imageName, pipelineConfig.imagePrefix());
        } catch (Exception e) {
            throw pullFailure(imageName, e);
        }
    }

    public ContainerRunImageEntity loadUpdaterImage(String imageName) {
        try {
            return loadOwnImage(imageName, updaterConfig.imagePrefix());
        } catch (WebApplicationException e) {
            throw e;
        } catch (Exception e) {
            throw new InternalServerErrorException("Could not pull image " + imageName + ", details are in the orch-api log", e);
        }
    }

    private ContainerRunImageEntity loadAllowedApplicationImage(String imageName) throws Exception {
        if (containerImageBO.isRegistryOf(imageName, "private")) {
            return loadApplicationImage(imageName, dockerClientPrivate, "private");
        } else if (containerImageBO.isRegistryOf(imageName, "ghcr") && containerConfig.runtimeImages().stream()
                .anyMatch(runtimeImage -> containerImageBO.isImage(imageName, runtimeImage))) {
            return loadApplicationImage(imageName, dockerClientGhcr, "ghcr");
        } else if (containerConfig.localImagePrefixes().stream().anyMatch(imageName::startsWith)) {
            // built by a local-only pipeline: never pulled, so a registry can not serve an image of the same name
            if (!isAvailableLocally(imageName, dockerClientPrivate)) {
                throw new NotFoundException("Locally built Docker image not found: " + imageName);
            }
            return containerImageBO.savePulled(imageName, "private", true);
        } else {
            containerImageBO.saveError(imageName, "unknown", false, "Image is not from an allowed registry");
            Log.errorf("Docker image %s is not from an allowed registry", imageName);
            throw new ForbiddenException("Docker image registry not allowed: " + imageName);
        }
    }

    // an image of FL-Net itself: exactly the configured prefix, with any tag or digest
    private ContainerRunImageEntity loadOwnImage(String imageName, String prefix) throws Exception {
        if (containerImageBO.isImage(imageName, prefix)) {
            if (containerImageBO.isRegistryOf(imageName, "ghcr")) {
                return loadApplicationImage(imageName, dockerClientGhcr, "ghcr");
            }
            if (containerImageBO.isRegistryOf(imageName, "private")) {
                return loadApplicationImage(imageName, dockerClientPrivate, "private");
            }
        }
        Log.errorf("Image %s is not an allowed image", imageName);
        throw new ForbiddenException("Image not allowed: " + imageName);
    }

    private ContainerRunImageEntity loadApplicationImage(String imageName, DockerClient client, String config) throws Exception {
        Log.infof("Try Pulling Docker image: %s at %s", imageName, config);
        try (PullImageResultCallback pull = client.pullImageCmd(imageName).exec(new PullImageResultCallback())) {
            if (!pull.awaitCompletion(containerConfig.pullTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
                throw new TimeoutException("Pull of " + imageName + " did not finish within " + containerConfig.pullTimeout());
            }
            Log.infof("Successfully pulled Docker image: %s", imageName);
            return containerImageBO.savePulled(imageName, config, false);
        } catch (Exception e) {
            if (isAvailableLocally(imageName, client)) {
                Log.warnf("Failed to pull Docker image %s, using the locally available image: %s", imageName, e.getMessage());
                return containerImageBO.savePulled(imageName, config, true);
            }
            Log.errorf("Failed to pull Docker image %s: %s", imageName, e.getMessage());
            containerImageBO.saveError(imageName, config, false, e.getMessage());
            if (e instanceof NotFoundException) {
                throw new NotFoundException("Docker image not found: " + imageName, e);
            }
            throw e;
        }
    }

    private boolean isAvailableLocally(String imageName, DockerClient client) {
        try {
            client.inspectImageCmd(imageName).exec();
            return true;
        } catch (NotFoundException e) {
            return false;
        }
    }

    private RuntimeException pullFailure(String imageName, Exception e) {
        if (e instanceof WebApplicationException refusal) {
            return refusal;
        }
        if (e instanceof NotFoundException) {
            return new NotFoundException("Image " + imageName + " was not found in its registry", e);
        }
        return new IllegalStateException("Failed to pull Docker image " + imageName + ": " + e.getMessage(), e);
    }
}
