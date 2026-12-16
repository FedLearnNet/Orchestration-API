package bio.cosy.flnet.orchestration.listener;

import bio.cosy.flnet.orchestration.config.ContainerConfig;
import bio.cosy.flnet.orchestration.config.ContainerRuntime;
import io.quarkus.logging.Log;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.smallrye.mutiny.subscription.Cancellable;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.context.ManagedExecutor;

import java.time.Duration;

@ApplicationScoped
public class ListenerStartup {
    @Inject
    DockerEventListener dockerEventListener;

    @Inject
    ManagedExecutor executor;

    @Inject
    ContainerConfig containerConfig;

    private Cancellable subscription;

    void onStartup(@Observes @Priority(3000) StartupEvent event) {
        // kubernetes: ended runs are found by the run cleanup
        if (containerConfig.runtime() != ContainerRuntime.DOCKER) {
            return;
        }
        subscription = dockerEventListener.events()
                .runSubscriptionOn(executor)
                .onFailure().invoke(failure -> Log.warn("Docker event stream failed; reconnecting", failure))
                .onFailure().retry().withBackOff(Duration.ofSeconds(1), Duration.ofSeconds(30)).indefinitely()
                .subscribe().with(dockerEventListener::dispatch,
                        failure -> Log.error("Docker event listener stopped", failure));
    }

    void onShutdown(@Observes @Priority(2000) ShutdownEvent event) {
        if (subscription != null) {
            subscription.cancel();
        }
    }
}
