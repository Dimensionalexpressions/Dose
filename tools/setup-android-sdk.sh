#!/usr/bin/env bash
# Installs a self-contained Android SDK outside the repo, into the directory $DOSE_SDK names
# (default: `.android-sdk` as a sibling of this repository). Committed copy; the copy the author runs
# is a symlink to this file.
#
# WHY THE ENV REDIRECTS MATTER: inside the agent sandbox, writes outside the workspace are denied.
# sdkmanager does NOT keep its download cache inside sdk_root -- it wants ~/.android/cache, and
# silently fails with "IO exception while downloading manifest" / NoSuchFileException when that
# write is denied. Redirecting HOME + ANDROID_USER_HOME next to the SDK is what makes the install
# work without widening the sandbox. On a normal machine with a writable $HOME none of this is
# needed, but it is harmless.
#
# What it does: downloads Google's command-line tools, accepts the licences, then installs the
# newest stable platform and newest non-prerelease build-tools it can see. As run on 2026-11-22
# that resolved to platforms;android-36; the app now compiles against android-37.x, which was
# installed later by hand with the same sdkmanager. Check the printed COMPILE_SDK against
# `compileSdk` in app/build.gradle.kts before trusting the result.
set -uo pipefail

SDK="${DOSE_SDK:-$(dirname "$(dirname "$(dirname "$(realpath "${BASH_SOURCE[0]}")")")")/.android-sdk}"
CT="$SDK/cmdline-tools"

mkdir -p "$SDK/home" "$SDK/.android-user/cache" "$SDK/gradle" "$SDK/tmp" "$CT"
export HOME="$SDK/home"
export ANDROID_USER_HOME="$SDK/.android-user"
export ANDROID_SDK_HOME="$SDK/home"
export GRADLE_USER_HOME="$SDK/gradle"
export TMPDIR="$SDK/tmp"

LOG() { printf '[%s] %s\n' "$(date +%H:%M:%S)" "$*"; }
SDKMAN="$CT/latest/bin/sdkmanager"

# ---- 1. install sdkmanager if missing (sort -V: build numbers are NOT lexicographically ordered)
if [ ! -x "$SDKMAN" ]; then
  URL="$(curl -fsSL --max-time 30 https://dl.google.com/android/repository/repository2-3.xml \
    | grep -oE 'commandlinetools-linux-[0-9]+_latest\.zip' | sort -V | tail -1)"
  [ -n "$URL" ] || URL="commandlinetools-linux-13114758_latest.zip"
  LOG "cmdline-tools zip: $URL"
  curl -fL --retry 3 --max-time 900 -o "$SDK/ct.zip" "https://dl.google.com/android/repository/$URL" || exit 1
  rm -rf "$SDK/tmpct"; mkdir -p "$SDK/tmpct"
  unzip -q "$SDK/ct.zip" -d "$SDK/tmpct" || exit 1
  mkdir -p "$CT/latest"
  cp -a "$SDK/tmpct/cmdline-tools/." "$CT/latest/"
  rm -rf "$SDK/tmpct" "$SDK/ct.zip"
fi
LOG "sdkmanager $($SDKMAN --sdk_root="$SDK" --version 2>/dev/null | tail -1)"

# ---- 2. discover newest STABLE (integer-API) platform + newest build-tools
timeout 180 "$SDKMAN" --sdk_root="$SDK" --list 2>/dev/null > "$SDK/tmp/list.txt"
API="$(sed 's/[[:space:]]*$//' "$SDK/tmp/list.txt" | grep -oE 'platforms;android-[0-9]+' | sed 's/.*android-//' \
      | sort -n | tail -1)"
BT="$(sed 's/[[:space:]]*$//' "$SDK/tmp/list.txt" | grep -oE 'build-tools;[0-9]+\.[0-9]+\.[0-9]+' | sed 's/build-tools;//' \
     | grep -vE 'rc|beta|preview' | sort -V | tail -1)"
[ -n "$API" ] || API=36
[ -n "$BT" ]  || BT=36.0.0
LOG "target platform=android-$API  build-tools=$BT"

# ---- 3. licences then install
yes 2>/dev/null | "$SDKMAN" --sdk_root="$SDK" --licenses >/dev/null 2>&1 || true
LOG "installing platform-tools, platforms;android-$API, build-tools;$BT"
"$SDKMAN" --sdk_root="$SDK" --install "platform-tools" "platforms;android-$API" "build-tools;$BT" 2>&1 \
  | sed 's/\r/\n/g' | grep -viE '^\s*$|^\s*[0-9]+%' | tail -15

# ---- 3b. what the app actually compiles against, so a fresh SDK is not silently too old
"$SDKMAN" --sdk_root="$SDK" --install "platforms;android-37" 2>&1 \
  | sed 's/\r/\n/g' | grep -viE '^\s*$|^\s*[0-9]+%' | tail -5 || LOG "android-37 not available yet"

# ---- 4. report
LOG "installed:"
"$SDKMAN" --sdk_root="$SDK" --list_installed 2>/dev/null | tail -12
du -sh "$SDK" 2>/dev/null
ls "$SDK/platforms" "$SDK/build-tools" 2>&1
echo "SDK_ROOT=$SDK"; echo "COMPILE_SDK=$API"; echo "BUILD_TOOLS=$BT"
