# Releasing

Pushing a `v<versionName>` tag builds the arm64 release APK, signs it with the
keystore held in repository secrets and publishes a GitHub release with the
APK and its SHA-256. `ci.yml` must be green on `main` before tagging.

## 1. Bump the version

- `app/build.gradle.kts`: `versionCode` and `versionName`.
- `Cargo.toml`: `[workspace.package] version`, kept equal to `versionName`.
- Run `./ci.sh` and confirm the Rust and Android jobs pass.

## 2. Signing key

The signing key is never committed. One-time setup:

```sh
keytool -genkeypair -v -keystore yi-action-camera-release.jks -alias yicam \
  -keyalg RSA -keysize 4096 -validity 10000
# Back the keystore up offline. Losing it means existing installs can never
# update: Android refuses an update signed with a different key.
gh secret set KEYSTORE_BASE64 < <(base64 -w0 yi-action-camera-release.jks)
gh secret set KEYSTORE_PASSWORD
gh secret set KEY_ALIAS --body yicam
gh secret set KEY_PASSWORD
```

`scripts/sign-release.sh` signs locally the same way the workflow does.

## 3. Publish

```sh
git tag -a v0.1.0 -m "v0.1.0"
git push origin v0.1.0
```

`.github/workflows/release.yml` verifies the tag matches both the Gradle
`versionName` and the Cargo workspace version, builds `:app:assembleRelease`,
checks the APK is arm64-only, signs it with `apksigner` and creates the GitHub
release with generated notes, `yi-action-camera-<version>.apk` and its
`.sha256`.
