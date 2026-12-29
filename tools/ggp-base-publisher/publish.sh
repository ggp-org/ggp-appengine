#!/usr/bin/env bash
set -euo pipefail

# Reproducibly clones unmodified ggp-org/ggp-base at a pinned commit SHA and publishes
# org.ggp:ggp-base:1.0.0 to mavenLocal() (or Google Cloud Artifact Registry if
# -PartifactRegistryUrl=... is passed).

PINNED_SHA="44db132b5f1aa8467b1b990914e2e3c64ecbd87b"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

echo "Cloning ggp-org/ggp-base at pinned commit ${PINNED_SHA}..."
git clone --depth 1 https://github.com/ggp-org/ggp-base.git "$TMP_DIR/ggp-base"
ACTUAL_SHA="$(git -C "$TMP_DIR/ggp-base" rev-parse HEAD)"
if [ "$ACTUAL_SHA" != "$PINNED_SHA" ]; then
  git -C "$TMP_DIR/ggp-base" fetch --depth 1 origin "$PINNED_SHA"
  git -C "$TMP_DIR/ggp-base" checkout "$PINNED_SHA"
fi

gradle -p "$SCRIPT_DIR" -PggpBaseSrcDir="$TMP_DIR/ggp-base" "${@:-publishToMavenLocal}"
