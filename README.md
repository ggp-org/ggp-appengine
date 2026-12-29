# ggp-appengine

Shared Java 21 cloud utilities (`org.ggp:ggp-cloud-common:2.0.0`) and unified build, verification, and deployment tooling for the GGP.org services.

## Contents

- `src/` — `ggp-cloud-common` library (Datastore helpers, Cloud Storage overflow, Secret Manager loading, Firebase Auth ID token verification, rate limiting, and bounded compression).
- `tools/ggp` — Unified CLI for bootstrapping, building, testing, auditing, and deploying all GGP.org repositories.
- `tools/ggp-base-publisher/` — Packages an unmodified headless core of `ggp-org/ggp-base` with Guava relocated to `org.ggp.base.shaded.guava`.
- `tools/firebase-hosting-deploy.mjs` — Direct Firebase Hosting REST API uploader (uses short-lived `gcloud auth print-access-token` credentials).
- `tools/check-secrets.sh` — Scans repositories for private keys, API keys, and tokens (prints paths/line numbers only).
- `tools/check-responsive.py` — Automated headless Chromium layout checks across mobile, tablet, and desktop viewports.

## Local Development

Clone all `ggp-org` repositories side by side in a common parent directory (plus `ggp-base` if publishing locally).

```bash
# Bootstrap local Maven cache & Gradle daemon settings (optional when using Artifact Registry)
./tools/ggp bootstrap

# Build UI packages and Java runtimes
./tools/ggp build all

# Run secret scan, UI copy audit, responsive checks, and all UI/Java tests
./tools/ggp check
```

To build and test `ggp-cloud-common` standalone (with `ggp-base` checked out alongside):

```bash
gradle -p tools/ggp-base-publisher -PggpBaseSrcDir=../ggp-base publishToMavenLocal
gradle test publishToMavenLocal
```

## Deployment

Use `./tools/ggp deploy <target>` (`website`, `tiltyard`, `repository`, `database`, `spectator`, `webplayer`, or `all`).
Legacy pre-modernization code is preserved at tag `legacy-gae-java7`.
