# ggp-appengine

Shared Java 21 cloud utilities (`org.ggp:ggp-cloud-common:2.1.0`) and unified build, verification, and deployment tooling for the GGP.org services.

## Contents

- `src/` — `ggp-cloud-common` library (Datastore client helpers, SSRF-safe HTTP/1.1 client, match signature verification, Firebase/OIDC token verification, rate limiting, SSE broadcaster, security headers, and bounded compression).
- `tools/ggp` — Unified CLI for bootstrapping, building, testing, auditing, and deploying all GGP.org repositories.
- `tools/gradle-workspace/` — Single-daemon Gradle 8.8 composite workspace with live dependency substitution for `org.ggp:ggp-cloud-common`.
- `tools/ggp-base-publisher/` — Packages an unmodified headless core of `ggp-org/ggp-base` with Guava relocated to `org.ggp.base.shaded.guava`.
- `tools/sync-maven-cache.mjs` — Mirrors Artifact Registry `maven-central-cache` into `~/.cache/ggp/ar-m2-mirror` in parallel to avoid Maven Central rate limits.
- `tools/firebase-hosting-deploy.mjs` — Direct Firebase Hosting REST API uploader with cached gzip SHA-256 digests and `--dry-run`.
- `tools/cloud-run-deploy.mjs` — Direct Cloud Run REST deployer with 3rd-party-only deps base caching, deterministic USTAR thin app layers, direct Registry v2 append (workstations), and `crane append` Cloud Build fallback (remote VMs).
- `tools/appengine-deploy.mjs` — Zero-copy direct App Engine REST deployer supporting `war-root.zip`, persistent SHA-1 and GCS blob caching, fast polling, and redundant-promote avoidance.
- `tools/check-secrets.sh` — Scans repositories for private keys, API keys, and tokens (prints paths/line numbers only).
- `tools/check-responsive.py` — Concurrent async headless Chromium layout checks across mobile, tablet, and desktop viewports (`--app all|website|repository|tiltyard`).

## Local Development

Clone all `ggp-org` repositories side by side in a common parent directory (plus `ggp-base` if publishing locally).

```bash
# Bootstrap ggp-base (parallel REST), UI node_modules, Gradle daemon, and ggp-cloud-common
./tools/ggp bootstrap

# Build content-hash cached UI bundles and thin-JAR Java runtimes (pass --force to bypass UI cache)
./tools/ggp build all

# Run secret scan, UI copy audit, concurrent responsive checks, and all UI/Java tests
./tools/ggp check

# Skip headless browser checks for rapid inner-loop verification
./tools/ggp check --fast

# Audit a single frontend across all viewports
./tools/ggp check-responsive --app website
```

To build and test `ggp-cloud-common` standalone (with `ggp-base` checked out alongside):

```bash
gradle -p tools/ggp-base-publisher -PggpBaseSrcDir=../ggp-base publishToMavenLocal
gradle test publishToMavenLocal
```

## Deployment

Use `./tools/ggp deploy <target>` (`website`, `tiltyard`, `repository`, `database`, `spectator`, `webplayer`, or `all`).

- `--dry-run` — Authenticates, verifies cache hits, and prints exact files/layers to upload without changing live traffic.
- `--ui-only` — Reuses existing `build/runtime/` artifacts and skips Gradle compilation.
- `--skip-tests` — Skips unit tests before deploying.
- `--force` — Forces UI rebuilds even when content hashes match `dist/.ggp-build.hash`.

Legacy pre-modernization code is preserved at tag `legacy-gae-java7`.
