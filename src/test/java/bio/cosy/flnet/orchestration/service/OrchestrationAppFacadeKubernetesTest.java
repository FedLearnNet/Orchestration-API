package bio.cosy.flnet.orchestration.service;

import bio.cosy.flnet.orchestration.api.orchestration.container.StartAppDTO;
import bio.cosy.flnet.orchestration.api.orchestration.container.dto.ContainerDTO;
import bio.cosy.flnet.orchestration.api.orchestration.image.ContainerRunImageEntity;
import bio.cosy.flnet.orchestration.api.orchestration.image.ImagePullState;
import bio.cosy.flnet.orchestration.config.ContainerConfig;
import bio.cosy.flnet.orchestration.docker.ContainerNetworkAccess;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.kubernetes.client.WithKubernetesTestServer;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(KubernetesRuntimeProfile.class)
@WithKubernetesTestServer(crud = true)
class OrchestrationAppFacadeKubernetesTest {

    @Inject
    OrchestrationAppFacade orchestrationAppFacade;

    @Inject
    OrchestrationPullFacade orchestrationPullFacade;

    @Inject
    OrchestrationNetworkFacade orchestrationNetworkFacade;

    @Inject
    KubernetesClient kubernetesClient;

    @Inject
    ContainerConfig containerConfig;

    // a network policy in place of the dedicated network
    @Test
    void isolatesAndReleasesPods() {
        ContainerNetworkAccess access = ContainerNetworkAccess.of(true, false, false);
        // the configured learning API is a participant; kubernetes resolves it as a service of the namespace
        String learningApi = OrchestrationNetworkFacade.resolveContainerName(
                containerConfig.network().learning().orElseThrow(), "container.network.learning");
        kubernetesClient.services().resource(new ServiceBuilder()
                .withNewMetadata().withName(learningApi).endMetadata()
                .withNewSpec().withSelector(Map.of("app", learningApi)).addNewPort().withPort(8080).endPort().endSpec()
                .build()).create();
        // label set on pod creation; the network policy selects the pod by it
        kubernetesClient.pods().resource(new PodBuilder()
                .withNewMetadata().withName("fl-test-pod").addToLabels("flnet.pod", "fl-test-pod").endMetadata()
                .withNewSpec().addNewContainer().withName("app").withImage("busybox").endContainer().endSpec()
                .build()).create();

        orchestrationNetworkFacade.ensureAccessIsConfigured(access);
        orchestrationNetworkFacade.connectContainerToNetworks("fl-test-pod", access);
        // one isolation policy per system name
        assertTrue(kubernetesClient.network().networkPolicies().list().getItems().stream()
                .anyMatch(policy -> policy.getMetadata().getName().startsWith("fl-isolation-")));
        assertNotNull(kubernetesClient.network().networkPolicies().withName("fl-test-pod-network").get());

        orchestrationNetworkFacade.removeDedicatedNetwork("fl-test-pod");
        assertNull(kubernetesClient.network().networkPolicies().withName("fl-test-pod-network").get());
        assertEquals(0, orchestrationNetworkFacade.removeOrphanedTrackedNetworks());
    }

    // docker would fail on this image; the kubelet pulls later, so it is only checked and recorded
    @Test
    void acceptsAllowedImagesWithoutPulling() {
        ContainerRunImageEntity image = orchestrationPullFacade.loadApplicationImage("fl-net-test/never-pulled:1");

        assertEquals("fl-net-test/never-pulled:1", image.getName());
        assertEquals("private", image.getRegistry());
        assertEquals(ImagePullState.ON_POD_START, image.getPullState());
        assertFalse(image.getLocalOnly());
    }

    @Test
    void startsAppsAsPodsWhenKubernetesIsConfigured() {
        StartAppDTO app = new StartAppDTO();
        app.setIdentifier(1L);
        app.setGroupId(2L);
        app.setAppImage("ghcr.io/fl/app:1");

        ContainerDTO started = orchestrationAppFacade.startApplication(app);

        assertNotNull(kubernetesClient.pods().withName(started.getId()).get());
        assertEquals(1, orchestrationAppFacade.listOwned().size());
    }
}
