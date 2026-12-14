#!/usr/bin/env bash
#
# Git credentials in the devcontainer: the container holds none.
# This script runs when the devcontainer is created and when scripts/dev-shell.sh starts a
# container.
#
# The container gets no GitHub token: no environment file is read into it, and no credential
# is stored in it. Fetching a public repository works inside the container. Run git push, and
# a gh command that needs a login, on the host.
#
# An earlier version of this script wrote a token from the environment to
# ~/.git-credentials/github and pointed git's credential helper at that file. In a container
# whose home directory still holds them, this script removes exactly that file and that
# helper setting, so the old token does not stay behind. It changes nothing else.

set -e

old_store="$HOME/.git-credentials/github"
old_helper="store --file ~/.git-credentials/github"

if git config --global --get-all credential.helper 2>/dev/null | grep -qxF -- "$old_helper"; then
    git config --global --fixed-value --unset-all credential.helper "$old_helper"
    echo "ℹ️  Removed the git credential helper setting of an earlier container setup"
fi
if [ -f "$old_store" ]; then
    rm -f -- "$old_store"
    rmdir -- "$HOME/.git-credentials" 2>/dev/null || true
    echo "ℹ️  Removed the stored GitHub token of an earlier container setup"
fi

echo "ℹ️  This container holds no GitHub credential."
echo "   Fetching a public repository works here. Run git push, and a gh command that needs"
echo "   a login, on the host."
