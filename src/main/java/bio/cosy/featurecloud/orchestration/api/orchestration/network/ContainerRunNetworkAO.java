package bio.cosy.featurecloud.orchestration.api.orchestration.network;

import bio.cosy.featurecloud.orchestration.api.orchestration.OrchestrationEntityStatus;
import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.transaction.Transactional;

@ApplicationScoped
public class ContainerRunNetworkAO implements PanacheRepository<ContainerRunNetworkEntity> {

    @Transactional
    public ContainerRunNetworkEntity create(String name) {
        ContainerRunNetworkEntity image = new ContainerRunNetworkEntity();
        image.setName(name);
        image.setRemoved(false);
        image.setStatus(OrchestrationEntityStatus.INIT);
        persist(image);
        return image;
    }
}
