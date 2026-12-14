# Development Container

Fully containerized development environment for the Manyfold Platform. All tools run inside a container, keeping your Mac clean.

## Table of Contents

- [What's Included](#whats-included)
- [Prerequisites](#prerequisites)
- [Quick Start](#quick-start)
- [Git Credentials](#git-credentials)
- [Verify Installation](#verify-installation)
- [Running Services](#running-services)
- [Ports](#ports)
- [Building and Deploying](#building-and-deploying)
- [Persistent Volumes](#persistent-volumes)
- [Customization](#customization)
- [Troubleshooting](#troubleshooting)
- [Architecture](#architecture)
- [File Structure](#file-structure)
- [References](#references)

## What's Included

- **Java 25 LTS** (Eclipse Temurin) + **Maven 3.9.12**
- **Node.js 24 LTS** + **pnpm 10**
- **Quarkus CLI** + **Claude CLI**
- **kubectl** + **Helm** + **kustomize** (Kubernetes tools)
- **Python 3** with PyYAML (an installation's render harness)
- **sops** + **age** (secrets encryption)
- **zsh** with oh-my-zsh and Powerlevel10k

## Prerequisites

1. **Docker Desktop**: `brew install --cask docker` then start from Applications
2. **VS Code** with **Dev Containers** extension

## Quick Start

### VS Code (Recommended)

1. Open project in VS Code
2. `Cmd+Shift+P` → **Dev Containers: Reopen in Container**
3. Wait for build (5-10 min first time, 10-30 sec after)

### Direct Docker

```bash
./scripts/dev-shell.sh              # Interactive shell
./scripts/dev-shell.sh --daemon     # Background mode
./scripts/dev-shell.sh --exec zsh   # Attach to running container
./scripts/dev-shell.sh --help       # All options
```

## Git Credentials

The devcontainer holds no credential. No environment file is read into it, and no GitHub
token is stored in it.

- **From the environment file**, `./scripts/dev-shell.sh` passes only `LOCAL_WORKSPACE_FOLDER`,
  `TERM_PROGRAM`, `QUARKUS_HTTP_HOST` and `GITHUB_USERNAME`. Every other line stays on the host.
  The VS Code configuration reads no environment file.
- **Shells** in the container load no environment file: neither the start command, the
  post-create command nor the shell profile sources `/workspace/.env`.
- **Git:** fetching a public repository works inside the container. Run `git push`, and a `gh`
  command that needs a login, on the host.
- **An image or container from before this setup** keeps the old behaviour: its shell profile
  still reads `/workspace/.env`, and a container keeps the environment it was created with.
  Rebuild once: `./scripts/dev-shell.sh --rebuild` (or `--rebuild-daemon`), or **Dev
  Containers: Rebuild Container** in VS Code. `dev-shell.sh` builds the image only when it is
  missing, and restarts an existing daemon container as it is.
- **A token that an earlier setup stored** in `~/.git-credentials/github`, with its credential
  helper setting, is removed by `setup-git-credentials.sh` each time it runs: when
  `dev-shell.sh` starts or restarts a container, and when VS Code creates one. Without that
  helper setting, the script leaves a file at that path as it is and says so.

The VS Code Dev Containers extension can forward the host's own Git credential helper and SSH
agent into the container, independently of this configuration. Whether it does is a setting of
the editor on the host, not of this repository.

```bash
# Check that no credential helper is configured in the container
git config --global --get-all credential.helper
```

## Verify Installation

```bash
java -version           # openjdk 25.0.x
mvn --version           # Apache Maven 3.9.12
node --version          # v24.x.x
pnpm --version          # 10.x.x
quarkus version         # Quarkus CLI
claude --version        # Claude Code CLI
kubectl version --client # Kubernetes CLI
helm version            # Helm package manager
kustomize version       # kustomize (render harness)
sops --version          # SOPS secrets encryption
age --version           # age encryption tool
```

## Running Services

**Backend (Quarkus)**:
```bash
cd /workspace/apps/website/backend
mvn quarkus:dev
# http://localhost:8080
```

**Frontend (Vue + Vite)**:
```bash
cd /workspace/apps/website/frontend
pnpm install && pnpm dev
# http://localhost:5173
```

## Ports

| Port | Service |
|------|---------|
| 8080 | Quarkus backend API |
| 5173 | Vite frontend dev server |
| 9229 | Node.js debugger |

## Building and Deploying

The devcontainer builds and tests code; it does not deploy. There is one cluster, the cloud
cluster: the local kind cluster, its deploy scripts and its pipeline scripts were retired on
2026-09-27.

- Prove a change inside the devcontainer with the application's own tests and build
  (`mvn verify`, `pnpm build`) and, for manifests, a render: `kustomize build` of the changed
  directory here, and in an installation its render harness, which renders every Argo CD
  Application before and after a change and compares the two.
- In an installation, a reviewed merge has CI (GitHub Actions) build and push the application
  images and commit the new tags, and Argo CD deploys its `main` to the cloud cluster. The
  public repository's CI verifies a change (the publication gate, a secret scan, a render of
  every Kustomize directory, the application builds, a link check) and deploys nothing.
- Read the cloud cluster from inside the devcontainer through the mounted `~/.kube`:

```bash
kubectl --kubeconfig ~/.kube/config-manyfold-cloud get applications -n argocd
```

## Persistent Volumes

These volumes persist across container rebuilds:

| Volume | Path | Purpose |
|--------|------|---------|
| `claude-config` | `~/.claude` | Claude CLI authentication |
| `codex-config` | `~/.codex` | Codex CLI authentication |
| `maven-repo` | `~/.m2/repository` | Maven dependencies |
| `pnpm-store` | `~/.local/share/pnpm/store` | pnpm packages |

**Bind Mounts** (from macOS host):

| macOS Host Path | Container Path | Purpose |
|---------|---------------|---------|
| `~/.kube` | `~/.kube` | kubectl config (read-only) |
| `~/.manyfold-worktrees` | `~/.manyfold-worktrees` | Git worktrees |

## Customization

### Add VS Code Extensions

Edit `devcontainer.json`:
```json
"extensions": ["your.extension.id"]
```

### Add System Packages

Edit `Dockerfile`:
```dockerfile
RUN apt-get update && apt-get install -y your-package
```

### Rebuild After Changes

- VS Code: `Cmd+Shift+P` → "Dev Containers: Rebuild Container"
- CLI: `./scripts/dev-shell.sh --build`

## Troubleshooting

**Container won't start**:
```bash
docker info       # Check if Docker is running
# If not running, start Docker Desktop from Applications
```

**kubectl can't connect to the cloud cluster**:

The devcontainer reads the host's `~/.kube` through a bind mount. Make sure:
1. `~/.kube/config-manyfold-cloud` exists on the host
2. The `~/.kube` directory is mounted into the devcontainer (should be automatic)

```bash
# Check that the cloud kubeconfig reaches the cluster
kubectl --kubeconfig ~/.kube/config-manyfold-cloud get nodes
```

**Permission issues with git**:
```bash
git config --global --add safe.directory /workspace
```

**Exit container**: `Cmd+Shift+P` → "Dev Containers: Reopen Folder Locally"

## Architecture

- **Base**: Ubuntu 24.04 (ARM64/Apple Silicon or x86-64, following the build host)
- **User**: vscode (non-root with sudo)
- **Workspace**: `/workspace`
- **Java Home**: `/usr/lib/jvm/temurin-25-jdk` (a link to the architecture-specific directory)
- **Maven Home**: `/opt/maven`

## File Structure

```
.devcontainer/
├── Dockerfile           # Container image definition
├── devcontainer.json    # VS Code Dev Container config
├── dotfiles/            # Shell configuration (zshrc, p10k)
├── tests/               # The no-credential canary test
├── README.md            # This file
└── QUICK-START.md       # Quick reference
```

## References

- [VS Code Dev Containers](https://code.visualstudio.com/docs/devcontainers/containers)
- [Docker Desktop](https://www.docker.com/products/docker-desktop/)
