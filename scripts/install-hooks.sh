#!/bin/sh
# Points this clone's git hooks at .githooks/, so the commit-msg hook checks every message before it is made.
# Run once after cloning (and in a new worktree: hooksPath is per clone).
set -eu
cd "$(git rev-parse --show-toplevel)"
git config core.hooksPath .githooks
echo "git hooks: core.hooksPath = .githooks"
