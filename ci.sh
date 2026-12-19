#!/usr/bin/env bash
# Everything CI runs. Run this before you finish a change (AGENTS.md).
set -euo pipefail
cd "$(dirname "$0")"

python3 scripts/check-docs.py

cargo fmt --all -- --check
cargo clippy --workspace --all-targets --locked -- -D warnings
cargo test --workspace --locked
cargo build --workspace --release --locked
./target/release/yi-cam --version >/dev/null

# Advisory database against Cargo.lock; warnings (e.g. unmaintained) do not
# fail, but vulnerabilities do.
if command -v cargo-audit >/dev/null 2>&1; then
    cargo audit
else
    echo "cargo-audit is not installed; skipping the advisory check (CI runs it)" >&2
fi

# The Android build invokes `cargo ndk` and `bindgen` itself. Skip it on a
# machine without the SDK rather than failing a host-only review.
if [ -n "${ANDROID_HOME:-}" ] || [ -f local.properties ]; then
    ./gradlew --no-daemon \
        :app:lintDebug :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
    tmp=$(mktemp -d)
    trap 'rm -rf "$tmp"' EXIT
    cargo run -q --locked -p bindgen -- bindings src:yi_cam_core "$tmp"
    diff -r "$tmp" app/build/generated/uniffi
else
    echo "ANDROID_HOME is not set; skipping the Android build" >&2
fi
