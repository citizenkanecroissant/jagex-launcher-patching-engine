#!/usr/bin/env bash
# Prints the version, such as 3.5.1, of the production launcher that the tests on this PC used last. The release workflows run it
# after those tests, and put the version in the jar.
set -euo pipefail

id="$(tr -d '[:space:]' < "$HOME/.jagex-launcher-tests/production.txt")"
[[ "$id" =~ ^[0-9a-f]{64}$ ]] || { echo "::error::There is no tested production launcher." >&2; exit 1; }
version="$(curl -fsS --proto '=https' --retry 3 --max-time 30 \
  "https://jagex.akamaized.net/direct6/launcher-win-x86_64/metafile/$id/metafile.json" | jq -er .version | tr -d '\r')"
[[ "$version" =~ ^[0-9]+(\.[0-9]+)+$ ]] || { echo "::error::The launcher has no usable version." >&2; exit 1; }
echo "$version"
