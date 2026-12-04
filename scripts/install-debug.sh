#!/usr/bin/env bash
set -euo pipefail
umask 077

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd -- "$SCRIPT_DIR/.." && pwd)"
OP_ACCOUNT="${OP_ACCOUNT:-my.1password.com}"

tmp_dir="$(mktemp -d)"
cleanup() {
  rm -rf -- "$tmp_dir"
}
trap cleanup EXIT INT TERM

op read --account "$OP_ACCOUNT" --force --out-file "$tmp_dir/release.jks" \
  "op://Android Signing/tts-reader Android Keystore/Keystore/tts-reader-release.jks"
chmod 600 "$tmp_dir/release.jks"
export OPENCHAMBER_KEYSTORE_PATH="$tmp_dir/release.jks"

if [[ -z "${ANDROID_HOME:-}" && -d "$HOME/Library/Android/sdk" ]]; then
  export ANDROID_HOME="$HOME/Library/Android/sdk"
fi

gradle_args=()
has_java_home_arg=false
for arg in "$@"; do
  if [[ "$arg" == -Dorg.gradle.java.home=* || "$arg" == "-Dorg.gradle.java.home" ]]; then
    has_java_home_arg=true
    break
  fi
done

if [[ "$(uname -s)" == "Darwin" && "$has_java_home_arg" == false && -d "/Applications/Android Studio.app/Contents/jbr/Contents/Home" ]]; then
  gradle_args+=("-Dorg.gradle.java.home=/Applications/Android Studio.app/Contents/jbr/Contents/Home")
fi

if [[ "$#" -eq 0 ]]; then
  gradle_args+=("installDebug")
else
  gradle_args+=("$@")
fi

cd "$REPO_ROOT"
op run --account "$OP_ACCOUNT" --env-file="$REPO_ROOT/signing.env.op" -- \
  ./gradlew "${gradle_args[@]}" --console=plain
