#!/usr/bin/env bash
set -euo pipefail

# GitHub release assets can intermittently fail to download during bootstrap.
for delay in 0 2 4 8; do
  sleep "$delay"
  # Install every package so the shared package cache is complete, whichever job saves it.
  if ./bin/hermit install && hermit_env=$(./bin/hermit env -r); then
    printf '%s\n' "$hermit_env" >> "$GITHUB_ENV"
    exit 0
  fi
done
exit 1
