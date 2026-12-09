#!/bin/zsh
# Test: the control provider content://io.github.michael2396.adbproxyvpn.ctl refuses a foreign app (not shell/root).
#
#   source env.sh && ./gradlew :uidtest:assembleDebug
#   ./scripts/test-foreign-uid.sh <SERIAL> [uidtest.apk]
#
# How it works:
#   1. Installs the test app io.github.michael2396.adbproxyvpn.uidtest (module uidtest/) - it has its own uid.
#   2. `am instrument -w` runs ForeignCaller in its process: it calls all entry points
#      of the provider (call with all commands, query/insert/update/delete/openFile, getType),
#      and returns the results as INSTRUMENTATION_RESULT: key=value lines.
#   3. We expect SecurityException everywhere except getType (it is not protected on purpose and returns null).
#   4. We compare status before and after: the foreign app's calls changed nothing.
#   5. Removes the test app.
set -uo pipefail

SERIAL="${1:?usage: test-foreign-uid.sh <SERIAL> [uidtest.apk]}"
ROOT="${0:A:h:h}"
APK="${2:-$ROOT/uidtest/build/outputs/apk/debug/uidtest-debug.apk}"
TPKG=io.github.michael2396.adbproxyvpn.uidtest
A=(adb -s "$SERIAL")

mkdir -p "$ROOT/test-results"
LOG="$ROOT/test-results/foreign-uid-$SERIAL-$(date +%Y%m%d-%H%M%S).log"
exec > >(tee "$LOG") 2>&1

[[ -f "$APK" ]] || { print "no $APK: source env.sh && ./gradlew :uidtest:assembleDebug"; exit 2; }

PASS=0; FAIL=0
ok()  { PASS=$((PASS+1)); print -r -- "  PASS  $1"; }
bad() { FAIL=$((FAIL+1)); print -r -- "  FAIL  $1"; [[ -n "${2:-}" ]] && print -r -- "        $2"; }

status() {
  "${A[@]}" shell content call --uri content://io.github.michael2396.adbproxyvpn.ctl --method status \
    | sed -e 's/^Result: Bundle\[{json=//' -e 's/}]$//' \
    | jq -c '{state, enabled, proxy, rotate_url, rotate_mode}'
}

print "== Foreign uid -> SecurityException ($SERIAL)"
before=$(status)
# Keep adb's output: the reason for a failed install is printed on stdout.
inst=$("${A[@]}" install -r "$APK" 2>&1) && [[ "$inst" == *Success* ]] || { print -r -- "could not install $APK: $inst"; exit 2; }
trap '"${A[@]}" uninstall '$TPKG' >/dev/null 2>&1' EXIT

out=$("${A[@]}" shell am instrument -w "$TPKG/.ForeignCaller" | tr -d '\r')
# INSTRUMENTATION_RESULT: call.status=SecurityException: uid 10234 is not allowed: only shell (2000) or root (0)
typeset -A R
while IFS= read -r line; do
  [[ "$line" == INSTRUMENTATION_RESULT:\ * ]] || continue
  kv=${line#INSTRUMENTATION_RESULT: }
  R[${kv%%=*}]=${kv#*=}
done <<< "$out"

uid=${R[uid]:-}
if [[ "$uid" == <-> ]] && (( uid % 100000 >= 10000 )); then
  ok "the test app runs under a normal uid $uid"
else
  bad "did not get the uid of the test app" "am instrument output: $out"
fi

for k in call.status call.set call.start call.stop call.remove call.ip call.rotate-url \
         call.rotate-mode call.rotate call.debug-hang call.no-such-method \
         query insert update delete openFile; do
  v=${R[$k]:-<no result>}
  if [[ "$v" == "SecurityException: uid $uid "* ]]; then
    ok "$k -> SecurityException"
  else
    bad "$k: expected SecurityException with uid $uid" "got: $v"
  fi
done
[[ "${R[getType]:-}" == "OK: null" ]] && ok "getType -> null (not protected on purpose, gives no data)" \
  || bad "getType: expected OK: null" "got: ${R[getType]:-<no result>}"

after=$(status)
[[ "$before" == "$after" ]] && ok "state and settings did not change: $after" \
  || bad "state changed" "before: $before | after: $after"

print "== Result: PASS $PASS, FAIL $FAIL   (log: $LOG)"
(( FAIL == 0 ))
