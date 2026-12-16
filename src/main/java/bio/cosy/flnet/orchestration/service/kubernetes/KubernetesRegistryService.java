package bio.cosy.flnet.orchestration.service.kubernetes;

import bio.cosy.flnet.orchestration.docker.registry.DockerRegistryRestClient;
import bio.cosy.flnet.orchestration.service.interfaces.OrchestrationRegistryService;
import io.quarkus.logging.Log;
import io.smallrye.common.annotation.Identifier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.rest.client.inject.RestClient;

// no docker daemon to ask: the manifest is looked up in the private registry itself
@ApplicationScoped
@Identifier("kubernetes")
public class KubernetesRegistryService implements OrchestrationRegistryService {

    private static final String DEFAULT_TAG = "latest";

    @Inject
    @RestClient
    DockerRegistryRestClient registryClient;

    // TODO: a small local registry in the cluster, in place of this lookup in the private registry
    // the facade only passes images of the private registry, the one the client points at
    @Override
    public boolean imageExistsInRegistry(String imageName) {
        String path = imageName.substring(imageName.indexOf('/') + 1);
        String reference = DEFAULT_TAG;
        int digest = path.indexOf('@');
        if (digest >= 0) {
            reference = path.substring(digest + 1);
            path = path.substring(0, digest);
        }
        int tag = path.lastIndexOf(':');
        if (tag > path.lastIndexOf('/')) {
            if (digest < 0) {
                reference = path.substring(tag + 1);
            }
            path = path.substring(0, tag);
        }

        try (Response response = registryClient.findManifest(path, reference)) {
            int status = response.getStatus();
            if (status >= 200 && status < 300) {
                return true;
            }
            if (status == 401 || status == 403 || status == 404) {
                Log.infof("Image %s not available in registry (status %d)", imageName, status);
                return false;
            }
            throw new IllegalStateException("Registry lookup for " + imageName + " failed with status " + status);
        } catch (ProcessingException e) {
            throw new IllegalStateException("Registry lookup for " + imageName + " failed", e);
        }
    }
}
