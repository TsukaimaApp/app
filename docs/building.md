# Building and signing

Build commands are in the [README](../README.md#build). This page covers the release key and the server-side smoke test.

## Release signing

`assembleRelease` signs with the release key when `.local/keystore.properties` exists (`storeFile`, relative to the
repo root, `storePassword`, `keyAlias`, `keyPassword`); the keystore itself lives next to it in `.local/` (here
`.local/tsukaima-release.jks`, PKCS12, `CN=Tsukaima, O=suchattai-labs`). Neither is ever committed: `.local/`,
`*.jks`, `*.keystore` and `keystore.properties` are git-ignored, so keep a backup of the keystore elsewhere (losing
it means no further updates over an installed build). Without the properties file (CI, a fresh clone) the build
logs a warning and signs with the debug keystore; CI's `tsukaima-release-debugsigned` artifact is that build.
Check a build with `apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk`.

Android refuses an update signed by a different key, so the first install of a release-key build over a
debug-signed one (any build before 0.5.1, or a CI artifact) needs an uninstall first (`adb uninstall
app.tsukaima`), which also clears the stored sign-in.

## Smoke test

Runs against a server (uses `.local/hermes-test-creds.env`; run against a test Hermes only):

```bash
scripts/e2e-smoke.sh
```
