#!/usr/bin/env bash
set -euo pipefail

# GitHub release assets and other package hosts can intermittently fail. Install packages here,
# under retry, instead of letting the first tool invocation download them without retry.
for delay in 0 2 4 8; do
  sleep "$delay"
  if ./bin/hermit install && hermit_env=$(./bin/hermit env -r); then
    printf '%s\n' "$hermit_env" >> "$GITHUB_ENV"
    exit 0
  fi
done
exit 1
