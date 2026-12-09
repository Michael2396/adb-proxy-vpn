#!/bin/zsh
# Check: the release APK has no test hooks (debug-hang).
#
#   source env.sh && ./gradlew assembleRelease && ./scripts/check-release-no-hooks.sh [apk]
#
# How it works. DebugHooks.kt lives in two source sets: app/src/debug (the real hook)
# and app/src/release (a stub). Gradle compiles only one of them into the APK - by build type.
# We check the result itself - the bytecode (classes*.dex), not the sources:
#   1) the strings "debug-hang", "hangArmed" and any strings starting with "debug-" are not in the dex;
#   2) the class DebugHooks in the dex has no fields except INSTANCE (dexdump from build-tools).
# Both checks affect the exit code: 0 - no hooks, 1 - there are hooks.
set -euo pipefail
ROOT="${0:A:h:h}"
APK="${1:-$ROOT/app/build/outputs/apk/release/app-release-unsigned.apk}"
DEXDUMP=$(ls -d "${ANDROID_HOME:?source env.sh}"/build-tools/*/dexdump | tail -1)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
unzip -q -o "$APK" 'classes*.dex' -d "$T"

bad=0
# 1) Strings: names of known hooks and any commands like "debug-..." (for the future).
for s in debug-hang hangArmed debug-slow-resolve slowArmed debug-corrupt-proxy '^debug-'; do
  n=$(cat "$T"/classes*.dex | strings | grep -c -- "$s" || true)
  print "string '$s' in dex: $n"
  (( n == 0 )) || bad=1
done
# 2) The class DebugHooks in release is a stub: an object without own fields (only INSTANCE).
fields=()
for f in "$T"/classes*.dex; do
  "$DEXDUMP" "$f" > "$T/dump.txt"   # to a file: awk exits early, and a pipe would give SIGPIPE
  fields+=("${(@f)$(awk "/Class descriptor  : 'Lio\/github\/michael2396\/adbproxyvpn\/DebugHooks;'/{on=1} on&&/(Static|Instance) fields/{f=1} on&&/(Direct|Virtual) methods/{f=0} on&&f&&/name  /{print \$3} on&&/source_file_idx/{exit}" "$T/dump.txt")}")
done
fields=(${fields:#})
print "DebugHooks fields: ${fields[*]:-<class not found>}"
[[ "${fields[*]}" == "'INSTANCE'" ]] || bad=1
(( bad == 0 )) && print "OK: no hooks ($APK)" || { print "FAIL: the APK has a test hook"; exit 1; }
