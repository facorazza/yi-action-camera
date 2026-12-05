#!/usr/bin/env bash
# Everything CI runs. Run this before you finish a change (AGENTS.md).
set -euo pipefail
cd "$(dirname "$0")"

cargo fmt --all -- --check
cargo clippy --workspace --all-targets --locked -- -D warnings
cargo test --workspace --locked

# The Android build invokes `cargo ndk` and `bindgen` itself. Skip it on a
# machine without the SDK rather than failing a host-only review.
if [ -n "${ANDROID_HOME:-}" ] || [ -f local.properties ]; then
    ./gradlew --no-daemon :app:lintDebug :app:testDebugUnitTest :app:assembleDebug
else
    echo "ANDROID_HOME is not set; skipping the Android build" >&2
fi
