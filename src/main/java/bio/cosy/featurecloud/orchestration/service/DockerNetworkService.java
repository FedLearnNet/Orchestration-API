package bio.cosy.featurecloud.orchestration.service;

import bio.cosy.featurecloud.orchestration.api.orchestration.OrchestrationEntityStatus;
import bio.cosy.featurecloud.orchestration.api.orchestration.network.ContainerRunNetworkAO;
import bio.cosy.featurecloud.orchestration.config.ContainerConfig;
import bio.cosy.featurecloud.orchestration.docker.ContainerNetworkAccess;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateNetworkResponse;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Network;
import io.quarkus.logging.Log;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.apache.commons.lang3.StringUtils;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@ApplicationScoped
public class DockerNetworkService {

    private static final Set<String> PREDEFINED_NETWORKS = Set.of("bridge", "host", "none");

    // fl-<owner container id>-network-<uuid>, see createDedicatedNetworkAndConnect
    private static final Pattern DEDICATED_NETWORK = Pattern.compile("^fl-([0-9a-f]{64})-network-");

    // fl-byname-<owner container name>-network-<uuid>, see createDedicatedNetworkForPublishedPort -
    // used when the network must exist before the container does (its id isn't known yet), so it's
    // keyed by the container's name instead.
    private static final Pattern DEDICATED_NETWORK_BY_NAME =
            Pattern.compile("^fl-byname-(.+)-network-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

    // Network names are capped at 128 chars, we stay at 125
    private static final int MAX_NETWORK_NAME_LENGTH = 125;

    // What is left of 125 chars for the container's name in fl-byname-<name>-network-<uuid>: a longer name is cut,
    // never the uuid, so the name keeps matching DEDICATED_NETWORK_BY_NAME
    static final int MAX_BY_NAME_CONTAINER_PART =
            MAX_NETWORK_NAME_LENGTH - "fl-byname-".length() - "-network-".length() - 36;

    @Inject
    DockerClient dockerClient;

    @Inject
    ContainerConfig containerConfig;

    @Inject
    ContainerRunNetworkAO containerRunNetworkAO;

    void onStartup(@Observes StartupEvent event) {
        if (!containerConfig.network().cleanupOrphans()) {
            Log.info("Orphaned dedicated network cleanup is disabled");
            return;
        }
        try {
            removeOrphanedDedicatedNetworks();
        } catch (Exception ex) {
            // Docker being unreachable must not keep the API from starting
            Log.warnf(ex, "Failed to remove orphaned dedicated networks: %s", ex.getMessage());
        }
    }

    /**
     * Finds all Docker networks that match the configured network names
     *
     * @return List of matching Docker networks
     */
    public List<Network> findNetworksByConfiguredNames() {
        var networkNames = containerConfig.network().names();
        if (networkNames.isPresent() && !networkNames.get().isEmpty()) {
            List<Network> networks = dockerClient.listNetworksCmd()
                    .withNameFilter(networkNames.get().toArray(new String[0]))
                    .exec();
            if (networks.isEmpty()) {
                Log.warnf("No Docker network matches the configured names: %s", networkNames.get());
            }
            Log.infof("Found %d Docker networks matching configured names: %s", networks.size(), networkNames.get());
            return networks;
        } else {
            Log.warn("No Docker network names configured, using default behavior");
        }
        return List.of();
    }

    /**
     * Connects a container to a specific Docker network
     *
     * @param containerId ID of the container to connect
     * @param networkName Name of the network to connect to
     */
    public void connectContainerToNetwork(String containerId, String networkName) {
        connectContainerToNetwork(containerId, networkName, List.of());
    }

    /**
     * Connects a container to a specific Docker network, optionally registering additional DNS
     * aliases for it on that network.
     *
     * @param containerId ID of the container to connect
     * @param networkName Name of the network to connect to
     * @param aliases     extra DNS names the container should answer to on that network
     */
    public void connectContainerToNetwork(String containerId, String networkName, List<String> aliases) {
        try {
            Log.infof("Connecting container %s to network %s (aliases=%s)", containerId, networkName, aliases);
            var cmd = dockerClient.connectToNetworkCmd()
                    .withContainerId(containerId)
                    .withNetworkId(networkName);
            if (!aliases.isEmpty()) {
                cmd.withContainerNetwork(new ContainerNetwork().withAliases(aliases));
            }
            cmd.exec();
        } catch (DockerException ex) {
            String msg = ex.getMessage();
            if (msg != null
                    && msg.contains("Status 403")
                    && msg.toLowerCase(Locale.ROOT).contains("already exists")) {
                Log.debugf("Container %s is already connected to network %s (ignored): %s", containerId, networkName, msg);
            } else {
                Log.errorf(ex, "Failed to connect container %s to network %s: %s", containerId, networkName, msg);
                throw ex;
            }
        }
    }

    /**
     * Removes every network that was created exclusively for the given container. The configured
     * shared networks and docker's own predefined networks are kept, everything else is emptied of
     * its remaining participants and then deleted.
     *
     * @param containerId ID of the container whose dedicated networks should be removed
     */
    public void removeDedicatedNetwork(String containerId) {
        Log.infof("Removing dedicated networks for container %s", containerId);
        try {
            removeAttachedDedicatedNetworks(containerId);
        } catch (NotFoundException ex) {
            // Auto-removed containers vanish right after the stop, their networks are found by name below
            Log.infof("Container %s is already removed, removing its dedicated networks by name", containerId);
        }
        removeDedicatedNetworksOf(containerId);
    }

    private void removeAttachedDedicatedNetworks(String containerId) {
        var inspect = dockerClient.inspectContainerCmd(containerId).exec();
        var networkSettings = inspect.getNetworkSettings();
        if (networkSettings == null || networkSettings.getNetworks() == null) {
            Log.debugf("Container %s has no networks attached, nothing to remove", containerId);
            return;
        }
        var dedicatedNetworks = new LinkedHashMap<>(networkSettings.getNetworks());
        // We need to skip the configured networks, they are meant for reuse
        for (Network network : findNetworksByConfiguredNames()) {
            dedicatedNetworks.remove(network.getName());
        }
        // ...and docker's predefined networks, which can neither be ours nor be removed
        dedicatedNetworks.keySet().removeIf(name -> PREDEFINED_NETWORKS.contains(name.toLowerCase(Locale.ROOT)));

        for (String networkName : dedicatedNetworks.keySet()) {
            Log.infof("Removing dedicated network %s from container %s", networkName, containerId);
            removeNetwork(networkName);
        }
    }

    public void removeDedicatedNetworksOf(String containerId) {
        String prefix = "fl-" + containerId + "-network-";
        for (Network network : dockerClient.listNetworksCmd().exec()) {
            if (network.getName() != null && network.getName().startsWith(prefix)) {
                removeNetwork(network.getName());
            }
        }
        // Not named after the container's id: the networks created before it existed (published port)
        containerRunNetworkAO.findActiveNamesOfContainer(containerId).forEach(this::removeNetwork);
    }

    /**
     * Removes the networks recorded for a run, for a start that failed - its container may never have been created,
     * while a network for its published port already was.
     */
    public void removeTrackedNetworksOfRun(Long runId) {
        containerRunNetworkAO.findActiveNamesOfRun(runId).forEach(this::removeNetwork);
    }

    public int removeOrphanedDedicatedNetworks() {
        int removed = 0;
        for (Network network : dockerClient.listNetworksCmd().exec()) {
            String name = Objects.requireNonNullElse(network.getName(), "");
            Matcher byId = DEDICATED_NETWORK.matcher(name);
            Matcher byName = DEDICATED_NETWORK_BY_NAME.matcher(name);
            boolean orphaned;
            if (byId.find()) {
                orphaned = !containerExists(byId.group(1));
            } else if (byName.matches()) {
                orphaned = !containerExistsByName(byName.group(1));
            } else {
                continue;
            }
            if (orphaned && removeNetwork(name)) {
                removed++;
            }
        }
        Log.infof("Removed %d orphaned dedicated networks", removed);
        return removed;
    }

    public int removeOrphanedTrackedNetworks() {
        int removed = 0;
        for (String networkName : containerRunNetworkAO.findOrphanedNames()) {
            Matcher matcher = DEDICATED_NETWORK.matcher(networkName);
            if (matcher.find() && containerExists(matcher.group(1))) {
                continue;
            }
            Matcher byName = DEDICATED_NETWORK_BY_NAME.matcher(networkName);
            if (byName.matches() && containerExistsByName(byName.group(1))) {
                continue;
            }
            if (removeNetwork(networkName)) {
                removed++;
            }
        }
        Log.infof("Removed %d orphaned tracked networks", removed);
        return removed;
    }

    boolean containerExists(String containerId) {
        try {
            dockerClient.inspectContainerCmd(containerId).exec();
            return true;
        } catch (NotFoundException ex) {
            return false;
        }
    }

    /**
     * True when a container has this name - exactly: docker's name filter also matches any name containing it.
     * A name at the length limit of fl-byname- networks may have been cut, so it only has to start the name then.
     */
    boolean containerExistsByName(String containerName) {
        boolean mayBeCut = containerName.length() >= MAX_BY_NAME_CONTAINER_PART;
        return dockerClient.listContainersCmd()
                .withNameFilter(List.of(containerName))
                .withShowAll(true)
                .exec()
                .stream()
                .flatMap(container -> container.getNames() == null ? Stream.empty() : Arrays.stream(container.getNames()))
                .map(name -> name.startsWith("/") ? name.substring(1) : name)
                .anyMatch(name -> mayBeCut ? name.startsWith(containerName) : name.equals(containerName));
    }

    private boolean removeNetwork(String networkName) {
        try {
            // Participants such as the learning API still hold endpoints and block the removal
            disconnectAllContainers(networkName);
            dockerClient.removeNetworkCmd(networkName).exec();
            containerRunNetworkAO.updateStatus(networkName, OrchestrationEntityStatus.STOPPED, true);
            Log.infof("Removed dedicated network %s", networkName);
            return true;
        } catch (NotFoundException ex) {
            containerRunNetworkAO.updateStatus(networkName, OrchestrationEntityStatus.STOPPED, true);
            Log.debugf("Dedicated network %s is already removed", networkName);
            return false;
        } catch (DockerException ex) {
            containerRunNetworkAO.updateStatus(networkName, OrchestrationEntityStatus.FAILED, false);
            Log.warnf("Failed to remove dedicated network %s: %s", networkName, ex.getMessage());
            return false;
        }
    }

    private void disconnectAllContainers(String networkName) {
        Map<String, com.github.dockerjava.api.model.Network.ContainerNetworkConfig> containers;
        try {
            containers = dockerClient.inspectNetworkCmd().withNetworkId(networkName).exec().getContainers();
        } catch (DockerException ex) {
            Log.warnf("Could not inspect network %s before removal: %s", networkName, ex.getMessage());
            return;
        }
        if (containers == null) {
            return;
        }
        for (String attachedContainerId : containers.keySet()) {
            try {
                dockerClient.disconnectFromNetworkCmd()
                        .withContainerId(attachedContainerId)
                        .withNetworkId(networkName)
                        .withForce(true)
                        .exec();
            } catch (DockerException ex) {
                Log.warnf("Failed to disconnect container %s from network %s: %s",
                        attachedContainerId, networkName, ex.getMessage());
            }
        }
    }

    /**
     * Fails fast when the requested access cannot be granted with the current configuration, so
     * that a container is never created just to be left without the network it needs.
     *
     * @param access the network capabilities the container is about to be started with
     */
    public void ensureAccessIsConfigured(ContainerNetworkAccess access) {
        requireLearningApiReachable();
        if (access.federatedLearning()) {
            resolveController();
        }
    }


    private void requireLearningApiReachable() {
        if (learningApi().isPresent()) {
            return;
        }
        if (hasConfiguredNetworks()) {
            Log.debug("'container.network.learning' is not configured; containers reach the learning API "
                    + "through the configured networks instead");
            return;
        }
        throw new IllegalStateException("Container requires learning api: neither "
                + "'container.network.learning' nor 'container.network.names' is configured, so a started "
                + "container would have no way to reach the learning API.");
    }

    private boolean hasConfiguredNetworks() {
        return containerConfig.network().names()
                .filter(names -> names.stream().anyMatch(StringUtils::isNotBlank))
                .isPresent();
    }

    private Optional<String> learningApi() {
        return containerConfig.network().learning()
                .filter(StringUtils::isNotBlank)
                .map(value -> resolveContainerName(value, "container.network.learning"));
    }

    /**
     * Connects a container to all configured Docker networks and creates a dedicated network.
     *
     * @param containerId ID of the container to connect
     * @param access      the network capabilities the container was started with
     */
    public void connectContainerToNetworks(String containerId, ContainerNetworkAccess access) {
        boolean internalOnly = access.internalOnly();
        Log.infof(
                "Connecting container %s to networks (internet=%s, host=%s, federatedLearning=%s, internalOnly=%s)",
                containerId, access.internet(), access.host(), access.federatedLearning(), internalOnly
        );
        if (access.hostAccessWidensNetwork()) {
            Log.warnf("Container %s asked for host access without internet access - its networks have to "
                            + "stay routable for host.docker.internal to resolve, which also exposes the internet",
                    containerId);
        }
        removeUnwantedNetworks(containerId);
        joinConfiguredNetworks(containerId, internalOnly);

        // Create networks based on the given network participants configuration
        createDedicatedNetworkAndConnect(containerId, access);
    }

    /**
     * Joins a container onto every Docker network configured in 'container.network.names',
     * respecting the internet-access restriction. Safe to call on an already-running container -
     * this only ever adds networks, it never disconnects the one the container started with, which
     * is what would break a published port (see createDedicatedNetworkForPublishedPort).
     */
    public void joinConfiguredNetworks(String containerId, boolean internalOnly) {
        List<Network> networks = findNetworksByConfiguredNames();

        if (networks.isEmpty()) {
            Log.debug("No networks found to connect container to based on configured network names, continuing with dedicated network creation");
        }

        for (Network network : networks) {
            // Skip external networks when the container may not reach anything outside its bridge
            if (internalOnly && !Boolean.TRUE.equals(network.getInternal())) {
                if (!containerConfig.network().alwaysBridge()) {
                    Log.infof(
                            "Skipping network %s (%s) because it allows internet",
                            network.getName(),
                            network.getId()
                    );
                    continue;
                }
                Log.infof(
                        "Network %s (%s) allows internet but always-bridge is enabled, connecting anyway",
                        network.getName(),
                        network.getId()
                );
            }

            connectContainerToNetwork(containerId, network.getId());
        }
    }


    public void createDedicatedNetworkAndConnect(String containerId, ContainerNetworkAccess access) {
        Set<String> participants = resolveParticipants(access);
        boolean internalOnly = access.internalOnly();
        // Network names are capped at 128 chars, we cut to 125 chars
        // Note: Linux kernel has a limit of 15 chars for the network interface name,
        // Docker may use the 15 char prefix of the network name
        // This is why the UUID is realtively early in the network name
        String networkName = "fl-" + containerId + "-network-" + UUID.randomUUID();
        if (networkName.length() > MAX_NETWORK_NAME_LENGTH) {
            networkName = networkName.substring(0, MAX_NETWORK_NAME_LENGTH);
        }

        Log.infof("Creating dedicated network '%s' (internalOnly=%s)", networkName, internalOnly);
        String trackedName = networkName;
        CreateNetworkResponse created = createTrackedNetwork(networkName, internalOnly,
                () -> containerRunNetworkAO.create(trackedName, containerId));
        String networkId = created.getId();
        Log.infof("Created dedicated network '%s' with id %s", networkName, networkId);
        try {
            connectContainerToNetwork(containerId, networkId);
            for (String participant : participants) {
                connectContainerToNetwork(participant, networkId);
            }
        } catch (RuntimeException ex) {
            // Nothing tears the network down once the start failed, so do it here
            removeNetwork(networkName);
            throw ex;
        }
    }

    /**
     * Creates a dedicated network for a container that is about to be started with a published
     * port, and connects this experiment's other participants (learning API, controller, relay) to
     * it - but NOT the container itself, since it doesn't exist yet.
     * <p>
     * This has to run before the container exists because Docker fixes a published port's host-side
     * forwarding to whatever network the container had when it started; attaching it to a network
     * afterward (the normal none -> createDedicatedNetworkAndConnect dance every other container
     * goes through) never wires the forwarding up, and even migrating off a network that *did* work
     * breaks it again. The container must be created directly on the network this method returns
     * (see DockerAppService#startApplication's attachNetworkId parameter) and never disconnected
     * from it afterward; joinConfiguredNetworks is safe to call afterward since it only ever adds
     * networks, never removes the original one.
     * <p>
     * Named after the container's (already deterministic, pre-known) name rather than its id, since
     * the id doesn't exist yet - see removeOrphanedDedicatedNetworks/DEDICATED_NETWORK_BY_NAME for
     * the matching cleanup-on-startup lookup. Normal per-experiment cleanup needs no special
     * handling: it finds this network by inspecting the container's actual attached networks, not by
     * parsing the name.
     *
     * @param runId          the tracked container run the network is recorded for (the container id is not known yet)
     * @param containerName the container's intended name (StartWorkflowNodeDTO#getContainerName())
     * @param access         the network capabilities the container is about to be started with
     * @return the created network's id, to pass into DockerAppService#startApplication
     */
    public String createDedicatedNetworkForPublishedPort(Long runId, String containerName, ContainerNetworkAccess access) {
        Set<String> participants = resolveParticipants(access);
        boolean internalOnly = access.internalOnly();
        String networkName = byNameNetworkName(containerName);

        Log.infof("Creating dedicated network '%s' for container '%s' before it exists, so its published port "
                + "survives container start (internalOnly=%s)", networkName, containerName, internalOnly);
        String trackedName = networkName;
        CreateNetworkResponse created = createTrackedNetwork(networkName, internalOnly,
                () -> containerRunNetworkAO.createForRun(trackedName, runId));
        String networkId = created.getId();
        Log.infof("Created dedicated network '%s' with id %s", networkName, networkId);
        try {
            for (String participant : participants) {
                connectContainerToNetwork(participant, networkId);
            }
        } catch (RuntimeException ex) {
            // Nothing tears the network down once the start failed, so do it here
            removeNetwork(networkName);
            throw ex;
        }
        return networkId;
    }

    static String byNameNetworkName(String containerName) {
        String namePart = containerName.length() > MAX_BY_NAME_CONTAINER_PART
                ? containerName.substring(0, MAX_BY_NAME_CONTAINER_PART) : containerName;
        return "fl-byname-" + namePart + "-network-" + UUID.randomUUID();
    }

    private Set<String> resolveParticipants(ContainerNetworkAccess access) {
        Set<String> participants = new LinkedHashSet<>();
        // Only when the API is named for the dedicated network; otherwise the container reaches it
        // over the configured networks and the dedicated one just isolates this container.
        learningApi().ifPresent(participants::add);
        if (access.federatedLearning()) {
            participants.add(resolveController());
            relay().ifPresent(participants::add);
        }
        return participants;
    }

    private CreateNetworkResponse createTrackedNetwork(String networkName, boolean internalOnly, Runnable recordRow) {
        // recorded first, so a crash during the creation still leaves a row the cleanup finds
        recordRow.run();
        CreateNetworkResponse created;
        try {
            created = createNetwork(networkName, internalOnly);
        } catch (Exception ex) {
            containerRunNetworkAO.updateStatus(networkName, OrchestrationEntityStatus.FAILED, true);
            throw ex;
        }
        containerRunNetworkAO.updateStatus(networkName, OrchestrationEntityStatus.STARTED, false);
        return created;
    }

    private CreateNetworkResponse createNetwork(String networkName, boolean internalOnly) {
        try {
            return dockerClient.createNetworkCmd()
                    .withName(networkName)
                    .withDriver("bridge")
                    .withAttachable(true)
                    .withInternal(internalOnly)
                    .withCheckDuplicate(true)
                    .exec();
        } catch (Exception ex) {
            Log.errorf(ex, "Failed to create dedicated network '%s'", networkName);
            throw ex;
        }
    }


    private Optional<String> relay() {
        return containerConfig.network().relay()
                .filter(participant -> !participant.isBlank())
                .map(value -> resolveContainerName(value, "container.network.relay"));
    }

    private String resolveController() {
        return containerConfig.network().controller()
                .filter(participant -> !participant.isBlank())
                .map(value -> resolveContainerName(value, "container.network.controller"))
                .orElseThrow(() -> new IllegalStateException("Container requires federated learning access but "
                        + "'container.network.controller' is not configured. "));
    }

    static String resolveContainerName(String endpoint, String property) {
        if (endpoint.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]*:[0-9]{1,5}")) {
            int separator = endpoint.indexOf(':');
            int port = Integer.parseInt(endpoint.substring(separator + 1));
            if (port >= 1 && port <= 65535) {
                return endpoint.substring(0, separator);
            }
        }
        throw new IllegalStateException("Invalid container endpoint '" + endpoint + "' configured for " + property
                + ". Expected format: <container>:<port> with valid port number.");
    }

    private void removeUnwantedNetworks(String containerId) {
        var inspect = dockerClient.inspectContainerCmd(containerId).exec();
        var networkSettings = inspect.getNetworkSettings();
        var networks = networkSettings != null ? networkSettings.getNetworks() : null;

        if (networks != null) {
            for (String netName : networks.keySet()) {
                if ("none".equalsIgnoreCase(netName)) {
                    dockerClient.disconnectFromNetworkCmd()
                            .withContainerId(containerId)
                            .withNetworkId(netName)
                            .exec();
                }
            }
        }
    }

}
