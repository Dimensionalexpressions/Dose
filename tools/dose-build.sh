#!/usr/bin/env bash
# Build wrapper for the Dose app — committed copy, lives at <repo>/tools/dose-build.sh.
#
# The command the author runs is the one in the line above, from the directory that holds
# `medapp/` and `.android-sdk/`; the copy there is a symlink to this file, so the documented command
# and the committed script cannot drift.
#
# Why HOME is redirected: the agent file sandbox is workspace-write, so anything Gradle or the
# Android tooling tries to write under the real $HOME (~/.gradle, ~/.android) is denied -- and
# the Android tooling reports that as a confusing network/manifest error rather than a denial.
# Everything therefore lives under $SDK. Nothing here needs elevated access. Plain `./gradlew` is
# not used because the gradle wrapper jar is deliberately not committed; the gradle distribution
# under $SDK/dist is what builds this, and it is not tracked by git.
#
# Needs, none of which are in this repo: an Android SDK with platforms android-37.x and
# build-tools 36.0.0 (see tools/setup-android-sdk.sh), a Gradle 9.9.2 unpacked at
# $SDK/dist/gradle-9.9.2/, and a JDK 21 on PATH.
#
#   DOSE_SDK=/path/to/sdk  bash tools/dose-build.sh --no-daemon :app:assembleRelease
set -uo pipefail

REPO="$(dirname "$(dirname "$(realpath "${BASH_SOURCE[0]}")")")"
SDK="${DOSE_SDK:-${ANDROID_HOME:-$(dirname "$REPO")/.android-sdk}}"
[ -d "$SDK" ] || { echo "no Android SDK at $SDK -- set DOSE_SDK or ANDROID_HOME" >&2; exit 1; }

export HOME="$SDK/home"
export ANDROID_USER_HOME="$SDK/.android-user"
export GRADLE_USER_HOME="$SDK/gradle"
export TMPDIR="$SDK/tmp"
export ANDROID_HOME="$SDK"
export ANDROID_SDK_ROOT="$SDK"

if [ -z "${JAVA_HOME:-}" ]; then
  JAVA_BIN="$(readlink -f "$(command -v java)")"
  export JAVA_HOME="${JAVA_BIN%/bin/java}"
fi

GRADLE_BIN="$(ls -d "$SDK"/dist/gradle-*/bin/gradle 2>/dev/null | sort -V | tail -1)"
[ -x "$GRADLE_BIN" ] || { echo "no gradle distribution under $SDK/dist -- see README" >&2; exit 1; }

exec "$GRADLE_BIN" -p "$REPO" "$@"
