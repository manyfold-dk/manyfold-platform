# Upgrade Kubernetes Version

Procedure for upgrading the Kubernetes version on a Talos cluster.

## Table of Contents

- [Placeholders](#placeholders)
- [Prerequisites](#prerequisites)
- [Pre-Upgrade Checklist](#pre-upgrade-checklist)
- [Upgrade Procedure](#upgrade-procedure)
  - [Step 1: Show the Plan](#step-1-show-the-plan)
  - [Step 2: Upgrade the Cluster](#step-2-upgrade-the-cluster)
  - [Step 3: Verify the Upgrade](#step-3-verify-the-upgrade)
- [Troubleshooting](#troubleshooting)
- [Rollback](#rollback)
- [Related](#related)

## Placeholders

Replace these placeholders with the values of your installation:

| Placeholder | Value |
|---|---|
| `<cp-1-ip>` | The private IP address of the first control plane node. |
| `<old-version>` | The Kubernetes version that runs now, without the `v` prefix. |
| `<target-version>` | The Kubernetes version to upgrade to, without the `v` prefix. The Talos support matrix gives the versions that Talos supports. |
| `<node-ip>` | The private IP address of the node that the step names. |

## Prerequisites

- Talos version that supports the target Kubernetes version
- Check compatibility at https://www.talos.dev/latest/introduction/support-matrix/

```bash
# Check current versions
kubectl version
talosctl version --nodes <cp-1-ip>
```

## Pre-Upgrade Checklist

1. **Verify Talos supports target K8s version**
   - Each Talos version supports a range of Kubernetes versions
   - Check the [support matrix](https://www.talos.dev/latest/introduction/support-matrix/)

2. **Review Kubernetes release notes**
   - https://kubernetes.io/releases/
   - Check for deprecated APIs and breaking changes

3. **Verify cluster health**
   ```bash
   kubectl get nodes
   kubectl get pods -A | grep -v Running | grep -v Completed
   ```

4. **Take an etcd snapshot of this hour**

   Do [Creating a Backup](etcd-recovery.md#creating-a-backup). Keep the file outside the cluster. The snapshot contains every Secret of the cluster: protect it like a key.

5. **Check for deprecated API usage**
   ```bash
   # Install kubent if needed
   brew install kubent

   # Check for deprecated APIs
   kubent
   ```

## Upgrade Procedure

One command upgrades the whole cluster. The `--nodes` option names the control plane node that gets the API call. Do not run the command again for the other nodes.

### Step 1: Show the Plan

```bash
talosctl upgrade-k8s --nodes <cp-1-ip> --to <target-version> --dry-run
```

Read the output. It lists the nodes, the components and the base objects that the command applies again. The cluster DNS and `kube-proxy` can be among them. If another component replaces `kube-proxy` in your cluster, the command can install `kube-proxy` again. To prevent this, set `cluster.proxy.disabled: true` in the machine configuration of the control plane nodes. Then show the plan again.

### Step 2: Upgrade the Cluster

```bash
talosctl upgrade-k8s --nodes <cp-1-ip> --to <target-version>
```

The command does these steps:

1. It loads the new images on all nodes.
2. It updates the API server, the controller manager and the scheduler on each control plane node, one node after the other.
3. It updates `kube-proxy`, unless the machine configuration disables it.
4. It updates the kubelet on every node. Workloads can restart.
5. It applies the base objects of Talos again.
6. With Talos 1.13 or later, it deletes the base objects that the machine configuration no longer contains. The plan of step 1 shows them.

If the command fails, you can start it again. It continues from the point of the failure.

### Step 3: Verify the Upgrade

```bash
# All nodes show the same version
kubectl get nodes -o wide
kubectl version

# All pods run
kubectl get pods -A --field-selector=status.phase!=Running,status.phase!=Succeeded
```

## Troubleshooting

### API version deprecation warnings

If pods fail after upgrade due to deprecated APIs:

1. Check which resources are affected:
   ```bash
   kubectl get events -A | grep -i deprecated
   ```

2. Update manifests to use new API versions

3. Force ArgoCD resync:
   ```bash
   argocd app sync <app-name> --force
   ```

### Kubelet won't start after upgrade

```bash
# Check kubelet logs
talosctl logs kubelet --nodes <node-ip>

# Check dmesg for errors
talosctl dmesg --nodes <node-ip> | tail -100
```

### etcd issues during upgrade

See [etcd-recovery.md](etcd-recovery.md)

## Rollback

Within one minor version, the same command goes back to the old patch version. The code of the command accepts this path. We have no record of a try, so read the plan first:

1. **Show the plan:**
   ```bash
   talosctl upgrade-k8s --nodes <cp-1-ip> --to <old-version> --dry-run
   ```

2. **If the plan is correct, go back:**
   ```bash
   talosctl upgrade-k8s --nodes <cp-1-ip> --to <old-version>
   ```

The command refuses to go back to a lower minor version. The etcd snapshot does not bring the lower version back: it contains the objects of the cluster, not the versions on the nodes. The last resort is a new cluster:

1. **Set `kubernetes_version`** to the old version in the OpenTofu variables.
2. **Rebuild the cluster** with [disaster-recovery/full-rebuild.md](../disaster-recovery/full-rebuild.md).
3. **Restore the data** with [disaster-recovery/restore-backup.md](../disaster-recovery/restore-backup.md). The data goes back to the time of the last backup.

## Related

- [upgrade-os.md](upgrade-os.md) - Talos OS upgrades
- [etcd-recovery.md](etcd-recovery.md) - etcd cluster recovery
