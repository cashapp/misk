#!/usr/bin/env bash
set -euo pipefail

# The bin/.*.pkg files are identical symlinks to bin/hermit, so hashFiles() ignores version bumps.
# Hash the file names, which carry the package versions, instead.
hash=$({ printf '%s\n' bin/.*.pkg; cat bin/hermit.hcl; } | sha256sum | cut -d' ' -f1)
echo "hash=$hash" >> "$GITHUB_OUTPUT"
