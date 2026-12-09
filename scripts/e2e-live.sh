#!/usr/bin/env bash
# Runs the app's own socket client and session calls (LiveGatewayTest) against the TEST Hermes, never the real one.
# Reads HERMES_TEST_URL / HERMES_TEST_USER / HERMES_TEST_PASSWORD from .local/hermes-test-creds.env.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
creds="${HERMES_TEST_CREDS:-$root/.local/hermes-test-creds.env}"
[[ -r "$creds" ]] || { echo "missing creds file: $creds" >&2; exit 2; }
set -a; . "$creds"; set +a
: "${HERMES_TEST_URL:?}" "${HERMES_TEST_USER:?}" "${HERMES_TEST_PASSWORD:?}"
case "$HERMES_TEST_URL" in
  http://hermes:*|http://hermes/*|http://hermes) echo "refusing to run against the real instance" >&2; exit 2;;
esac
cd "$root"
exec env ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}" ./gradlew --offline -q :app:testDebugUnitTest \
  --tests 'app.tsukaima.data.gateway.LiveGatewayTest' --rerun-tasks
