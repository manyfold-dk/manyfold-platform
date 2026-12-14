#!/usr/bin/env bash
#
# no-credential-canary.sh -- prove that no credential from an environment file reaches the
# devcontainer, a shell in it, or a file in it.
#
# The test generates a random canary value, writes it into a fixture .env under the names a
# credential has, and checks that the value appears nowhere it must not:
#
#   Host part (no image, no container; a stand-in docker records every call):
#     scripts/dev-shell.sh on both start branches (interactive, and --daemon), from the main
#     checkout and from a Git worktree, with the default file and with --env-file. Checked:
#     every docker argument, every file passed to docker run --env-file, the script's output.
#
#   Container part (the devcontainer image; skipped with --host-only):
#     - interactive and daemon: the start script that dev-shell.sh passed on that branch, run
#       in the image with the environment file it passed and the fixture .env at
#       /workspace/.env, with a terminal (docker run -i -t), until it has become the
#       container's zsh. The test checks that this zsh has a terminal, as with dev-shell.sh,
#       and then runs the probe through docker exec. Unlike dev-shell.sh, the test starts both
#       detached, so that no terminal is needed on the host;
#     - post-create: the postCreateCommand of devcontainer.json, run with the remoteEnv of
#       devcontainer.json.
#     In each: the probe's own environment; zsh and bash, login and interactive, and sh; the
#     environment of every process in the container; the environment that the start script
#     or the post-create command gives its children (the fixture's setup-worktree-paths.sh
#     is a recorder, see below); every file outside /workspace; and the Git route: no
#     credential helper configured, and git credential fill gets no password for github.com.
#
#     The fixture's copy of .devcontainer/setup-worktree-paths.sh, which this test does not
#     cover, is replaced by a recorder. The real script needs the host's worktree layout,
#     which the fixture does not have, and stops the post-create command when it fails. The
#     recorder writes the number of canary lines in its environment and exits 0.
#
# Positive controls: the names that dev-shell.sh passes (QUARKUS_HTTP_HOST, GITHUB_USERNAME),
# and on the post-create path the remoteEnv of devcontainer.json, must arrive, so that an
# empty environment cannot pass the test by accident.
#
# The fixture holds synthetic values only. The test reads no real environment file: it runs
# dev-shell.sh in a fixture repository, with HOME set to an empty fixture directory.
#
# Usage:
#   .devcontainer/tests/no-credential-canary.sh [--host-only] [--tree <dir>] [--image <tag>] [--build]
#     --tree <dir>   the checkout whose scripts are tested (default: this checkout)
#     --image <tag>  the devcontainer image (default: manyfold-devcontainer:canary)
#     --build        build the image from <tree>/.devcontainer first (also when it is missing)
#
# Exit status: 0 when every check passes, 1 when any check fails, 2 for a usage error.

set -euo pipefail

TREE="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
IMAGE="manyfold-devcontainer:canary"
HOST_ONLY=false
BUILD=false
while [ $# -gt 0 ]; do
    case "$1" in
        --host-only) HOST_ONLY=true; shift ;;
        --build) BUILD=true; shift ;;
        --tree|--image)
            if [ $# -lt 2 ] || [ -z "$2" ]; then
                echo "$0: $1 needs a value" >&2; exit 2
            fi
            if [ "$1" = --tree ]; then
                TREE="$(cd "$2" && pwd)" || { echo "$0: no directory $2" >&2; exit 2; }
            else
                IMAGE="$2"
            fi
            shift 2 ;;
        *) echo "usage: $0 [--host-only] [--tree <dir>] [--image <tag>] [--build]" >&2; exit 2 ;;
    esac
done

FAILS=0
pass() { printf 'PASS  %s\n' "$1"; }
fail() { printf 'FAIL  %s\n' "$1"; FAILS=$((FAILS + 1)); }
# expect <label> <actual> <expected>
expect() { if [ "$2" = "$3" ]; then pass "$1 ($2)"; else fail "$1 (got $2, want $3)"; fi; }

WORK="$(mktemp -d "${TMPDIR:-/tmp}/no-credential-canary.XXXXXX")"
# Every container of this run carries this label and a name with this random run id; the
# cleanup removes the containers with the label, and no other container.
RUN_ID="$(od -An -N6 -tx1 /dev/urandom | tr -d ' \n')"
RUN_LABEL="no-credential-canary=$RUN_ID"
# shellcheck disable=SC2329  # runs from the EXIT trap
cleanup() {
    local id
    if [ "$HOST_ONLY" = false ]; then
        for id in $(docker ps -aq --filter "label=$RUN_LABEL" 2>/dev/null || true); do
            docker rm -f "$id" >/dev/null 2>&1 || true
        done
    fi
    rm -rf -- "$WORK"
}
trap cleanup EXIT

# The canary: random, generated now, never written anywhere but the fixture and the needle.
CANARY="canary$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')"
mkdir -p "$WORK/canary/shims" "$WORK/home"
printf '%s\n' "$CANARY" > "$WORK/canary/needle"
NEEDLE="$WORK/canary/needle"
# count_canary: the number of input lines that hold the canary
count_canary() { grep -cF -f "$NEEDLE" || true; }

# The fixture main checkout: the tested scripts, an environment file and a worktree.
FIX="$WORK/fixture"
mkdir -p "$FIX/scripts"
cp "$TREE/scripts/dev-shell.sh" "$FIX/scripts/"
cp -R "$TREE/.devcontainer" "$FIX/.devcontainer"
cat > "$FIX/.devcontainer/setup-worktree-paths.sh" <<'EOF'
#!/bin/sh
# canary recorder: the environment that the start script or the post-create command gives
env | grep -cF -f /canary/needle > /tmp/canary-child || true
EOF
chmod +x "$FIX/.devcontainer/setup-worktree-paths.sh"
cat > "$FIX/.env" <<EOF
# fixture: synthetic values, generated by the test
GITHUB_PERSONAL_ACCESS_TOKEN=$CANARY
GH_TOKEN=$CANARY
FIXTURE_API_KEY="$CANARY"
export FIXTURE_EXPORTED_SECRET=$CANARY
QUARKUS_HTTP_HOST=fixture-listen-host
GITHUB_USERNAME=canary-user
EOF
cp "$FIX/.env" "$WORK/explicit.env"
# The lines that dev-shell.sh must pass: the positive control of both start branches.
printf '%s\n' QUARKUS_HTTP_HOST=fixture-listen-host GITHUB_USERNAME=canary-user > "$WORK/canary/allowed-interactive"
cp "$WORK/canary/allowed-interactive" "$WORK/canary/allowed-daemon"
git -C "$FIX" init -q
git -C "$FIX" add scripts .devcontainer
git -C "$FIX" -c user.name=canary -c user.email=canary@example.invalid commit -q -m fixture
git -C "$FIX" worktree add -q --detach "$WORK/fixture-wt"

# ---------------------------------------------------------------------------------------
# Host part: a stand-in docker records each call and a copy of each --env-file.
# ---------------------------------------------------------------------------------------
cat > "$WORK/canary/shims/docker" <<'EOF'
#!/usr/bin/env bash
n=$(( $(cat "$FAKE_DOCKER_DIR/count" 2>/dev/null || echo 0) + 1 ))
echo "$n" > "$FAKE_DOCKER_DIR/count"
d="$FAKE_DOCKER_DIR/call-$n"
mkdir -p "$d"
printf '%s\0' "$@" > "$d/argv"
prev=""
for a in "$@"; do
    [ "$prev" = "--env-file" ] && cp -- "$a" "$d/env-file"
    prev="$a"
done
case "$1" in
    inspect) echo false ;;   # the container is not running
    container) exit 1 ;;     # container inspect: no such container
esac
exit 0
EOF
chmod +x "$WORK/canary/shims/docker"

# run_dev_shell <label> <dir> [args...]: runs dev-shell.sh from <dir> against the stand-in
run_dev_shell() {
    local label="$1" dir="$2"; shift 2
    local calls="$WORK/calls-$label"
    mkdir -p "$calls"
    (cd "$dir" && env HOME="$WORK/home" TERM_PROGRAM=canary-term FAKE_DOCKER_DIR="$calls" \
        PATH="$WORK/canary/shims:$PATH" bash ./scripts/dev-shell.sh "$@") \
        > "$calls/output" 2>&1 || true
    local runs=0 leaked=0 allowed=0 d
    for d in "$calls"/call-*; do
        [ "$(tr '\0' '\n' < "$d/argv" | head -1)" = run ] && runs=$((runs + 1))
    done
    expect "host $label: docker run called once" "$runs" 1
    for d in "$calls"/call-*; do
        leaked=$((leaked + $(tr '\0' '\n' < "$d/argv" | count_canary)))
        if [ -f "$d/env-file" ]; then
            leaked=$((leaked + $(count_canary < "$d/env-file")))
            allowed=$((allowed + $(grep -cxF -f "$WORK/canary/allowed-interactive" "$d/env-file" || true)))
            cp "$d/env-file" "$calls/passed.env"
        fi
        # the start script is the last argument of docker run
        if [ "$(tr '\0' '\n' < "$d/argv" | head -1)" = run ]; then
            python3 -c 'import sys; a=open(sys.argv[1],"rb").read().split(b"\0")[:-1]; sys.stdout.buffer.write(a[-1])' \
                "$d/argv" > "$calls/startup.sh"
        fi
    done
    leaked=$((leaked + $(count_canary < "$calls/output")))
    expect "host $label: canary in docker arguments, --env-file or output" "$leaked" 0
    expect "host $label: QUARKUS_HTTP_HOST and GITHUB_USERNAME passed" "$allowed" 2
}

echo "== host part (tree: $TREE)"
run_dev_shell interactive "$FIX"
run_dev_shell daemon "$FIX" --daemon
run_dev_shell worktree "$WORK/fixture-wt"
run_dev_shell explicit "$FIX" --env-file "$WORK/explicit.env" --daemon

if [ "$HOST_ONLY" = true ]; then
    echo "== container part skipped (--host-only)"
    [ "$FAILS" -eq 0 ] && { echo "ALL PASS"; exit 0; }
    echo "$FAILS FAILED"; exit 1
fi

# ---------------------------------------------------------------------------------------
# Container part
# ---------------------------------------------------------------------------------------
echo "== container part (image: $IMAGE)"
if [ "$BUILD" = true ] || ! docker image inspect "$IMAGE" >/dev/null 2>&1; then
    docker build -q -t "$IMAGE" -f "$TREE/.devcontainer/Dockerfile" \
        --build-arg USER_UID="$(id -u)" --build-arg USER_GID="$(id -g)" "$TREE/.devcontainer" >/dev/null
fi

# The probe prints "<label> <check> <count>" lines. Counts are lines holding the canary,
# except where the check names another count.
cat > "$WORK/canary/probe.sh" <<'EOF'
#!/bin/sh
label="$1"; needle=/canary/needle
out() { printf 'probe %s %s %s\n' "$label" "$1" "$2"; }
cnt() { grep -cF -f "$needle" || true; }
out self "$(env | cnt)"
out allowed "$(env | grep -cxF -f "/canary/allowed-$label" || true)"
for s in "zsh -c" "zsh -i -c" "zsh -l -c" "zsh -l -i -c" "bash -c" "bash -l -c" "bash -i -c" "sh -c"; do
    # shellcheck disable=SC2086
    out "$(echo "$s" | tr ' ' '_')" "$($s env </dev/null 2>/dev/null | cnt)"
done
# Every process environment. The container's processes run as this user; root cannot read
# them without CAP_SYS_PTRACE, which docker drops. An environment that cannot be opened while
# its process still exists is counted, so that the check cannot pass by reading nothing.
out processes "$(for f in /proc/[0-9]*/environ; do tr '\0' '\n' < "$f" 2>/dev/null; done | cnt)"
unread=0
for f in /proc/[0-9]*/environ; do
    { : < "$f"; } 2>/dev/null || { [ -e "$f" ] && unread=$((unread + 1)); }
done
out processes_unreadable "$unread"
if sudo -n true 2>/dev/null; then
    out files "$(sudo -n grep -rlIF -f "$needle" /home /root /tmp /var/tmp /etc /run 2>/dev/null | wc -l | tr -d ' ')"
else
    out files_without_root "$(grep -rlIF -f "$needle" /home /tmp /var/tmp 2>/dev/null | wc -l | tr -d ' ')"
fi
out git_helpers "$(git config --global --get-all credential.helper 2>/dev/null | wc -l | tr -d ' ')"
out git_fill_password "$(printf 'protocol=https\nhost=github.com\n\n' | GIT_TERMINAL_PROMPT=0 GIT_ASKPASS=/bin/false SSH_ASKPASS=/bin/false git credential fill 2>/dev/null | grep -c '^password=' || true)"
if [ -f /tmp/canary-child ]; then
    out child "$(cat /tmp/canary-child)"
else
    out child_not_recorded 1
fi
EOF

# check_probe <label> <probe output file> <allowed count>
check_probe() {
    local label="$1" file="$2" allowed="$3" check count
    if ! grep -q "^probe $label self " "$file"; then
        fail "container $label: the probe did not run"; return
    fi
    while read -r _ _ check count; do
        case "$check" in
            allowed) expect "container $label: passed names arrive" "$count" "$allowed" ;;
            *) expect "container $label: $check" "$count" 0 ;;
        esac
    done < <(grep "^probe $label " "$file")
}

COMMON=(-v "$FIX:/workspace" -v "$WORK/canary:/canary:ro" -w /workspace)

# run_start_branch <label>: runs the start script of that dev-shell.sh branch with a terminal,
# waits until it has become the container's zsh, checks that this zsh has a terminal, and
# runs the probe through docker exec.
run_start_branch() {
    local label="$1" c="canary-$1-$RUN_ID" ready=false
    if ! docker run -d -i -t --name "$c" --label "$RUN_LABEL" "${COMMON[@]}" \
        --env-file "$WORK/calls-$label/passed.env" "$IMAGE" \
        zsh -c "$(cat "$WORK/calls-$label/startup.sh")" >/dev/null; then
        fail "container $label: docker run failed"; return
    fi
    for _ in $(seq 1 60); do
        if [ "$(docker exec "$c" cat /proc/1/cmdline 2>/dev/null | tr '\0' ' ')" = "zsh " ]; then
            ready=true; break
        fi
        sleep 1
    done
    if [ "$ready" = false ]; then
        fail "container $label: the start script did not become zsh within 60 seconds"; return
    fi
    expect "container $label: the start script ends in zsh with a terminal" \
        "$(docker exec "$c" readlink /proc/1/fd/0 2>/dev/null | sed -n 's|^/dev/pts/.*|terminal|p')" terminal
    docker exec "$c" sh /canary/probe.sh "$label" > "$WORK/probe-$label" 2>&1 || true
    check_probe "$label" "$WORK/probe-$label" 2
}
run_start_branch interactive
run_start_branch daemon

# post-create: the command from devcontainer.json, with the remoteEnv of devcontainer.json,
# as the image's user. remoteEnv is also the positive control of this path.
python3 - "$TREE/.devcontainer/devcontainer.json" "$FIX" "$WORK/postcreate.cmd" \
    "$WORK/canary/allowed-postcreate" <<'EOF'
import json, sys
config, workspace, cmd_out, env_out = sys.argv[1:]
src = open(config, encoding="utf-8").read()
out, i, n, in_str = [], 0, len(src), False
while i < n:
    ch = src[i]
    if in_str:
        out.append(ch)
        if ch == "\\":
            out.append(src[i + 1]); i += 1
        elif ch == '"':
            in_str = False
    elif ch == '"':
        in_str = True; out.append(ch)
    elif src.startswith("//", i):
        while i < n and src[i] != "\n":
            i += 1
        continue
    elif src.startswith("/*", i):
        i = src.index("*/", i) + 2
        continue
    else:
        out.append(ch)
    i += 1
cfg = json.loads("".join(out))
open(cmd_out, "w", encoding="utf-8").write(cfg["postCreateCommand"])
with open(env_out, "w", encoding="utf-8") as f:
    for name, value in cfg.get("remoteEnv", {}).items():
        f.write(f"{name}={value.replace('${localWorkspaceFolder}', workspace)}\n")
EOF
c="canary-postcreate-$RUN_ID"
if docker run -d --name "$c" --label "$RUN_LABEL" "${COMMON[@]}" \
    --env-file "$WORK/canary/allowed-postcreate" "$IMAGE" sleep infinity >/dev/null; then
    docker exec "$c" /bin/sh -c "$(cat "$WORK/postcreate.cmd")" > "$WORK/postcreate-output" 2>&1 || true
    if grep -qF -f "$NEEDLE" "$WORK/postcreate-output"; then
        fail "container postcreate: canary in the command's output"
    else
        pass "container postcreate: no canary in the command's output"
    fi
    docker exec "$c" sh /canary/probe.sh postcreate > "$WORK/probe-postcreate" 2>&1 || true
    check_probe postcreate "$WORK/probe-postcreate" "$(grep -c . "$WORK/canary/allowed-postcreate")"
else
    fail "container postcreate: docker run failed"
fi

[ "$FAILS" -eq 0 ] && { echo "ALL PASS"; exit 0; }
echo "$FAILS FAILED"
exit 1
