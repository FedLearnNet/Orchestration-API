package bio.cosy.flnet.orchestration.service.kubernetes;

import bio.cosy.flnet.orchestration.docker.ContainerNetworkAccess;
import bio.cosy.flnet.orchestration.docker.ContainerLabels;
import bio.cosy.flnet.orchestration.helper.NamingService;
import bio.cosy.flnet.orchestration.service.interfaces.OrchestrationNetworkService;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyPeer;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyPeerBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyPort;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicySpecBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import io.quarkus.logging.Log;
import io.smallrye.common.annotation.Identifier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

// NetworkPolicies in place of dedicated networks; enforced only by a CNI with policy support (k3s, Calico, Cilium)
@ApplicationScoped
@Identifier("kubernetes")
public class KubernetesNetworkService implements OrchestrationNetworkService {

    static final String ISOLATION_POLICY = "fl-isolation";
    static final String POD_LABEL = "flnet.pod";
    // all IPv4 but 0.0.0.0/8, 10.0.0.0/8, 100.64.0.0/10 (shared, pods on EKS custom networking), 127.0.0.0/8,
    // 169.254.0.0/16 (link-local, cloud metadata service), 172.16.0.0/12, 192.168.0.0/16 and 224.0.0.0/3;
    // the cluster sits in these, so internet apps reach none of it
    static final List<String> PUBLIC_RANGES = List.of(
            "1.0.0.0/8", "2.0.0.0/7", "4.0.0.0/6", "8.0.0.0/7", "11.0.0.0/8", "12.0.0.0/6", "16.0.0.0/4", "32.0.0.0/3",
            "64.0.0.0/3", "96.0.0.0/6", "100.0.0.0/10", "100.128.0.0/9", "101.0.0.0/8", "102.0.0.0/7", "104.0.0.0/5",
            "112.0.0.0/5", "120.0.0.0/6", "124.0.0.0/7", "126.0.0.0/8", "128.0.0.0/3", "160.0.0.0/5", "168.0.0.0/8",
            "169.0.0.0/9", "169.128.0.0/10", "169.192.0.0/11", "169.224.0.0/12", "169.240.0.0/13", "169.248.0.0/14",
            "169.252.0.0/15", "169.255.0.0/16", "170.0.0.0/7", "172.0.0.0/12", "172.32.0.0/11", "172.64.0.0/10",
            "172.128.0.0/9", "173.0.0.0/8", "174.0.0.0/7", "176.0.0.0/4", "192.0.0.0/9", "192.128.0.0/11",
            "192.160.0.0/13", "192.169.0.0/16", "192.170.0.0/15", "192.172.0.0/14", "192.176.0.0/12", "192.192.0.0/10",
            "193.0.0.0/8", "194.0.0.0/7", "196.0.0.0/6", "200.0.0.0/5", "208.0.0.0/4");
    // CoreDNS on k3s, EKS, GKE and AKS
    static final Map<String, String> DNS_NAMESPACE = Map.of("kubernetes.io/metadata.name", "kube-system");
    static final Map<String, String> DNS_PODS = Map.of("k8s-app", "kube-dns");

    @Inject
    KubernetesClient kubernetesClient;

    @Override
    public void ensureIsolation() {
        NetworkPolicy policy = new NetworkPolicyBuilder()
                .withNewMetadata().withName(isolationPolicyName()).endMetadata()
                .withNewSpec()
                .withNewPodSelector()
                .addToMatchLabels(ContainerLabels.SYSTEM_NAME.toString(), NamingService.getSystemName())
                .endPodSelector()
                .withPolicyTypes("Ingress", "Egress")
                .addNewEgress()
                .addNewTo()
                .withNewNamespaceSelector().withMatchLabels(DNS_NAMESPACE).endNamespaceSelector()
                .withNewPodSelector().withMatchLabels(DNS_PODS).endPodSelector()
                .endTo()
                .addNewPort().withProtocol("UDP").withPort(new IntOrString(53)).endPort()
                .addNewPort().withProtocol("TCP").withPort(new IntOrString(53)).endPort()
                .endEgress()
                .endSpec()
                .build();
        kubernetesClient.network().networkPolicies().resource(policy).createOr(NonDeletingOperation::update);
    }

    @Override
    public void connectContainerToNetworks(String containerId, ContainerNetworkAccess access, Set<String> participants) {
        Log.infof("Isolating pod %s (internet=%s, host=%s, federatedLearning=%s, participants=%s)",
                containerId, access.internet(), access.host(), access.federatedLearning(), participants);
        Pod pod = kubernetesClient.pods().withName(containerId).get();
        String podLabel = Optional.ofNullable(pod).map(Pod::getMetadata).map(ObjectMeta::getLabels)
                .map(labels -> labels.get(POD_LABEL))
                .orElseThrow(() -> new IllegalStateException("Pod " + containerId + " is gone or has no " + POD_LABEL + " label"));

        List<NetworkPolicyPeer> peers = participants.stream()
                .map(participant -> peerOf(participant).orElseThrow(() -> new IllegalStateException("Participant " + participant
                        + " is no service with a selector in namespace " + kubernetesClient.getNamespace())))
                .toList();
        NetworkPolicySpecBuilder spec = new NetworkPolicySpecBuilder()
                .withNewPodSelector().addToMatchLabels(POD_LABEL, podLabel).endPodSelector()
                .withPolicyTypes("Ingress", "Egress");
        // a rule without peers would allow everything
        if (!peers.isEmpty()) {
            spec.addNewIngress().withFrom(peers).endIngress().addNewEgress().withTo(peers).endEgress();
        }
        if (!access.internalOnly()) {
            spec.addNewEgress().withTo(publicPeers()).endEgress();
        }
        NetworkPolicy policy = new NetworkPolicyBuilder()
                .withNewMetadata()
                .withName(policyNameOf(containerId))
                // removed together with the pod
                .addNewOwnerReference()
                .withApiVersion("v1").withKind("Pod")
                .withName(containerId).withUid(pod.getMetadata().getUid())
                .endOwnerReference()
                .endMetadata()
                .withSpec(spec.build())
                .build();
        kubernetesClient.network().networkPolicies().resource(policy).createOr(NonDeletingOperation::update);
    }

    // participants are services of the namespace, their pods are the peers
    Optional<NetworkPolicyPeer> peerOf(String participant) {
        Service service = kubernetesClient.services().withName(participant).get();
        Map<String, String> selector = service == null ? null : service.getSpec().getSelector();
        if (selector == null || selector.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new NetworkPolicyPeerBuilder().withNewPodSelector().withMatchLabels(selector).endPodSelector().build());
    }

    // allowed blocks, not 0.0.0.0/0 with except: VPC CNI lets an except override the allowed participants
    List<NetworkPolicyPeer> publicPeers() {
        return PUBLIC_RANGES.stream()
                .map(block -> new NetworkPolicyPeerBuilder().withNewIpBlock().withCidr(block).endIpBlock().build())
                .toList();
    }

    // on top of the participants, e.g. an external source
    void allowEgress(String containerId, NetworkPolicyPeer peer, List<NetworkPolicyPort> ports) {
        kubernetesClient.network().networkPolicies().withName(policyNameOf(containerId))
                .edit(policy -> new NetworkPolicyBuilder(policy).editSpec()
                        .addNewEgress().withTo(peer).withPorts(ports).endEgress()
                        .endSpec().build());
    }

    @Override
    public void removeDedicatedNetwork(String containerId) {
        removeDedicatedNetworksOf(containerId);
    }

    @Override
    public void removeDedicatedNetworksOf(String containerId) {
        kubernetesClient.network().networkPolicies().withName(policyNameOf(containerId)).delete();
    }

    // the owner reference removes the policy of a removed pod
    @Override
    public int removeOrphanedTrackedNetworks() {
        return 0;
    }

    @Override
    public int removeOrphanedDedicatedNetworks() {
        return 0;
    }

    // one per system, several orch-apis may share a namespace
    static String isolationPolicyName() {
        return KubernetesAppService.resourceNameOf(ISOLATION_POLICY + "-" + NamingService.getSystemName());
    }

    static String policyNameOf(String containerId) {
        return containerId + "-network";
    }
}
