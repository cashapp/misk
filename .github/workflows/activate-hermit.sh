#!/usr/bin/env bash
set -euo pipefail

# Usage: activate-hermit.sh <tool>...
#
# GitHub release assets and other package hosts can intermittently fail. Hermit downloads a
# package on the first run of its tool, so run each tool the job needs here, under retry, instead
# of letting the job's first invocation download it without retry. Running `./bin/<tool>` keeps
# the versions pinned in bin/ and skips packages the job never uses.
install_tools() {
  local tool
  for tool in "$@"; do
    "./bin/$tool" --version >/dev/null || return 1
  done
}

for delay in 0 2 4 8; do
  sleep "$delay"
  if hermit_env=$(./bin/hermit env -r) && install_tools "$@"; then
    printf '%s\n' "$hermit_env" >> "$GITHUB_ENV"
    exit 0
  fi
done
exit 1
