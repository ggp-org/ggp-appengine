# Agent & Contributor Rules (`ggp-appengine`)

Read [`COMPATIBILITY.md`](./COMPATIBILITY.md) before changing HTTP clients, cryptographic signature verification, or shared tooling.

## Non-Negotiable Invariants
1. **Immutable published GDL**: Never modify any published `.kif` file under `ggp-repository/war/root/games/`. New rules require a new version directory (`vN+1/`) and updating `published-gdl-sha256.manifest`.
2. **GGP gaming protocol compliance**: `SsrfSafeHttpClient` and shared GGP helpers must stay compliant with the GGP specification — plain `http://` bot requests must use HTTP/1.1 (no `Upgrade: h2c` headers) and `Content-Type: text/acl`.
3. **`games.ggp.org` read API backwards compatibility**: Never break unmodified `ggp-base` (`CloudGameRepository`) over plain `http://` or `https://`, and never add HSTS to `SecurityHeaders.apiDefaults()`.
4. **`matches.ggp.org` / `matchbox.ggp.org` compatibility**: `MatchSignatures` must always verify both legacy `A0` (`SHA1WithRSA`) and modern `A1` (`SHA256WithRSA`) signatures.
5. **Never modify `ggp-org/ggp-base`**: Compatibility must be maintained on the server side against unmodified `ggp-base`.

Run `tools/ggp check` before committing or deploying.
