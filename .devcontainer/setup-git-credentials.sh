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
# ~/.git-credentials/github and pointed git's credential helper at that file. Where the
# global git configuration still holds that one helper setting, this script removes the
# setting, the file, and the ~/.git-credentials directory when it is then empty, so the old
# token does not stay behind. Without that setting, it deletes nothing: a file at that path
# stays, and the script says so.

set -e

old_store="$HOME/.git-credentials/github"
# The earlier helper setting, as a git config value pattern that matches that one value only.
# A pattern, not --fixed-value, so that every git version reads it.
old_helper_re='^store --file ~/\.git-credentials/github$'

if git config --global --get-regexp '^credential\.helper$' "$old_helper_re" >/dev/null 2>&1; then
    git config --global --unset-all credential.helper "$old_helper_re"
    echo "ℹ️  Removed the git credential helper setting of an earlier container setup"
    if [ -f "$old_store" ]; then
        rm -f -- "$old_store"
        rmdir -- "$HOME/.git-credentials" 2>/dev/null || true
        echo "ℹ️  Removed the stored GitHub token of an earlier container setup"
    fi
elif [ -e "$old_store" ]; then
    echo "⚠️  $old_store exists, but no git setting of an earlier container setup names it."
    echo "   It stays as it is. Remove it yourself if it holds a token that you no longer need."
fi

echo "ℹ️  This container holds no GitHub credential."
echo "   Fetching a public repository works here. Run git push, and a gh command that needs"
echo "   a login, on the host."
