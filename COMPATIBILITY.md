# GGP.org Protocol, Immutability & Backwards-Compatibility Invariants

Every service and contributor (human or AI) working across the `ggp-org` ecosystem **MUST** uphold these four non-negotiable invariants. Breaking any of them breaks historical match integrity, external GGP players, or existing `ggp-base` clients.

---

## 1. Published GDL Rulesheets on `games.ggp.org` Are Immutable

- **Never retroactively modify the GDL content (`.kif`) or game semantics of a published game version** under `ggp-repository/war/root/games/<gameKey>/`.
- To fix a bug in a game's rules, publish a **new version directory** (`v1/`, `v2/`, ...) containing the new `.kif` and updated `METADATA` with `"version": N`, leaving all prior versions (`v0/`, `v1/`, ...) completely untouched.
- Non-rulesheet presentation assets (`.xsl` stylesheets, `.js` user interfaces, `.txt` descriptions) **may** be improved or fixed in place without changing game semantics.
- `ggp-repository` must remain strictly **read-only** over HTTP (no write/upload endpoints that can mutate published rulesheets) and must serve `.kif` bytes verbatim.
- **Enforcement**: Every published `.kif` file's SHA-256 hash is recorded in `ggp-repository/published-gdl-sha256.manifest` and verified by `ggp-appengine/tools/check-invariants.sh`, `ggp check`, and GitHub Actions CI. Adding a new game or a new `vN+1/` `.kif` is allowed (append its hash to the manifest); modifying or deleting any existing published `.kif` fails CI.

## 2. GGP Gaming Protocol Compliance (Match Host ↔ Game Players)

- The wire protocol between match hosts (`ggp-tiltyard`) and game players (`ggp-webplayer` and third-party GGP players) **must always comply with the official GGP specification**:
  - Standard message types: `INFO`, `PREVIEW` (when `previewClock > 0`), `START`, `PLAY` (`nil` on turn 1, prior joint moves thereafter), `STOP` (with final joint moves — including when a human plays the terminal move), and `ABORT`.
  - Use HTTP/1.1 (`Content-Type: text/acl`, `Accept: text/delim`, `Content-Length`, and **no** HTTP/2 `Upgrade: h2c` / `HTTP2-Settings` headers on plain `http://` bot connections).
  - Case-insensitive S-expression handling, proper GDL scrambling/unscrambling, and standard responses (`((name ...) (status available|busy))`, `ready`, `done`, legal move terms, `nil`).
  - Match hosts must remain resilient to misbehaving players (timeouts, illegal moves, connection errors): stick to clocks, record errors (`TO`, `IL`, `CE`), substitute a random legal move, and keep matches running instead of prematurely aborting.
- **Never** invent incompatible wire syntax or require proprietary headers/fields from GGP players.

## 3. `games.ggp.org` Read API Backwards Compatibility

- Older, unmodified versions of `ggp-base` (`CloudGameRepository` / `RemoteGameRepository`) must always be able to read games from `games.ggp.org`:
  - Support **both plain `http://` and `https://`** (`secure: optional` in `ggp-repository/app.yaml`, no HSTS header).
  - Preserve legacy endpoints and response shapes:
    - `GET /<repo>/games/` (and `/<repo>/games`) → JSON array of game keys
    - `GET /<repo>/games/metadata` → JSON map of game key → metadata
    - `GET /<repo>/games/<key>/` and `/<repo>/games/<key>/v<N>/` → metadata JSON (`version`, `rulesheet`, `stylesheet`, `description`, `gameName`, `roleNames`, `numRoles`, `user_interface`, ...)
    - `GET /<repo>/games/<key>/<file>` and `/<repo>/games/<key>/v<N>/<file>` with version fallback from `vN` down to `v0`
    - `GET /base/resources/*` static assets and directory listings
  - Match the incoming request scheme (`http://` vs `https://`) when injecting `&ROOT;` into `.xsl` stylesheets so older Java Swing renderers work over plain HTTP while browsers work over HTTPS.
  - Keep per-IP rate limits high enough that a cold `CloudGameRepository` full sync (~1,200 requests across all games) never hits HTTP `429`.

## 4. `matches.ggp.org` and `matchbox.ggp.org` Publish & Read Backwards Compatibility

- Older, unmodified versions of `ggp-base` (`MatchPublisher`, `Match`) must always be able to publish to and read from `matches.ggp.org` and its legacy alias `matchbox.ggp.org`:
  - Support **both plain `http://` and `https://`** (`secure: optional` in `ggp-spectator/app.yaml`, no HSTS header).
  - Preserve `POST /` accepting `AUTH` and `DATA` (both `application/x-www-form-urlencoded` body and query-string fallback, matching legacy servlet `getParameter()`), returning HTTP `200` `text/plain` with `<matchKey>\n`.
  - Preserve deterministic SHA-1 match key derivation, forward-only match updates (stale replays silently discarded with `200`), Atom/JSON feeds, and `GET /matches/<key>/`.
  - Always accept and verify **both** legacy `A0` (`SHA1WithRSA` from unmodified `ggp-base` hosts) and modern `A1` (`SHA256WithRSA` from Tiltyard) match signatures in `ggp-spectator` and `ggp-database`, as well as unsigned matches when no `matchHostPK` is declared.
  - Keep per-IP write/read rate limits high enough that active match hosts and tournament runners never hit HTTP `429`.

---

## Verification Checklist

Before merging or deploying changes across any `ggp-org` repo, run:

```bash
/home/antigravity/ggp-org/ggp-appengine/tools/ggp check
```

This runs:
1. `check-invariants.sh` — verifies published `.kif` SHA-256 immutability manifest and `secure: optional` in `app.yaml` files.
2. Recorded-interaction replay and GDL/GGP spec contract tests against unmodified `ggp-base` classes (`CloudGameRepository`, `MatchPublisher`, `SignableJSON`, `RequestBuilder`/`RequestFactory`, `GamePlayer`).
3. Secret scanning, UI copy audits, responsive checks, and all unit/integration tests.
