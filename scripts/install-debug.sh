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
has_version_code_arg=false
for arg in "$@"; do
  if [[ "$arg" == -Dorg.gradle.java.home=* || "$arg" == "-Dorg.gradle.java.home" ]]; then
    has_java_home_arg=true
  fi
  if [[ "$arg" == -PversionCode=* || "$arg" == "-PversionCode" ]]; then
    has_version_code_arg=true
  fi
done

if [[ -z "${OPENCHAMBER_VERSION_CODE:-}" && "$has_version_code_arg" == false ]]; then
  version_code=1
  version_name=""

  if short_sha="$(git -C "$REPO_ROOT" rev-parse --short HEAD 2>/dev/null)"; then
    base_tag="$(git -C "$REPO_ROOT" tag --merged HEAD --sort=-v:refname 2>/dev/null | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' | head -n 1 || true)"
    if [[ -n "$base_tag" ]]; then
      base_ver="${base_tag#v}"
      commits_since="$(git -C "$REPO_ROOT" rev-list --count "${base_tag}..HEAD" 2>/dev/null || echo 0)"
    else
      base_ver="0.0.0"
      commits_since="$(git -C "$REPO_ROOT" rev-list --count HEAD 2>/dev/null || echo 0)"
    fi
    version_name="${base_ver}-dev.${commits_since}+${short_sha}-local"

    if [[ "$base_ver" =~ ^([0-9]+)\.([0-9]+)\.([0-9]+)$ ]]; then
      major="${BASH_REMATCH[1]}"
      minor="${BASH_REMATCH[2]}"
      patch="${BASH_REMATCH[3]}"
      offset=$(( 10#$commits_since > 999 ? 999 : 10#$commits_since ))
      version_code=$(( 10#$major * 10000000 + 10#$minor * 100000 + 10#$patch * 1000 + offset ))
      if (( version_code <= 0 )); then
        version_code=1
      fi
    fi
  fi

  adb_bin="$(command -v adb || true)"
  if [[ -z "$adb_bin" && -n "${ANDROID_HOME:-}" && -x "$ANDROID_HOME/platform-tools/adb" ]]; then
    adb_bin="$ANDROID_HOME/platform-tools/adb"
  fi
  if [[ -n "$adb_bin" ]]; then
    dumpsys_output=""
    if [[ -n "${ANDROID_SERIAL:-}" ]]; then
      dumpsys_output="$("$adb_bin" -s "$ANDROID_SERIAL" shell dumpsys package io.github.chenye.ttsreader 2>/dev/null || true)"
    elif [[ "$("$adb_bin" get-state 2>/dev/null || true)" == "device" ]]; then
      dumpsys_output="$("$adb_bin" shell dumpsys package io.github.chenye.ttsreader 2>/dev/null || true)"
    fi

    if [[ -n "$dumpsys_output" ]]; then
      installed_version_code=""
      while IFS= read -r line; do
        if [[ "$line" =~ versionCode=([0-9]+) ]]; then
          installed_version_code="${BASH_REMATCH[1]}"
          break
        fi
      done <<< "$dumpsys_output"

      if [[ -n "$installed_version_code" ]] && (( 10#$installed_version_code > 10#$version_code )); then
        version_code="$installed_version_code"
      fi
    fi
  fi

  export OPENCHAMBER_VERSION_CODE="$version_code"
  if [[ -z "${OPENCHAMBER_VERSION_NAME:-}" && -n "$version_name" ]]; then
    export OPENCHAMBER_VERSION_NAME="$version_name"
  fi
fi

is_working_java() {
  local candidate="$1"
  [[ -x "$candidate" ]] || return 1
  if [[ "$(uname -s)" == "Darwin" && "$candidate" == "/usr/bin/java" ]]; then
    /usr/libexec/java_home >/dev/null 2>&1
    return $?
  fi
  "$candidate" -version >/dev/null 2>&1
}

has_system_java=false
if [[ -n "${JAVA_HOME:-}" ]]; then
  java_home_bin="${JAVA_HOME%/}/bin/java"
  if is_working_java "$java_home_bin"; then
    has_system_java=true
    if [[ "$(uname -s)" == "Darwin" && "$java_home_bin" == "/usr/bin/java" ]]; then
      unset JAVA_HOME
    fi
  else
    unset JAVA_HOME
  fi
fi

if [[ "$has_system_java" == false ]]; then
  java_bin="$(command -v java 2>/dev/null || true)"
  if [[ -n "$java_bin" ]] && is_working_java "$java_bin"; then
    has_system_java=true
  fi
fi

if [[ "$(uname -s)" == "Darwin" && "$has_java_home_arg" == false && "$has_system_java" == false && -d "/Applications/Android Studio.app/Contents/jbr/Contents/Home" ]]; then
  export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
fi

if [[ "$#" -eq 0 ]]; then
  gradle_args+=("installDebug")
else
  gradle_args+=("$@")
fi

cd "$REPO_ROOT"
op run --account "$OP_ACCOUNT" --env-file="$REPO_ROOT/signing.env.op" -- \
  ./gradlew "${gradle_args[@]}" --console=plain
