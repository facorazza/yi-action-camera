#!/usr/bin/env bash
# Sign a release APK offline, then emit its SHA-256 and (optionally) a detached
# PGP signature. The signing key never enters the repository: this runs on the
# machine that holds it, or in the release workflow with repository secrets.
#
# Usage: scripts/sign-release.sh <unsigned.apk> [out-dir]
#
# Env:
#   KEYSTORE, KEY_ALIAS, KEYSTORE_PASSWORD, KEY_PASSWORD  (required)
#   GPG_KEY_ID                                            (optional)
set -euo pipefail

apk=${1:?usage: sign-release.sh <unsigned.apk> [out-dir]}
out=${2:-dist}
mkdir -p "$out"

keystore=${KEYSTORE:?set KEYSTORE to the keystore path}
alias=${KEY_ALIAS:?set KEY_ALIAS}
: "${KEYSTORE_PASSWORD:?set KEYSTORE_PASSWORD}"
: "${KEY_PASSWORD:?set KEY_PASSWORD}"

find_apksigner() {
    if command -v apksigner >/dev/null 2>&1; then
        command -v apksigner
        return
    fi
    local sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
    [ -n "$sdk" ] || return 1
    # Highest build-tools version that has apksigner.
    find "$sdk/build-tools" -maxdepth 2 -name apksigner -type f | sort -V | tail -n 1
}

apksigner=$(find_apksigner || true)
if [ -z "$apksigner" ]; then
    echo "apksigner not found; set ANDROID_HOME or put it on PATH" >&2
    exit 1
fi

signed="$out/app-release.apk"
"$apksigner" sign \
    --ks "$keystore" \
    --ks-key-alias "$alias" \
    --ks-pass env:KEYSTORE_PASSWORD \
    --key-pass env:KEY_PASSWORD \
    --out "$signed" \
    "$apk"
"$apksigner" verify --print-certs "$signed"

(cd "$out" && sha256sum app-release.apk > app-release.apk.sha256)
echo "sha256: $(cut -d' ' -f1 "$out/app-release.apk.sha256")"

if [ -n "${GPG_KEY_ID:-}" ]; then
    gpg --local-user "$GPG_KEY_ID" --armor --detach-sign \
        --output "$out/app-release.apk.asc" "$signed"
    gpg --verify "$out/app-release.apk.asc" "$signed"
    echo "pgp: $out/app-release.apk.asc"
fi

echo "signed: $signed"
