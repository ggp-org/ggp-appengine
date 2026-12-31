#!/usr/bin/env bash
set -euo pipefail

# Verifies GGP.org protocol, immutability, and backwards-compatibility invariants:
#   1. Published GDL rulesheets (*.kif) under ggp-repository/war/root/games/ are immutable.
#   2. games.ggp.org, matches.ggp.org (matchbox.ggp.org), and player.ggp.org keep
#      `secure: optional` in app.yaml so older ggp-base clients work over plain http://.
#   3. Shared SecurityHeaders.apiDefaults() never emits Strict-Transport-Security (HSTS).
#
# Usage:
#   check-invariants.sh                       # Check all sibling ggp-* repos under workspace root
#   check-invariants.sh --repo <path>         # Check a single repository directory (for per-repo CI)
#   check-invariants.sh --update-manifest <ggp-repository-dir>
#       Append newly added .kif files to published-gdl-sha256.manifest; refuses if any
#       existing published .kif was modified or deleted.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APPENGINE_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
WORKSPACE_ROOT="$(cd "${APPENGINE_DIR}/.." && pwd)"

MODE="check"
TARGET_DIR=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --repo)
      TARGET_DIR="$2"
      shift 2
      ;;
    --update-manifest)
      MODE="update-manifest"
      TARGET_DIR="$2"
      shift 2
      ;;
    *)
      echo "Unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

python3 - "$MODE" "$WORKSPACE_ROOT" "$TARGET_DIR" <<'PY'
import hashlib
import os
import re
import subprocess
import sys
from pathlib import Path

mode = sys.argv[1]
workspace_root = Path(sys.argv[2]).resolve()
target_arg = sys.argv[3]

MANIFEST_NAME = "published-gdl-sha256.manifest"
MANIFEST_HEADER = [
    "# SHA-256 manifest of immutable published GDL rulesheets under war/root/games/.",
    "# NEVER edit or delete an existing entry. To publish a new game or a new vN+1/",
    "# version, append its sorted SHA-256 line using: tools/check-invariants.sh --update-manifest",
]

def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()

def parse_manifest_lines(lines: list[str]) -> dict[str, str]:
    entries: dict[str, str] = {}
    for lineno, raw in enumerate(lines, 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split(None, 1)
        if len(parts) != 2 or not re.fullmatch(r"[0-9a-f]{64}", parts[0]):
            raise ValueError(f"Malformed manifest line {lineno}: {raw!r}")
        digest, rel = parts[0], parts[1].strip()
        if rel in entries:
            raise ValueError(f"Duplicate manifest entry for {rel}")
        entries[rel] = digest
    return entries

ZERO_SHA = "0" * 40

def load_git_baseline_manifest(repo_dir: Path, errors: list[str]) -> dict[str, str] | None:
    if not (repo_dir / ".git").exists():
        return None
    head_res = subprocess.run(
        ["git", "-C", str(repo_dir), "rev-parse", "HEAD"],
        capture_output=True,
        text=True,
    )
    head_sha = head_res.stdout.strip() if head_res.returncode == 0 else ""

    candidates: list[str] = []
    explicit = os.environ.get("GGP_INVARIANT_BASE_REF", "").strip()
    if explicit and explicit != ZERO_SHA:
        candidates.append(explicit)
    base_ref = os.environ.get("GITHUB_BASE_REF", "").strip()
    if base_ref:
        candidates.append(f"origin/{base_ref}")
    candidates.extend(["origin/master", "origin/main", "HEAD~1"])

    for ref in candidates:
        res_sha = subprocess.run(
            ["git", "-C", str(repo_dir), "rev-parse", "--verify", f"{ref}^{{commit}}"],
            capture_output=True,
            text=True,
        )
        if res_sha.returncode != 0:
            continue
        ref_sha = res_sha.stdout.strip()
        if ref_sha == head_sha:
            # Comparing a manifest against HEAD itself is a no-op; keep looking.
            continue
        res = subprocess.run(
            ["git", "-C", str(repo_dir), "show", f"{ref_sha}:{MANIFEST_NAME}"],
            capture_output=True,
            text=True,
        )
        if res.returncode == 0 and res.stdout.strip():
            return parse_manifest_lines(res.stdout.splitlines())

    if os.environ.get("CI", "").lower() == "true" and explicit != ZERO_SHA:
        errors.append(
            f"Could not resolve a non-HEAD git baseline for {MANIFEST_NAME} in CI "
            "(set GGP_INVARIANT_BASE_REF and use fetch-depth: 0)."
        )
    return None

def collect_current_kifs(repo_dir: Path) -> dict[str, str]:
    games_dir = repo_dir / "war" / "root" / "games"
    current: dict[str, str] = {}
    if not games_dir.is_dir():
        return current
    for path in sorted(games_dir.rglob("*.kif")):
        if path.is_file():
            rel = path.relative_to(repo_dir).as_posix()
            current[rel] = sha256_file(path)
    return current

def update_manifest(repo_dir: Path) -> int:
    manifest_path = repo_dir / MANIFEST_NAME
    existing = parse_manifest_lines(manifest_path.read_text(encoding="utf-8").splitlines()) if manifest_path.is_file() else {}
    current = collect_current_kifs(repo_dir)

    errors: list[str] = []
    for rel, old_hash in existing.items():
        if rel not in current:
            errors.append(f"Published GDL deleted: {rel}")
        elif current[rel] != old_hash:
            errors.append(f"Published GDL modified: {rel} (expected {old_hash}, got {current[rel]})")
    if errors:
        for e in errors:
            print(f"[FAIL] {e}", file=sys.stderr)
        print("Refusing to update manifest: published GDL rulesheets are immutable.", file=sys.stderr)
        return 1

    added = [rel for rel in sorted(current) if rel not in existing]
    lines = list(MANIFEST_HEADER)
    for rel in sorted(current):
        lines.append(f"{current[rel]}  {rel}")
    manifest_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"Updated {manifest_path}: {len(current)} total .kif files ({len(added)} newly added).")
    return 0

def check_repository_invariants(repo_dir: Path, errors: list[str]) -> None:
    manifest_path = repo_dir / MANIFEST_NAME
    if not manifest_path.is_file():
        errors.append(f"Missing immutable GDL manifest: {manifest_path}")
        return
    try:
        manifest = parse_manifest_lines(manifest_path.read_text(encoding="utf-8").splitlines())
    except ValueError as exc:
        errors.append(f"Invalid manifest {manifest_path}: {exc}")
        return

    current = collect_current_kifs(repo_dir)
    for rel, expected_hash in manifest.items():
        actual_hash = current.get(rel)
        if actual_hash is None:
            errors.append(f"Published GDL rulesheet was deleted: {rel}")
        elif actual_hash != expected_hash:
            errors.append(
                f"Published GDL rulesheet was modified: {rel} "
                f"(manifest={expected_hash[:12]}, actual={actual_hash[:12]}). "
                "Create a new vN+1/ version directory instead of editing published GDL."
            )

    untracked = sorted(rel for rel in current if rel not in manifest)
    if untracked:
        errors.append(
            f"Unregistered .kif file(s) not in {MANIFEST_NAME}: {', '.join(untracked[:5])}"
            + (f" (+{len(untracked) - 5} more)" if len(untracked) > 5 else "")
            + ". Run check-invariants.sh --update-manifest after verifying it is a new game or vN+1/ version."
        )

    baseline = load_git_baseline_manifest(repo_dir, errors)
    if baseline is not None:
        for rel, base_hash in baseline.items():
            if rel not in manifest:
                errors.append(f"Manifest entry for published GDL was removed vs git baseline: {rel}")
            elif manifest[rel] != base_hash:
                errors.append(
                    f"Manifest hash for published GDL was altered vs git baseline: {rel} "
                    f"(baseline={base_hash[:12]}, manifest={manifest[rel][:12]})"
                )

def check_app_yaml_secure_optional(repo_dir: Path, errors: list[str]) -> None:
    app_yaml = repo_dir / "app.yaml"
    if not app_yaml.is_file():
        return
    text = app_yaml.read_text(encoding="utf-8")
    if re.search(r"^\s*secure\s*:\s*always\b", text, re.MULTILINE):
        errors.append(
            f"{app_yaml}: `secure: always` breaks legacy plain-HTTP ggp-base clients; must be `secure: optional`."
        )
    if not re.search(r"^\s*secure\s*:\s*optional\b", text, re.MULTILINE):
        errors.append(
            f"{app_yaml}: missing `secure: optional` (required for plain-HTTP backwards compatibility with ggp-base)."
        )

SECURITY_HEADERS_REL = "src/main/java/org/ggp/cloud/web/SecurityHeaders.java"

def check_no_hsts_in_security_headers(appengine_dir: Path, errors: list[str]) -> None:
    sec_headers = appengine_dir / SECURITY_HEADERS_REL
    if not sec_headers.is_file():
        errors.append(f"{sec_headers}: missing SecurityHeaders.java (no-HSTS invariant check cannot be skipped).")
        return
    text = sec_headers.read_text(encoding="utf-8")
    if "Strict-Transport-Security" in text:
        errors.append(
            f"{sec_headers}: must not emit Strict-Transport-Security (HSTS) on legacy plain-HTTP GGP APIs."
        )

if mode == "update-manifest":
    sys.exit(update_manifest(Path(target_arg).resolve()))

errors: list[str] = []
checked: list[str] = []

if target_arg:
    repo_dir = Path(target_arg).resolve()
    name = repo_dir.name
    if (repo_dir / "war/root/games").is_dir() or name == "ggp-repository":
        check_repository_invariants(repo_dir, errors)
        check_app_yaml_secure_optional(repo_dir, errors)
        checked.append(f"{name}:gdl+http")
    if name in ("ggp-spectator", "ggp-webplayer"):
        check_app_yaml_secure_optional(repo_dir, errors)
        checked.append(f"{name}:http")
    if name == "ggp-appengine" or (repo_dir / SECURITY_HEADERS_REL).is_file():
        check_no_hsts_in_security_headers(repo_dir, errors)
        checked.append(f"{name}:no-hsts")
else:
    repo_dir = workspace_root / "ggp-repository"
    if repo_dir.is_dir():
        check_repository_invariants(repo_dir, errors)
        check_app_yaml_secure_optional(repo_dir, errors)
        checked.append("ggp-repository:gdl+http")
    for svc in ("ggp-spectator", "ggp-webplayer"):
        svc_dir = workspace_root / svc
        if svc_dir.is_dir():
            check_app_yaml_secure_optional(svc_dir, errors)
            checked.append(f"{svc}:http")
    ae_dir = workspace_root / "ggp-appengine"
    if ae_dir.is_dir():
        check_no_hsts_in_security_headers(ae_dir, errors)
        checked.append("ggp-appengine:no-hsts")

if errors:
    for err in errors:
        print(f"[INVARIANT VIOLATION] {err}", file=sys.stderr)
    sys.exit(1)

print(f"Invariants OK ({', '.join(checked) if checked else 'no matching targets'})")
PY
