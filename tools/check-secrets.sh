#!/usr/bin/env bash
set -euo pipefail

# Scans all GGP.org repositories for likely committed cryptographic secrets,
# private keys, Google API keys, or service account credentials.
# SECURITY: Prints ONLY file paths, line numbers, and rule names — NEVER secret values.

ROOT_DIR="${1:-/home/antigravity/ggp-org}"
FOUND=0

scan_pattern() {
  local label="$1"
  local pattern="$2"
  local matches
  matches="$(rg -n --no-heading --glob '!.git' --glob '!node_modules' --glob '!dist' --glob '!build' --glob '!check-secrets.sh' -e "$pattern" "$ROOT_DIR" 2>/dev/null | cut -d: -f1,2 || true)"
  if [ -n "$matches" ]; then
    echo "[$label]"
    echo "$matches" | sed 's/^/  /'
    FOUND=1
  fi
}

scan_pattern "PRIVATE_KEY_BLOCK" '-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----'
scan_pattern "GOOGLE_API_KEY" 'AIza[0-9A-Za-z_-]{35}'
scan_pattern "SERVICE_ACCOUNT_PRIVATE_KEY" '"private_key"[[:space:]]*:'
scan_pattern "AWS_ACCESS_KEY_ID" 'AKIA[0-9A-Z]{16}'
scan_pattern "GITHUB_TOKEN" '(ghp|gho|ghu|ghs|ghr)_[0-9A-Za-z]{36}'

if [ "$FOUND" -eq 0 ]; then
  echo "No secret patterns detected in $ROOT_DIR"
else
  echo "---"
  echo "Findings reported by path:line only (values suppressed)."
  exit 1
fi
