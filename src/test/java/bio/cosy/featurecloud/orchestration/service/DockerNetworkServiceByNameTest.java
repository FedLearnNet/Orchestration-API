package bio.cosy.featurecloud.orchestration.service;

import com.github.dockerjava.api.DockerClient;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Networks created for a published port before their container exists are named after the container
 * (fl-byname-...): the orphan sweeps tell from the name whether the container is still there.
 */
@QuarkusTest
public class DockerNetworkServiceByNameTest {

    private static final Pattern BY_NAME = Pattern.compile(
            "^fl-byname-(.+)-network-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

    @Inject
    DockerNetworkService networkService;

    @Inject
    DockerClient dockerClient;

    @Test
    public void aLongContainerNameIsCutButTheUuidIsKept() {
        String containerName = "w".repeat(120);

        String networkName = DockerNetworkService.byNameNetworkName(containerName);

        Assertions.assertTrue(networkName.length() <= 125, networkName);
        var matcher = BY_NAME.matcher(networkName);
        Assertions.assertTrue(matcher.matches(), networkName);
        Assertions.assertTrue(containerName.startsWith(matcher.group(1)));
    }

    @Test
    public void aShortContainerNameIsKeptWhole() {
        var matcher = BY_NAME.matcher(DockerNetworkService.byNameNetworkName("clinic-a-node-1"));

        Assertions.assertTrue(matcher.matches());
        Assertions.assertEquals("clinic-a-node-1", matcher.group(1));
    }

    @Test
    public void onlyAContainerWithExactlyThatNameCounts() {
        String name = "flnet-byname-test-" + UUID.randomUUID().toString().substring(0, 8);
        String id = dockerClient.createContainerCmd("nginx:alpine").withName(name + "-2").exec().getId();
        try {
            Assertions.assertFalse(networkService.containerExistsByName(name));
            Assertions.assertTrue(networkService.containerExistsByName(name + "-2"));
        } finally {
            dockerClient.removeContainerCmd(id).withForce(true).exec();
        }
    }

    @Test
    public void aCutNameCountsForTheContainerItWasCutFrom() {
        String name = ("flnet-byname-cut-" + UUID.randomUUID()).repeat(3);
        String cut = name.substring(0, DockerNetworkService.MAX_BY_NAME_CONTAINER_PART);
        String id = dockerClient.createContainerCmd("nginx:alpine").withName(name).exec().getId();
        try {
            Assertions.assertTrue(networkService.containerExistsByName(cut));
        } finally {
            dockerClient.removeContainerCmd(id).withForce(true).exec();
        }
    }
}
