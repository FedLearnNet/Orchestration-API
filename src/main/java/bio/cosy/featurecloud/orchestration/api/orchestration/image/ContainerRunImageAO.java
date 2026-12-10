package bio.cosy.featurecloud.orchestration.api.orchestration.image;

import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.transaction.Transactional;

import java.util.Date;
import java.util.Optional;

@ApplicationScoped
public class ContainerRunImageAO implements PanacheRepository<ContainerRunImageEntity> {

    @Transactional
    public ContainerRunImageEntity create(String name, String registry, Boolean remoteImage) {
        ContainerRunImageEntity image = new ContainerRunImageEntity();
        image.setName(name);
        image.setRemoved(false);
        image.setRegistry(registry);
        image.setRemoteImage(remoteImage);
        image.setLastChecked(new Date());
        persist(image);
        return image;
    }

    @Transactional
    public ContainerRunImageEntity createError(String name, String registry, Boolean remoteImage, String error) {
        ContainerRunImageEntity image = new ContainerRunImageEntity();
        image.setName(name);
        image.setRemoved(true);
        image.setRegistry(registry);
        image.setRemoteImage(remoteImage);
        image.setLastChecked(new Date());
        image.setError(error);
        persist(image);
        return image;
    }

    @Transactional
    public Optional<ContainerRunImageEntity> findByName(String name) {
        return find("name", name).firstResultOptional();
    }

    @Transactional
    public Optional<ContainerRunImageEntity> findAndUpdateLastCheckedByName(String name) {
        return find("name", name).firstResultOptional().map(image -> {
            image.setLastChecked(new Date());
            image.setError(null);
            image.setRemoved(false);
            return image;
        });
    }

    @Transactional
    public void updateError(Long id, String error) {
        ContainerRunImageEntity image = findById(id);
        if (image != null) {
            image.setError(error);
            image.setRemoved(true);
            image.setLastChecked(new Date());
            persist(image);
        }
    }
}
