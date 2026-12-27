#!/usr/bin/env bash
# Resolve VERSION_NAME + VERSION_CODE from a git tag ref or defaults.
# Usage:
#   source scripts/resolve-version.sh           # uses GITHUB_REF_NAME or gradle.properties
#   source scripts/resolve-version.sh v1.2.3
#   ./scripts/resolve-version.sh v1.2.3        # prints the resolved values
set -euo pipefail

input="${1:-${GITHUB_REF_NAME:-}}"
input="${input#refs/tags/}"

if [[ "$input" =~ ^v?([0-9]+)\.([0-9]+)\.([0-9]+)$ ]]; then
  VERSION_NAME="${input#v}"
  MAJOR="${BASH_REMATCH[1]}"
  MINOR="${BASH_REMATCH[2]}"
  PATCH="${BASH_REMATCH[3]}"
  VERSION_CODE=$((10#$MAJOR * 1000000 + 10#$MINOR * 1000 + 10#$PATCH))
  IS_RELEASE=true
else
  defaults="$(dirname "${BASH_SOURCE[0]}")/../gradle.properties"
  VERSION_NAME="${VERSION_NAME:-$(sed -n 's/^bandspin\.versionName=//p' "$defaults" | tr -d '\r')}"
  VERSION_CODE="${VERSION_CODE:-$(sed -n 's/^bandspin\.versionCode=//p' "$defaults" | tr -d '\r')}"
  : "${VERSION_NAME:?Missing bandspin.versionName}" "${VERSION_CODE:?Missing bandspin.versionCode}"
  IS_RELEASE=false
fi

export VERSION_NAME VERSION_CODE IS_RELEASE

if [[ "${BASH_SOURCE[0]}" == "${0}" ]]; then
  echo "VERSION_NAME=$VERSION_NAME"
  echo "VERSION_CODE=$VERSION_CODE"
  echo "IS_RELEASE=$IS_RELEASE"
fi
