import bio.cosy.flnet.orchestration.api.orchestration.container.dto.CreateContainerResponseDTO;
import bio.cosy.flnet.orchestration.api.orchestration.workflow.StartWorkflowNodeDTO;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.ExecWatch;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertTrue;

// same flow as the internet check on docker, with a workflow step as a pod on k3s
@QuarkusTest
@TestProfile(KubernetesK3sProfile.class)
@WithTestResource(K3sTestResource.class)
public class InternetKubernetesTest {

    private static final String TEST_IMAGE = "nginx:alpine";
    private static final String INTERNET = "http://example.com";
    private static final String LEARNING_API = "http://" + K3sTestResource.LEARNING_API + ":8080";
    // any other pod of the cluster, e.g. orch-db
    private static final String BYSTANDER = "bystander";

    @Inject
    KubernetesClient kubernetesClient;

    private String bystanderIp;

    @BeforeEach
    void startBystander() {
        Map<String, String> labels = Map.of("app", BYSTANDER);
        if (kubernetesClient.pods().withName(BYSTANDER).get() == null) {
            kubernetesClient.pods().resource(new PodBuilder()
                    .withNewMetadata().withName(BYSTANDER).withLabels(labels).endMetadata()
                    .withNewSpec()
                    .addNewContainer()
                    .withName("server")
                    .withImage("busybox:1.37")
                    .withCommand("sh", "-c", "echo ok > /tmp/index.html && httpd -f -p 8080 -h /tmp")
                    .endContainer()
                    .endSpec()
                    .build()).create();
            kubernetesClient.services().resource(new ServiceBuilder()
                    .withNewMetadata().withName(BYSTANDER).endMetadata()
                    .withNewSpec().withSelector(labels).addNewPort().withPort(8080).endPort().endSpec()
                    .build()).create();
        }
        bystanderIp = kubernetesClient.pods().withName(BYSTANDER).waitUntilReady(2, TimeUnit.MINUTES).getStatus().getPodIP();
    }

    @Test
    public void reachesOnlyTheInternetWithInternetAccess() throws Exception {
        long workflowId = 997L;
        try {
            String podName = startStep(workflowId, true);

            assertTrue(eventually(podName, INTERNET, true), "the internet should be reachable with internet access");
            assertTrue(eventually(podName, LEARNING_API, true), "the learning API should be reachable");
            assertTrue(eventually(podName, "http://" + BYSTANDER + ":8080", false), "other services of the cluster should be blocked");
            assertTrue(eventually(podName, "http://" + bystanderIp + ":8080", false), "other pods of the cluster should be blocked");
        } finally {
            cleanupWorkflow(workflowId);
        }
    }

    @Test
    public void cannotReachInternetWithoutInternetAccess() throws Exception {
        long workflowId = 998L;
        try {
            String podName = startStep(workflowId, false);

            assertTrue(eventually(podName, INTERNET, false), "the internet should be blocked without internet access");
            assertTrue(eventually(podName, LEARNING_API, true), "the learning API should be reachable");
            assertTrue(eventually(podName, "http://" + BYSTANDER + ":8080", false), "other services of the cluster should be blocked");
            assertTrue(eventually(podName, "http://" + bystanderIp + ":8080", false), "other pods of the cluster should be blocked");
        } finally {
            cleanupWorkflow(workflowId);
        }
    }

    private String startStep(long workflowId, boolean internet) {
        StartWorkflowNodeDTO step = new StartWorkflowNodeDTO();
        step.setAppImage(TEST_IMAGE);
        step.setWorkflowId(workflowId);
        step.setWorkflowNodeId(1L);
        step.setIsFistNode(true);
        step.setNeedsInternetAccess(internet);
        step.setNeedsHostAccess(false);
        step.setNeedsFederatedLearningAccess(false);

        String podName = given()
                .contentType(ContentType.JSON)
                .body(step)
                .when().post("/container/workflow")
                .then()
                .statusCode(200)
                .body("id", notNullValue())
                .extract().as(CreateContainerResponseDTO.class)
                .getId();
        // the kubelet pulls on pod start
        kubernetesClient.pods().withName(podName).waitUntilCondition(InternetKubernetesTest::isRunning, 3, TimeUnit.MINUTES);
        return podName;
    }

    private static boolean isRunning(Pod pod) {
        return pod != null && pod.getStatus() != null && "Running".equals(pod.getStatus().getPhase());
    }

    private void cleanupWorkflow(long workflowId) {
        given()
                .when().delete("/docker/workflow/{workflowId}/cleanup", workflowId)
                .then()
                .statusCode(anyOf(is(200), is(204)));
    }

    // policies are applied asynchronously by the CNI
    private boolean eventually(String podName, String url, boolean reachable) throws Exception {
        for (int attempt = 0; attempt < 20; attempt++) {
            if (reaches(podName, url) == reachable) {
                return true;
            }
            Thread.sleep(500);
        }
        return false;
    }

    // any HTTP answer counts, e.g. the 404 of the learning API stand-in
    private boolean reaches(String podName, String url) throws Exception {
        ByteArrayOutputStream error = new ByteArrayOutputStream();
        try (ExecWatch watch = kubernetesClient.pods().withName(podName)
                .writingError(error)
                .exec("wget", "-q", "-T", "2", "-O", "/dev/null", url)) {
            return Integer.valueOf(0).equals(watch.exitCode().get())
                    || error.toString(StandardCharsets.UTF_8).contains("server returned error");
        }
    }
}
