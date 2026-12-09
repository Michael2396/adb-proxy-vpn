#!/bin/zsh
# Live check with a REAL proxy on one phone. It covers what the rig of test-all.sh cannot show:
# a proxy reached over the network and a rotation that really changes the IP; with --full also
# a reboot and the VPN being turned off in Settings.
#
#   ./scripts/live-check.sh [--full] <SERIAL> [apk]
#
# The proxy and the rotation link are secrets. The script asks for them (typed without echo),
# or reads them from a pipe, one per line (line 1: proxy, line 2: rotation link, may be missing):
#   { pass show farm/proxy | head -n1; pass show farm/rotate | head -n1; } | ./scripts/live-check.sh <SERIAL>
# It also accepts the environment variables PROXY_URL and ROTATE_URL; a variable that is set is
# not asked for (if only PROXY_URL is set, the first line of stdin is the rotation link). Do
# not type `PROXY_URL=... ./scripts/live-check.sh`: that line stays in the shell history. Use
#   read -rs PROXY_URL; PROXY_URL=$PROXY_URL ./scripts/live-check.sh <SERIAL>
# (the history then keeps only the name of the variable, and nothing else in that terminal
# inherits the secret).
# Secrets are never taken from arguments (they show in `ps`) or from files in the repo.
# Inside the script they are not passed in the arguments or the environment of any process on
# the Mac: they go to the phone through the stdin of `adb shell`. Answers of the app are
# printed only when a check fails, and then with the secrets replaced by <secret>.
#
# Optional: ROTATE_MODE=direct|proxy (how the phone opens the link; default: what is saved),
#           ROTATE_TRIES=3 (rotate is repeated while the IP is unchanged: providers have a cooldown),
#           LIVE_CHECK_YES=1 (with --full: do not ask for the serial as confirmation).
#
# The APK is the debug build by default (app/build/outputs/apk/debug/app-debug.apk). It is
# installed with `adb install -r`, which keeps the app's data. The script never uninstalls
# anything: if the phone has a build signed with another key, the install is refused and the
# script stops (see README, "Debug or release?").
#
# Steps, each with PASS/FAIL checks:
#   1 install   2 set   3 ip   4 rotate (waits for changed:true)   then: secrets in the phone's log
#   with --full:   5 reboot, status   6 pause: you turn the VPN off in Settings   7 status REVOKED
# Without --full the phone is not rebooted and the VPN is left ON with your proxy saved.
# After --full the VPN is off and the proxy stays saved. To wipe it: ... --method remove.
# Time: about 2 minutes, plus up to 1.5 minutes for every extra rotate try; --full adds about 3.
# On the Mac: adb, python3, jq.
set -uo pipefail
# A trace (zsh -x, or xtrace switched on in a startup file) would print the secrets.
unsetopt xtrace verbose

# A secret given through the environment must not be inherited by adb, python and the rest
# (the adb server, once started, would keep it for as long as it lives).
[[ -v PROXY_URL ]] && typeset +x PROXY_URL
[[ -v ROTATE_URL ]] && typeset +x ROTATE_URL

USAGE="usage: live-check.sh [--full] <SERIAL> [apk]   (the proxy and the rotation link: typed, piped, or PROXY_URL / ROTATE_URL)"
FULL=0; ARGS=()
for a in "$@"; do
  # A URL among the arguments is a secret in the wrong place: refuse without repeating it.
  [[ "$a" == *://* ]] && { print "a URL was given as an argument: secrets go through stdin or the environment, see the header"; exit 2; }
  case "$a" in
    --full) FULL=1 ;;
    -*) print -r -- "unknown option $a"; print -r -- "$USAGE"; exit 2 ;;
    *) ARGS+=("$a") ;;
  esac
done
(( ${#ARGS[@]} >= 1 && ${#ARGS[@]} <= 2 )) || { print -r -- "$USAGE"; exit 2; }
SERIAL="${ARGS[1]}"
ROOT="${0:A:h:h}"
APK="${ARGS[2]:-$ROOT/app/build/outputs/apk/debug/app-debug.apk}"
PKG=io.github.michael2396.adbproxyvpn
URI_CTL="content://$PKG.ctl"
A=(adb -s "$SERIAL")
ROTATE_TRIES="${ROTATE_TRIES:-3}"
[[ "$ROTATE_TRIES" == <1-20> ]] || { print "ROTATE_TRIES must be a number from 1 to 20"; exit 2; }

for t in adb python3 jq; do
  command -v $t >/dev/null || { print "$t is not installed on the Mac"; exit 2; }
done
[[ -f "$APK" ]] || { print "no $APK: source env.sh && ./gradlew assembleDebug"; exit 2; }
# --full stops and waits for you at step 6: it needs a terminal.
if (( FULL )) && ! { : < /dev/tty } 2>/dev/null; then print "--full needs a terminal (it waits for you at step 6)"; exit 2; fi

# ---------- secrets: typed, piped or from the environment; never arguments ----------
read_secret() { # read_secret <prompt> -> the line on stdout
  local v=""
  if [[ -t 0 ]]; then
    print -n -- "$1" > /dev/tty
    IFS= read -rs v; print > /dev/tty
  else
    IFS= read -r v || true
  fi
  print -r -- "$v"
}
PROXY_URL="${PROXY_URL-$(read_secret 'Proxy URL (scheme://user:pass@host:port), not shown: ')}"
ROTATE_URL="${ROTATE_URL-$(read_secret 'Rotation link (empty = skip the rotate step), not shown: ')}"
[[ -n "$PROXY_URL" ]] || { print "no proxy URL: type it, pipe it in, or set PROXY_URL"; exit 2; }

# adb (but not ctl below) must not read the script's stdin: it would swallow typed or piped input.
adbq() { "${A[@]}" "$@" < /dev/null; }
[[ "$(adbq get-state 2>/dev/null)" == device ]] || { print "phone $SERIAL not found"; exit 2; }

# Everything that must never be printed or found in the phone's log: both strings, the
# password (as typed and URL-decoded), the path and query of the link.
SECRETS=("$PROXY_URL")
PW="${${PROXY_URL#*://}%@*}"; PW="${PW#*:}"
if [[ -n "$PW" && "$PW" != "$PROXY_URL" ]]; then
  PW_DEC=$(print -r -- "$PW" | python3 -I -c 'import sys, urllib.parse
sys.stdout.write(urllib.parse.unquote(sys.stdin.read().rstrip("\n")))')
  # A short password on its own matches pids and JSON words ("1234", "true"): a false FAIL in the
  # log search and a mangled answer after redaction. Such a password is searched for only in
  # the form it has inside a URL, ":password@"; a password of 8 characters or more also bare.
  for p in "$PW" "$PW_DEC"; do
    [[ -n "$p" ]] || continue
    SECRETS+=(":$p@")
    (( ${#p} >= 8 )) && SECRETS+=("$p")
  done
  (( ${#PW} < 8 || ${#PW_DEC} < 8 )) && print "note: the password is shorter than 8 characters: it is searched for only as ':password@'"
fi
if [[ -n "$ROTATE_URL" ]]; then
  SECRETS+=("$ROTATE_URL")
  rest="${ROTATE_URL#*://}"
  # Only a real path or query: the host alone is not a secret (the app shows it on purpose).
  [[ "$rest" == */?* ]] && SECRETS+=("${rest#*/}")
fi

# secret_tool redact       : stdin -> stdout with every secret replaced by <secret>
# secret_tool count <file> : how many of the secrets occur in the file
# The secrets reach python through file descriptor 3, not through its arguments.
secret_tool() {
  python3 -I -c 'import os, sys
secrets = [x for x in os.fdopen(3).read().split("\n") if len(x) >= 3]  # 3: ":p@", a 1-character password
secrets.sort(key=len, reverse=True)
if sys.argv[1] == "redact":
    s = sys.stdin.read()
    for x in secrets: s = s.replace(x, "<secret>")
    sys.stdout.write(s)
else:
    data = open(sys.argv[2], "rb").read()
    print(sum(1 for x in secrets if x.encode() in data))' "$@" 3< <(print -rl -- "${SECRETS[@]}")
}
redact() { secret_tool redact; }

# ---------- log: the same text as on the screen ----------
mkdir -p "$ROOT/test-results"
LOG="$ROOT/test-results/live-check-$SERIAL-$(date +%Y%m%d-%H%M%S).log"
exec > >(tee "$LOG") 2>&1
LC=$(mktemp)   # a copy of the phone's log for the secret search; private, removed at exit
trap 'rm -f "$LC"' EXIT
trap 'rm -f "$LC"; exit 130' INT TERM HUP

PASS=0; FAIL=0; SKIP=0; FAILED=()

sh_quote() { local sq="'" esc="'\\''"; print -r -- "'${1//$sq/$esc}'"; }

# ctl <method> [arg] -> the JSON answer. The command goes through the stdin of `adb shell`:
# a secret argument is then not in the argument list of any process on the Mac.
ctl() {
  local cmd="content call --uri $URI_CTL --method $1" out
  (( $# > 1 )) && cmd+=" --arg $(sh_quote "$2")"
  out=$(print -r -- "$cmd" | "${A[@]}" shell 2>&1 | tr -d '\r')
  out=${out#Result: Bundle\[\{json=}
  print -r -- "${out%\}\]}"
}
jf() { print -r -- "$1" | jq -r ".$2" 2>/dev/null; }

section() { print -- "\n== $1"; }
pass() { PASS=$((PASS+1)); print -r -- "  PASS  $1"; }
fail() {
  FAIL=$((FAIL+1)); FAILED+=("$1")
  print -r -- "  FAIL  $1"; print -r -- "        $2" | redact
}
skip() { SKIP=$((SKIP+1)); print -r -- "  SKIP  $1"; }
info() { print -r -- "        $1"; }   # fixed texts only: never an answer of the app
expect_true() { if [[ "$3" == 0 ]]; then pass "$1"; else fail "$1" "expected: $2"; fi; }

# check <name> <json> <condition>...   key=value | key~text | key!~text   (as in test-all.sh)
# The answer goes to python through stdin.
check() {
  local name="$1" json="$2"; shift 2
  local why
  why=$(print -r -- "$json" | python3 -I -c 'import json, sys
raw = sys.stdin.read()
try:
    j = json.loads(raw)
    if not isinstance(j, dict): raise ValueError
except Exception:
    # Not cut short: a cut could split a secret, and the rest of it would escape the redaction.
    print("the answer is not a JSON object: " + raw); sys.exit()
def show(v):
    return "null" if v is None else (str(v).lower() if isinstance(v, bool) else str(v))
bad = []
for c in sys.argv[1:]:
    for op in ("!~", "~", "="):
        if op in c:
            k, want = c.split(op, 1); break
    else:
        bad.append("condition without an operator: " + c); continue
    got = show(j.get(k))
    ok = (got == want) if op == "=" else ((want in got) if op == "~" else (want not in got))
    if not ok:
        bad.append("%s: expected %s%s, got %s" % (k, op, want, got))
print("; ".join(bad))' "$@") || why="the check itself failed (python)"
  if [[ -z "$why" ]]; then pass "$name"; else fail "$name" "$why | answer: $json"; fi
}

# The IP that ordinary apps see (the shell uid is not excluded from the VPN). Empty: no answer.
outside_ip() {
  adbq shell '(printf "GET / HTTP/1.0\r\nHost: api.ipify.org\r\n\r\n"; sleep 3) | nc -4 -w 8 api.ipify.org 80 2>/dev/null | tail -1' \
    2>/dev/null | tr -d '\r\n' | grep -Eo '^[0-9a-fA-F.:]+$' || true
}
tun_state() {
  local out
  out=$(adbq shell ls /sys/class/net 2>/dev/null) || { print err; return; }
  [[ "$out" == *lo* ]] || { print err; return; }
  print -r -- "$out" | tr -d '\r' | grep -qx tun0 && print yes || print no
}
expect_tun() { local got; got=$(tun_state); [[ "$got" == "$1" ]]; expect_true "$2" "tun0: $1, got $got" $?; }
# through_proxy <name>: ordinary apps get an answer, and not from the phone's own IP.
through_proxy() {
  local tip; tip=$(outside_ip)
  [[ -n "$DIRECT_IP" && -n "$tip" && "$tip" != "$DIRECT_IP" ]]
  expect_true "$1" "an answer from an IP other than the phone's own (the phone's own IP known: ${${DIRECT_IP:+yes}:-no}; answer: ${${tip:+yes}:-no})" $?
  LAST_TIP="$tip"
}
wait_state() { # wait_state <STATE> <seconds> -> the last JSON
  local want="$1" secs="$2" j t0=$SECONDS
  while :; do
    j=$(ctl status)
    [[ "$(jf "$j" state)" == "$want" ]] && break
    (( SECONDS - t0 >= secs )) && break
    sleep 3
  done
  print -r -- "$j"
}
ask() { # ask <prompt> -> the typed line (from the terminal, even when stdin is a pipe)
  local v=""
  sleep 0.3   # lets tee print what came before the prompt
  print -n -- "$1" > /dev/tty
  IFS= read -r v < /dev/tty
  print -r -- "$v"
}
# The password and the link must not be in the phone's log.
scan_log() { # scan_log <name>
  local n
  adbq logcat -d -b all > "$LC" 2>/dev/null
  n=$(secret_tool count "$LC")
  [[ -s "$LC" && "$n" == 0 ]]; expect_true "$1" "a readable log with 0 secrets, found ${n:-?}" $?
  : > "$LC"
}

summary() {
  print -- "\n== Result: PASS $PASS, FAIL $FAIL, SKIP $SKIP"
  for f in "${FAILED[@]}"; do print -r -- "  FAIL: $f"; done
  print -r -- "Log: $LOG"
}

# ---------- confirmation ----------
print "Live check on $SERIAL with $(basename "$APK")."
print "It installs the build (keeping the app's data), turns the VPN on with your proxy and"
print "changes the proxy's IP (if a rotation link is given)."
if (( FULL )); then
  print "--full: then it REBOOTS the phone and asks you to turn the VPN off in Settings."
  if [[ "${LIVE_CHECK_YES:-}" != 1 ]]; then
    [[ "$(ask 'Type the serial to confirm the reboot: ')" == "$SERIAL" ]] || { print "not confirmed"; exit 2; }
  fi
fi

# ---------- 1. install ----------
section "1. Install"
out=$(adbq install -r "$APK" 2>&1)
[[ "$out" == *Success* ]]; expect_true "the APK is installed (install -r, the data is kept)" "Success, got: ${out##*$'\n'}" $?
if [[ "$out" != *Success* ]]; then
  [[ "$out" == *INSTALL_FAILED_UPDATE_INCOMPATIBLE* ]] && \
    info "the phone has a build signed with another key; this script does not uninstall it (README, \"Debug or release?\")"
  summary; exit 1
fi

# The same setup as scripts/provision.sh: VPN consent, the notification, log levels.
adbq shell appops set "$PKG" ACTIVATE_VPN allow
adbq shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
for TAG in AdbProxyVpn tun2proxy; do
  adbq shell setprop "persist.log.tag.$TAG" V
  adbq shell setprop "log.tag.$TAG" V
done
j=$(ctl status); check "the provider answers" "$j" ok=true
# The test-command probe is sent only to a build the phone itself reports as not debuggable:
# on a debug build `debug-hang` would really arm a hang. If the flags cannot be read, no probe.
PKG_FLAGS=$(adbq shell dumpsys package "$PKG" 2>/dev/null | grep -m1 ' flags=\[' || true)
if [[ "$PKG_FLAGS" == *DEBUGGABLE* ]]; then
  info "the installed build is a DEBUG build"
elif [[ -n "$PKG_FLAGS" ]]; then
  info "the installed build is a RELEASE build (not debuggable)"
  j=$(ctl debug-hang); check "release: no test commands" "$j" ok=false code=UNKNOWN_COMMAND
else
  info "could not read the flags of the installed build: the test-command probe is skipped"
fi

# The phone's own IP, to compare with: the VPN must be off for this.
ctl stop >/dev/null; sleep 2
DIRECT_IP=$(outside_ip)
[[ -n "$DIRECT_IP" ]]; expect_true "the phone has internet without the VPN" "ipify answers" $?

# ---------- 2. set ----------
section "2. set"
j=$(ctl set "$PROXY_URL")
check "set -> CONNECTED, the password is masked" "$j" ok=true state=CONNECTED enabled=true code=null "proxy~:***@"
if [[ "$(jf "$j" state)" != CONNECTED ]]; then
  print "  The tunnel is not up: the other steps make no sense. The VPN is turned off."
  ctl stop >/dev/null; summary; exit 1
fi
expect_tun yes "tun0 is up"

# ---------- 3. ip ----------
section "3. ip"
j=$(ctl ip); check "ip -> ok, the exit IP of the proxy" "$j" ok=true state=CONNECTED code=null "ip!~null"
PROXY_IP=$(jf "$j" ip)
[[ -n "$DIRECT_IP" && -n "$PROXY_IP" && "$PROXY_IP" != null && "$PROXY_IP" != "$DIRECT_IP" ]]
expect_true "the exit IP is not the phone's own IP" "an IP other than the phone's own" $?
through_proxy "ordinary apps go out through the proxy, not directly"
# Not a check: a provider with a pool of exits may give every connection its own IP.
[[ "$LAST_TIP" == "$PROXY_IP" ]] && info "the IP through the tunnel equals the answer of ip" \
  || info "note: the IP through the tunnel differs from the answer of ip (normal for a pool of exit IPs)"

# ---------- 4. rotate ----------
section "4. rotate"
if [[ -z "$ROTATE_URL" ]]; then
  skip "no rotation link was given"
else
  j0=$(ctl rotate-url "$ROTATE_URL")
  check "rotate-url is saved, the link is masked" "$j0" ok=true "rotate_url~***"
  if [[ -n "${ROTATE_MODE:-}" ]]; then
    j=$(ctl rotate-mode "$ROTATE_MODE"); check "rotate-mode $ROTATE_MODE" "$j" ok=true "rotate_mode=$ROTATE_MODE"
  fi
  # If the link was not saved, a rotate would use whatever link the phone had before: no tries.
  n=0; [[ "$(jf "$j0" ok)" == true ]] || { n=$ROTATE_TRIES; j='{"ok":false,"error":"rotate was not run: the rotation link was not saved"}'; }
  while (( n < ROTATE_TRIES )); do
    n=$((n+1))
    print "  rotate, try $n of $ROTATE_TRIES (the command waits up to a minute for the new IP)..."
    j=$(ctl rotate)
    [[ "$(jf "$j" changed)" == true ]] && break
    # Only "the IP is still the same" is worth another try: the provider may have a cooldown.
    [[ "$(jf "$j" code)" == IP_UNCHANGED ]] || break
    (( n >= ROTATE_TRIES )) && break
    info "the IP did not change yet: the next try in 30 s"
    sleep 30
  done
  check "rotate -> changed:true" "$j" ok=true changed=true code=null
  OLD=$(jf "$j" old_ip); NEW=$(jf "$j" new_ip)
  [[ -n "$NEW" && "$NEW" != null && "$NEW" != "$OLD" ]]
  expect_true "the new exit IP differs from the old one" "new_ip other than old_ip" $?
  j=$(ctl status); check "after rotate the VPN is still CONNECTED" "$j" state=CONNECTED enabled=true
  through_proxy "after rotate ordinary apps still go out through the proxy"
fi

# Before a reboot: the log of set and rotate-url does not survive it.
section "Secrets in the phone's log"
scan_log "logcat has no password and no rotation link"

if (( FULL )); then

# ---------- 5. reboot ----------
section "5. Reboot: the VPN must come back by itself"
# boot_id changes at every boot: sys.boot_completed alone would still be 1 from the old boot
# if the phone is slow to shut down.
BOOT0=$(adbq shell cat /proc/sys/kernel/random/boot_id 2>/dev/null | tr -d '\r')
adbq reboot
print "  waiting for the phone (up to 4 minutes)..."
t0=$SECONDS; booted=1
while (( SECONDS - t0 < 240 )); do
  sleep 5
  b=$(adbq shell cat /proc/sys/kernel/random/boot_id 2>/dev/null | tr -d '\r')
  [[ -n "$b" && -n "$BOOT0" && "$b" != "$BOOT0" ]] || continue
  [[ "$(adbq shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]] && { booted=0; break; }
done
expect_true "the phone rebooted" "a new boot with sys.boot_completed=1 within 4 minutes" $booted
if (( booted != 0 )); then summary; exit 1; fi
print "  If the phone has a lock screen, unlock it now: Android starts apps only after the first unlock."
j=$(wait_state CONNECTED 180)
check "status after boot: CONNECTED, enabled" "$j" ok=true state=CONNECTED enabled=true code=null state_code=null "proxy~:***@"
expect_tun yes "tun0 is up after boot"
through_proxy "after boot ordinary apps go out through the proxy"

# ---------- 6-7. the VPN is turned off in Settings ----------
section "6. Your turn: turn the VPN off in Settings"
print "  On the phone: Settings -> Network & internet -> VPN -> ADB Proxy VPN -> Disconnect"
print "  (or \"Forget VPN\"). The names differ between firmwares."
ask "  Press Enter when it is off: " >/dev/null

section "7. status REVOKED"
j=$(wait_state REVOKED 20)
check "status -> REVOKED, enabled=false" "$j" ok=true state=REVOKED code=null state_code=VPN_REVOKED enabled=false
expect_tun no "no tun0"
TIP=$(outside_ip)
[[ -n "$TIP" ]]; expect_true "the phone has direct internet again" "ipify answers" $?
[[ "$TIP" == "$DIRECT_IP" ]] && info "the IP is the phone's own again" \
  || info "note: the direct IP differs from the one before the test (normal on a mobile network)"
scan_log "logcat since the reboot has no password and no rotation link"

fi

summary
if (( FULL )); then
  print "The VPN is off; the proxy stays saved on the phone (encrypted). To wipe it: --method remove."
else
  print "The VPN is left ON with your proxy. To turn it off: --method stop; to wipe the proxy: --method remove."
  print "Not run (use --full): reboot, VPN turned off in Settings."
fi
(( FAIL == 0 ))
