# Registry Mirrors

Procedures for operating and troubleshooting the pull-through cache registries in the cloud cluster.

**Placeholders.** Replace each placeholder with the value of your installation before you run a command:

| Placeholder | Value |
|---|---|
| `<cloud-kubeconfig>` | The path of the kubeconfig file for the cloud cluster |
| `<internal-domain>` | The internal DNS zone of the mirror hosts. A mirror is at `<mirror-name>.<internal-domain>` |
| `<gateway-ip>` | The value of `gateway_ip` in the bootstrap root: the address that the nodes use for the Cilium Gateway |
| `<controlplane-public-ip>` | The public IPv4 address of one control plane node |
| `<node-address>`, `<node-addresses>` | The address of one node, and the addresses of all nodes, separated by commas |
| `<new-registry>`, `<image>` | The host name of a new upstream registry, and an image in that registry |
| `<cloud-env-file>` | The path of the local, untracked file with the cloud credentials that `tofu` reads |
| `<credential-helper>` | The credential helper of the installation, if the installation has one. The [runbooks README](../README.md#prerequisites) gives the call shape |
| `<hcloud-token-name>` | The name of the Hetzner Cloud token in `<cloud-env-file>` or for `<credential-helper>` |

## Table of Contents

- [Overview](#overview)
- [Health Checks](#health-checks)
- [Common Issues](#common-issues)
- [Cache Management](#cache-management)
- [Adding a New Mirror](#adding-a-new-mirror)
- [Emergency Procedures](#emergency-procedures)
- [Related](#related)

## Overview

The cloud cluster uses pull-through cache registries to improve image pull performance and reliability. These run as Kubernetes Deployments. The nodes reach the mirrors over HTTPS through the Cilium Gateway.

| Component | Namespace | Purpose |
|-----------|-----------|---------|
| mirror-docker-io | registry-system | Docker Hub cache |
| mirror-ghcr-io | registry-system | GitHub Container Registry cache |
| mirror-quay-io | registry-system | Quay.io cache |
| mirror-registry-k8s-io | registry-system | Kubernetes registry cache |
| local-registry | registry-system | In-cluster built images |

## Health Checks

### Quick Status Check

```bash
# Set kubeconfig
export KUBECONFIG=<cloud-kubeconfig>

# Check all registry pods
kubectl get pods -n registry-system

# Expected: All pods Running 1/1
```

### Detailed Health Check

```bash
# Check pod status and restarts
kubectl get pods -n registry-system -o wide

# Check PVC storage usage
kubectl get pvc -n registry-system

# Check the routes and TLS
kubectl get httproute -n registry-system
kubectl get certificate registry-internal-tls -n cilium-gateway

# Test API endpoints. The mirror names are not in public DNS.
# Run the test on a host that can reach <gateway-ip>.
curl -s -o /dev/null -w "%{http_code}" \
  --resolve mirror-docker-io.<internal-domain>:443:<gateway-ip> \
  https://mirror-docker-io.<internal-domain>/v2/
# Expected: 200
```

### ArgoCD Application Status

```bash
cd infrastructure/clusters/cloud/scripts
./setup-argocd.sh status | grep -E "(registry|NAME)"
# Expected: registry    Synced    Healthy
```

## Common Issues

### Image Pull Failures

**Symptoms**: Pods stuck in `ImagePullBackOff` or `ErrImagePull`

**Diagnosis**:

```bash
# Check the failing pod
kubectl describe pod <pod-name> -n <namespace>

# Look for:
# - "failed to resolve reference" - DNS issue
# - "x509: certificate" - TLS issue
# - "unauthorized" - registry auth issue
# - "connection refused" - mirror pod down
```

**Resolution**:

1. **Mirror pod down**: Check and restart registry pod
   ```bash
   kubectl get pods -n registry-system
   kubectl rollout restart deployment/mirror-docker-io -n registry-system
   ```

2. **TLS issue**: Check certificate
   ```bash
   kubectl describe certificate registry-internal-tls -n cilium-gateway
   # If not Ready, check cert-manager logs
   kubectl logs -n cert-manager -l app=cert-manager --tail=50
   ```

3. **DNS issue**: The nodes resolve the mirror names through their host entries, not through public DNS. Check the host entries of the node
   ```bash
   talosctl -e <controlplane-public-ip> -n <node-address> read /etc/hosts
   # Expected: the mirror names on a line with the address <gateway-ip>
   ```
   If the mirror names are missing, add the host entries ([Setting gateway_ip](../../../infrastructure/clusters/cloud/bootstrap/README.md#setting-gateway_ip)).
   If the address is wrong, correct the address with `talosctl edit machineconfig`. A patch adds a second entry and keeps the wrong address.

### Mirror Pod CrashLooping

**Diagnosis**:

```bash
kubectl logs -n registry-system deployment/mirror-docker-io --previous
kubectl describe pod -n registry-system -l app.kubernetes.io/name=mirror-docker-io
```

**Common causes**:
- PVC not bound (storage issue)
- Invalid configuration
- OOM (increase memory limits)

**Resolution**:

```bash
# Check PVC status
kubectl get pvc -n registry-system

# If PVC pending, check CSI driver
kubectl get pods -n kube-system | grep hetzner-csi

# Restart the deployment
kubectl rollout restart deployment/mirror-docker-io -n registry-system
```

### Cache Returning Stale Images

**Symptoms**: Expected new image version not appearing

**Resolution**:

```bash
# Force re-pull from upstream by deleting cached layers
# This requires exec into the registry pod
kubectl exec -n registry-system deployment/mirror-docker-io -- \
  rm -rf /var/lib/registry/docker/registry/v2/repositories/<image-name>

# Or restart the deployment (clears memory cache)
kubectl rollout restart deployment/mirror-docker-io -n registry-system
```

## Cache Management

### Check Cache Size

```bash
# Check PVC usage
kubectl exec -n registry-system deployment/mirror-docker-io -- \
  du -sh /var/lib/registry

# Check all mirrors
for mirror in mirror-docker-io mirror-ghcr-io mirror-quay-io mirror-registry-k8s-io; do
  echo -n "$mirror: "
  kubectl exec -n registry-system deployment/$mirror -- du -sh /var/lib/registry 2>/dev/null || echo "N/A"
done
```

### Clear Mirror Cache

**Warning**: This will force re-download of all images from upstream.

```bash
# Delete specific image from cache
kubectl exec -n registry-system deployment/mirror-docker-io -- \
  rm -rf /var/lib/registry/docker/registry/v2/repositories/library/nginx

# Clear entire cache for a mirror.
# Quote the glob and run it with sh inside the pod. Without sh -c, the local shell expands the glob.
kubectl exec -n registry-system deployment/mirror-docker-io -- \
  sh -c 'rm -rf /var/lib/registry/docker/registry/v2/repositories/*'

# Trigger garbage collection
kubectl exec -n registry-system deployment/mirror-docker-io -- \
  registry garbage-collect /etc/docker/registry/config.yml
```

## Adding a New Mirror

### Prerequisites

- New upstream registry URL
- `talosctl` access to the nodes. In lockdown mode, run `talosctl` from an address in `admin_ips`
- TLS certificate (cert-manager)

### Steps

1. **Update the registry base and the Talos machine config** in the public platform repository. Merge the change:
   ```bash
   # platform/resources/cloud/registry/base/
   # Copy the file of a mirror (PersistentVolumeClaim, Deployment and Service) and change it
   # Add the new file to kustomization.yaml

   # infrastructure/clusters/cloud/bootstrap/talos.tf
   # Add the new mirror to the two registries.mirrors blocks (control plane and worker)
   # Add the new host to internal_registry_hostnames
   ```

2. **Update the instance repository**. Create a branch first (step 1 of [Publish a Change](deploy.md#publish-a-change)):
   ```bash
   # public-platform.lock
   # Move the pin to the merged commit. The header of the file gives the command

   # infrastructure/clusters/cloud/bootstrap/talos.tf
   # Make the same change as in step 1

   # platform/components/cilium-gateway/cloud/gateway.yaml
   # Copy an https-registry-* listener. Change the name and the hostname

   # platform/resources/cloud/registry/registry-httproute.yaml
   # Copy the HTTPRoute of a mirror. Change the name, the hostname and the backend Service
   # Set sectionName to the name of the new listener

   # platform/resources/cloud/registry/kustomization.yaml
   # Add the new mirror to the patches that name each mirror
   ```
   Publish the change through a pull request ([Publish a Change](deploy.md#publish-a-change)).
   After the merge, wait until ArgoCD syncs the new mirror and its listener:
   ```bash
   kubectl get pods,httproute -n registry-system
   kubectl get certificate registry-internal-tls -n cilium-gateway
   ```

3. **Apply the Talos machine config for new servers**. The existing servers ignore the change:
   ```bash
   cd infrastructure/clusters/cloud/bootstrap
   ```

   With a credential helper ([runbooks README](../README.md#prerequisites)):

   ```bash
   <credential-helper> <hcloud-token-name> CLOUDFLARE_API_TOKEN -- \
     sh -c 'export HCLOUD_TOKEN="${<hcloud-token-name>}"; exec tofu apply'
   ```

   Without a credential helper, read two variables only. Do not source the whole file:

   ```bash
   export HCLOUD_TOKEN="$(sed -n 's/^<hcloud-token-name>=//p' <cloud-env-file> | head -1)"
   export CLOUDFLARE_API_TOKEN="$(sed -n 's/^CLOUDFLARE_API_TOKEN=//p' <cloud-env-file> | head -1)"
   tofu apply
   ```

4. **Patch the existing nodes**:
   ```bash
   cat > new-mirror.yaml <<'EOF'
   machine:
     network:
       extraHostEntries:
         - ip: <gateway-ip>
           aliases:
             - mirror-new-registry.<internal-domain>
     registries:
       mirrors:
         <new-registry>:
           endpoints:
             - https://mirror-new-registry.<internal-domain>
   EOF
   talosctl -e <controlplane-public-ip> -n <node-addresses> patch machineconfig --mode=no-reboot --patch @new-mirror.yaml
   ```

5. **Verify**. Pull an image on one node. Then make sure that the mirror logs the request:
   ```bash
   talosctl -e <controlplane-public-ip> -n <node-address> image pull <new-registry>/<image>
   kubectl logs -n registry-system deployment/mirror-new-registry --tail=20
   ```

## Emergency Procedures

### Bypass Mirrors (Direct Pull)

If mirrors are causing issues and you need to pull images directly:

**Note**: `tofu apply` changes the Talos machine config of new servers only. The existing nodes need a patch. The patch does not reboot the nodes.

1. **Remove the mirrors from the existing nodes** (temporary fix). The nodes then pull directly from upstream:
   ```bash
   cat > mirrors-off.yaml <<'EOF'
   machine:
     registries:
       mirrors:
         $patch: delete
   EOF
   talosctl -e <controlplane-public-ip> -n <node-addresses> patch machineconfig --mode=no-reboot --patch @mirrors-off.yaml
   ```

2. **Remove the mirrors from new servers**. Do this step only if you create a server before you restore the mirrors:
   - Comment out the two `registries` blocks in `talos.tf`
   - Run `tofu apply` as in step 3 of [Adding a New Mirror](#adding-a-new-mirror)

3. **Restore the mirrors after the fix**:
   - If you did step 2, uncomment the `registries` blocks and run `tofu apply` again
   - Write all mirrors of `talos.tf` to `mirrors-on.yaml`. [Talos Machine Configuration](../../../infrastructure/clusters/cloud/bootstrap/README.md#talos-machine-configuration) shows the format
   - Patch the existing nodes:
     ```bash
     talosctl -e <controlplane-public-ip> -n <node-addresses> patch machineconfig --mode=no-reboot --patch @mirrors-on.yaml
     ```

### Force Sync Registry App

```bash
# Force ArgoCD to sync registry resources
kubectl patch application registry -n argocd \
  --type merge \
  -p '{"operation": {"initiatedBy": {"username": "admin"}, "sync": {"prune": true}}}'

# Or via ArgoCD CLI
argocd app sync registry --force
```

### Recreate Registry Deployment

```bash
# Delete and let ArgoCD recreate
kubectl delete deployment mirror-docker-io -n registry-system

# ArgoCD will detect drift and recreate
# Or force sync
argocd app sync registry
```

## Related

- Cloud Registry Resources: `platform/resources/cloud/registry/README.md`
- [ADR 0008: Container Registry Strategy](../../adr/0008-container-registry-strategy.md)
- Cloud Bootstrap README: `infrastructure/clusters/cloud/bootstrap/README.md`
- [Troubleshooting Pods](debug.md)
