#!/bin/zsh
# ADB tests for every scenario of the control provider. Each check has an expectation and PASS/FAIL.
#
#   ./scripts/test-all.sh <SERIAL>               # asks for confirmation (type the serial)
#   TEST_PHONE=1 ./scripts/test-all.sh <SERIAL>  # no question (for automated runs)
#
# Needs: a phone prepared by provision.sh with the DEBUG build (the "hung engine" scenario uses
# the debug-hang, debug-slow-resolve and debug-corrupt-proxy commands, which release does not have); on the Mac: microsocks, python3, jq.
# The script brings up the rig itself: microsocks on :1080 and a mock rotation link on :8099
# (+ adb reverse). At the end it removes the rig (stop, kill, adb reverse --remove) and turns Wi-Fi back on.
#
# WARNING: the test wipes the saved proxy (remove), clears logcat, turns Wi-Fi off and turns
# airplane mode on for a few seconds. For a test phone only.
# It takes about 7 minutes. The log is test-results/test-all-<SERIAL>-<time>.log.
#
# Secrets. The rig password and the random token of the link are never printed: everything
# that is printed goes through redact().
set -uo pipefail

SERIAL="${1:?usage: test-all.sh <SERIAL>}"
ROOT="${0:A:h:h}"
PKG=io.github.michael2396.adbproxyvpn
URI_CTL="content://$PKG.ctl"
A=(adb -s "$SERIAL")

PW="p'a&s:s@"                                  # microsocks password (with ' & : @)
PW_ENC="p'a&s%3As%40"                          # the same, URL-encoded
PROXY_OK="socks5://farm:$PW_ENC@127.0.0.1:1080"
TOKEN="tok$(openssl rand -hex 8)"              # the "token" of the rotation link, new for every run

# Log of the run: everything shown on screen also goes to test-results/ (the folder is in .gitignore).
mkdir -p "$ROOT/test-results"
LOG="$ROOT/test-results/test-all-$SERIAL-$(date +%Y%m%d-%H%M%S).log"
exec > >(tee "$LOG") 2>&1

PASS=0; FAIL=0; FAILED=()
TMP=$(mktemp -d)
SOCKS_PID=""; MOCK_PID=""

# ---------- helpers ----------

# p'a&ss -> 'p'\''a&ss' : a string for the shell of the PHONE (as in set-proxy.sh)
sh_quote() {
  local sq="'" esc="'\\''"
  print -r -- "'${1//$sq/$esc}'"
}

# Replaces secrets with <secret>. Everything we print goes through it.
redact() {
  python3 -I -c 'import sys
s = sys.stdin.read()
for x in sys.argv[1:]:
    s = s.replace(x, "<secret>")
sys.stdout.write(s)' "$PW" "$PW_ENC" "$TOKEN"
}

# ctl <method> [arg] -> prints the JSON answer (or the raw output if it is not JSON).
# Without a second parameter --arg is not passed at all.
ctl() {
  local out
  if (( $# > 1 )); then
    out=$("${A[@]}" shell content call --uri "$URI_CTL" --method "$1" --arg "$(sh_quote "$2")" 2>&1)
  else
    out=$("${A[@]}" shell content call --uri "$URI_CTL" --method "$1" 2>&1)
  fi
  out=${out#Result: Bundle\[\{json=}
  print -r -- "${out%\}\]}"
}

pass() { PASS=$((PASS+1)); print -r -- "  PASS  $1"; }
fail() {
  FAIL=$((FAIL+1)); FAILED+=("$1")
  print -r -- "  FAIL  $1" ; print -r -- "        $2" | redact
}

# check <name> <json> <condition>...
#   key=value   - the field equals the value (true/false/null as in JSON)
#   key~text    - the field contains the text
#   key!~text   - the field does NOT contain the text
check() {
  local name="$1" json="$2"; shift 2
  local why
  why=$(python3 -I -c 'import json, sys
try:
    j = json.loads(sys.argv[1])
    if not isinstance(j, dict): raise ValueError
except Exception:
    print("the answer is not a JSON object: " + sys.argv[1][:300]); sys.exit()
def show(v):
    return "null" if v is None else (str(v).lower() if isinstance(v, bool) else str(v))
bad = []
for c in sys.argv[2:]:
    for op in ("!~", "~", "="):
        if op in c:
            k, want = c.split(op, 1); break
    else:
        bad.append("condition without an operator: " + c); continue
    got = show(j.get(k))
    ok = (got == want) if op == "=" else ((want in got) if op == "~" else (want not in got))
    if not ok:
        bad.append("%s: expected %s%s, got %s" % (k, op, want, got))
print("; ".join(bad))' "$json" "$@") || why="the check itself failed (python)"
  if [[ -z "$why" ]]; then pass "$name"; else fail "$name" "$why | answer: $json"; fi
}

# expect_true <name> <what was expected> <code: 0 = PASS>
expect_true() { if [[ "$3" == 0 ]]; then pass "$1"; else fail "$1" "expected: $2"; fi; }

# The IP that ORDINARY apps see (the shell uid is not excluded from the VPN): the path tun -> proxy.
# If the VPN is off, this is the direct IP. Empty means no network (kill switch or no network).
# nc -4: on a network with broken IPv6 (the Wi-Fi gave out only local fd.. addresses) toybox nc
# without -4 hung on the name lookup until the timeout, and with -4 it answered at once. Through
# the tun it is IPv4 anyway (tun2proxy's virtual DNS returns IPv4). This test does NOT cover the IPv6 path.
outside_ip() {
  "${A[@]}" shell '(printf "GET / HTTP/1.0\r\nHost: api.ipify.org\r\n\r\n"; sleep 3) | nc -4 -w 5 api.ipify.org 80 2>/dev/null | tail -1' \
    2>/dev/null | tr -d '\r\n' | grep -Eo '^[0-9a-fA-F.:]+$' || true
}

# The same, but by IP address (resolved on the Mac): no DNS. Needed for the kill switch: with a
# dead tunnel a request by name fails at DNS already and proves only "DNS does not leak"; this
# one proves that TCP does not go out directly either.
IPIFY_IP=$(python3 -I -c 'import socket; print(socket.gethostbyname("api.ipify.org"))' 2>/dev/null)
outside_ip_literal() {
  "${A[@]}" shell "(printf 'GET / HTTP/1.0\r\nHost: api.ipify.org\r\n\r\n'; sleep 3) | nc -4 -w 5 $IPIFY_IP 80 2>/dev/null | tail -1" \
    2>/dev/null | tr -d '\r\n' | grep -Eo '^[0-9a-fA-F.:]+$' || true
}

# IPv6: a "fingerprint" of the answer to an HTTP request sent to an IPv6 ADDRESS (no DNS): the
# first line, Location and the last line of the answer. Without the VPN this is the direct-path
# answer: the phone's IPv6 address from the service, or an operator page (for example a redirect
# at zero balance). If the fingerprint is THE SAME with the VPN on, the request went out directly,
# around the tunnel. Empty means no answer.
IPV6_ADDR=$(python3 -I -c 'import socket; print(socket.getaddrinfo("icanhazip.com", 80, socket.AF_INET6)[0][4][0])' 2>/dev/null)
outside_v6() {
  [[ -n "$IPV6_ADDR" ]] || return 0
  "${A[@]}" shell "(printf 'GET / HTTP/1.0\r\nHost: icanhazip.com\r\n\r\n'; sleep 3) | nc -6 -w 6 $IPV6_ADDR 80 2>/dev/null" \
    2>/dev/null | tr -d '\r' | awk 'NR==1{a=$0} /^Location:/{l=$0} NF{z=$0} END{if (a!="") print a "|" l "|" z}' | shasum | cut -c1-12 \
    | grep -v '^da39a3ee5e6b$' || true      # da39... is the hash of an empty string: there was no answer
}
v6_route_dev() { "${A[@]}" shell "ip -6 route get $IPV6_ADDR uid 2000 2>/dev/null | head -1" | tr -d '\r' | grep -oE 'dev [a-z_0-9]+' | cut -d' ' -f2; }

# tun_state -> yes | no | err. An adb failure is err, not "no tun0" (that would be a false PASS).
tun_state() {
  local out
  out=$("${A[@]}" shell ls /sys/class/net 2>/dev/null) || { print err; return; }
  [[ "$out" == *lo* ]] || { print err; return; }
  print -r -- "$out" | tr -d '\r' | grep -qx tun0 && print yes || print no
}
# expect_tun <yes|no> <name>
expect_tun() {
  local got; got=$(tun_state)
  [[ "$got" == "$1" ]]; expect_true "$2" "tun0: $1, got $got" $?
}
jf() { print -r -- "$1" | jq -r ".$2" 2>/dev/null; }

# wait_state <STATE> <seconds> -> the last JSON; waits until state has the wanted value
wait_state() {
  local want="$1" secs="$2" j t0=$SECONDS
  while :; do
    j=$(ctl status)
    [[ "$(jf "$j" state)" == "$want" ]] && break
    (( SECONDS - t0 >= secs )) && break
    sleep 2
  done
  print -r -- "$j"
}

# How many logcat lines (tag AdbProxyVpn) contain the text.
# The restart and "attempts used up" lines of the service, in order.
backoff_lines() { "${A[@]}" logcat -d -s AdbProxyVpn:V 2>/dev/null | grep -F -e "code=ENGINE_RESTARTING" -e "code=ENGINE_CRASHED" || true; }
log_count() { "${A[@]}" logcat -d -s AdbProxyVpn:V 2>/dev/null | grep -cF -- "$1" || true; }

wifi_on() { "${A[@]}" shell svc wifi enable >/dev/null 2>&1; }

CLEANED=0
LOG_BUF=""
cleanup() {
  (( CLEANED )) && return; CLEANED=1
  print -- "\n== Cleanup"
  "${A[@]}" shell cmd connectivity airplane-mode disable >/dev/null 2>&1
  wifi_on
  ctl stop >/dev/null 2>&1
  "${A[@]}" shell am force-stop "$PKG" >/dev/null 2>&1   # disarms an armed debug-hang
  [[ -n "$SOCKS_PID" ]] && kill "$SOCKS_PID" 2>/dev/null
  [[ -n "$MOCK_PID" ]] && kill "$MOCK_PID" 2>/dev/null
  # Only our own forwards: other adb reverse entries on this phone are left alone.
  "${A[@]}" reverse --remove tcp:1080 >/dev/null 2>&1
  "${A[@]}" reverse --remove tcp:8099 >/dev/null 2>&1
  # The service log of the whole run, next to the test log (shrinking the buffer wipes it).
  # The service masks the password and the token in its own lines; section 11 checks that.
  "${A[@]}" logcat -d -s AdbProxyVpn:V 2>/dev/null | redact > "${LOG%.log}.service.log"
  [[ -n "$LOG_BUF" ]] && "${A[@]}" logcat -G "$LOG_BUF" >/dev/null 2>&1
  rm -rf "$TMP"
}

section() { print -- "\n== $1"; }

# ---------- 0. rig ----------
section "0. Rig"
for t in microsocks python3 jq; do
  command -v $t >/dev/null || { print "$t is not installed on the Mac"; exit 2; }
done
"${A[@]}" get-state >/dev/null 2>&1 || { print "phone $SERIAL not found"; exit 2; }
"${A[@]}" shell pm path "$PKG" >/dev/null 2>&1 || { print "$PKG is not installed: scripts/provision.sh"; exit 2; }
[[ -n "$IPIFY_IP" ]] || { print "the Mac cannot resolve api.ipify.org: no internet?"; exit 2; }
# A guard against a run on a working phone. Up to this point nothing changes on the phone.
# 1) Debug build only (working phones should have the release build).
"${A[@]}" shell dumpsys package "$PKG" | grep -E 'pkgFlags|flags=' | grep -q DEBUGGABLE \
  || { print "the phone does not have a debug build of $PKG: the test is for a test phone only"; exit 2; }
# 2) Explicit consent: TEST_PHONE=1, or type the serial by hand.
if [[ "${TEST_PHONE:-}" != 1 ]]; then
  [[ -t 0 ]] || { print "the test wipes the proxy and changes the phone's network: run it with TEST_PHONE=1"; exit 2; }
  print -n "The test will wipe the proxy on $SERIAL, clear logcat, turn Wi-Fi off and turn airplane mode on.\nType the serial to confirm: " > /dev/tty
  read -r answer < /dev/tty
  [[ "$answer" == "$SERIAL" ]] || { print "cancelled"; exit 2; }
fi
lsof -nP -iTCP:1080 -sTCP:LISTEN >/dev/null 2>&1 && { print "port 1080 is busy: stop the old microsocks"; exit 2; }
lsof -nP -iTCP:8099 -sTCP:LISTEN >/dev/null 2>&1 && { print "port 8099 is busy"; exit 2; }
# The cleanup is armed only now: if the checks above fail, the phone is not touched.
trap cleanup EXIT
trap 'cleanup; exit 130' INT TERM
microsocks -i 127.0.0.1 -p 1080 -u farm -P "$PW" >/dev/null 2>&1 & SOCKS_PID=$!
python3 -I "$ROOT/scripts/mock-rotate-server.py" 2>"$TMP/mock.log" & MOCK_PID=$!
"${A[@]}" reverse tcp:1080 tcp:1080 >/dev/null
"${A[@]}" reverse tcp:8099 tcp:8099 >/dev/null
wifi_on
"${A[@]}" logcat -c
# The checks below count log lines and section 11 searches the whole log for secrets: with the
# default buffer (256 KiB on the test ZTE) the start of the run is rotated out before the end.
LOG_BUF=$("${A[@]}" logcat -g 2>/dev/null | sed -n '1s/.*ring buffer is \([0-9]*\) *\([KM]\).*/\1\2/p')
"${A[@]}" logcat -G 16M >/dev/null 2>&1 || print "WARN: could not enlarge the log buffer: log-based checks may see only the end of the run"
[[ -n "$LOG_BUF" ]] || print "WARN: could not read the log buffer size: it will stay at 16M after the test"
sleep 1
print "microsocks pid $SOCKS_PID, mock pid $MOCK_PID, adb reverse 1080/8099"

# ---------- 1. set: validation ----------
section "1. set: invalid URLs (nothing is saved)"
j=$(ctl remove); check "remove before the test -> STOPPED, no proxy" "$j" ok=true state=STOPPED proxy=null

bad_set() { # bad_set <name> <expected piece of the error text> [url]
  local name="$1" want="$2"; shift 2
  local j; j=$(ctl set "$@")
  check "set $name" "$j" ok=false code=INVALID_PROXY_URL "error~$want" proxy=null enabled=false
}
bad_set "ftp://"            "the scheme must be socks5:// or http://" 'ftp://u:p@1.2.3.4:1080'
bad_set "without a password" "a login and a password are required"    'socks5://u@1.2.3.4:1080'
# %ZZ is rejected by java.net.URI already (before our decoder), hence a different error text.
bad_set "%ZZ"               "not a URL"                               'socks5://u:p%ZZ@1.2.3.4:1080'
bad_set "%FF"               "not valid UTF-8"                         'socks5://u:%FF@1.2.3.4:1080'
bad_set "port 99999"        "outside 1..65535"                        'socks5://u:p@1.2.3.4:99999'
bad_set "path /x"           "unexpected path"                         'socks5://u:p@1.2.3.4:1080/x'
bad_set "IPv4 with a leading 0" "must not start with 0"               'socks5://u:p@010.0.0.1:1080'
bad_set "without --arg"     "empty string"
j=$(ctl no-such-command); check "unknown command" "$j" ok=false code=UNKNOWN_COMMAND "error~no-such-command"

# ---------- 2. set a valid URL, status, ip, tunnel ----------
section "2. set (password with ' and &), status, ip, IP through the tunnel"
j=$(ctl set "$PROXY_OK")
check "set a valid URL -> CONNECTED, password masked, no code" "$j" ok=true state=CONNECTED enabled=true code=null error=null \
  "proxy=socks5://farm:***@127.0.0.1:1080" "proxy!~$PW_ENC"
PROXY_IP=$(jf "$j" ip)
j=$(ctl status); check "status -> CONNECTED, ip is present" "$j" ok=true state=CONNECTED code=null state_code=null "ip~."
j=$(ctl ip);     check "ip -> ok, the IP through the proxy" "$j" ok=true state=CONNECTED code=null "ip=$PROXY_IP"
TIP=$(outside_ip)
[[ -n "$TIP" && "$TIP" == "$PROXY_IP" ]]
expect_true "IP through the tun (as ordinary apps see it) = IP of the proxy" "tunnel=$PROXY_IP, got '${TIP}'" $?

# ---------- 3. stop / start ----------
section "3. stop, ip with the VPN off, start"
j=$(ctl stop); check "stop -> STOPPED, enabled=false" "$j" ok=true state=STOPPED enabled=false code=null
sleep 1
expect_tun no "no tun0 after stop"
[[ -n "$(outside_ip)" ]]; expect_true "direct internet works after stop" "ipify answers" $?
j=$(ctl ip); check "ip with the VPN off (straight through the proxy)" "$j" ok=true state=STOPPED "ip=$PROXY_IP"
j=$(ctl start); check "start -> CONNECTED, enabled=true" "$j" ok=true state=CONNECTED enabled=true
j=$(ctl start); check "repeated start (already running) -> CONNECTED" "$j" ok=true state=CONNECTED
# A proxy given by name: the app resolves the name itself and gives the engine an IP address.
# On the rig the only name that leads to the proxy is localhost.
n0=$(log_count "the proxy host resolved in")
j=$(ctl set "socks5://farm:$PW_ENC@localhost:1080")
check "set with a host name -> CONNECTED, the name is shown as given" "$j" ok=true state=CONNECTED code=null \
  "proxy=socks5://farm:***@localhost:1080" "ip=$PROXY_IP"
(( $(log_count "the proxy host resolved in") > n0 )); expect_true "in the log: the app resolved the host name" "a new line" $?
[[ "$(outside_ip)" == "$PROXY_IP" ]]; expect_true "host name: the tunnel works" "IP through the tun = IP of the proxy" $?
# A slow lookup (debug-slow-resolve: 12 s, as a slow DNS on a mobile network does): stop and
# set must cancel it at once. Before the app resolved the name itself, the engine did it inside
# run(), could not be stopped meanwhile, and such a stop or set ended in ENGINE_HUNG.
j=$(ctl debug-slow-resolve)
if [[ "$(jf "$j" ok)" != true ]]; then
  fail "debug-slow-resolve is available" "a debug build is needed | answer: $j"
else
  ctl set "socks5://farm:$PW_ENC@localhost:1080" > /dev/null &
  SET_PID=$!
  sleep 3
  j=$(ctl status); check "slow lookup: CONNECTING, tun0 is already open" "$j" state=CONNECTING code=null state_code=null
  expect_tun yes "slow lookup: tun0 is open (kill switch)"
  t0=$(date +%s)
  j=$(ctl stop); check "stop during the lookup -> STOPPED, not ENGINE_HUNG" "$j" ok=true state=STOPPED code=null
  (( $(date +%s) - t0 <= 3 )); expect_true "stop during the lookup answers at once" "3 s at most, took $(( $(date +%s) - t0 )) s" $?
  wait $SET_PID
  sleep 1
  expect_tun no "no tun0 after that stop"
  ctl debug-slow-resolve > /dev/null
  ctl set "socks5://farm:$PW_ENC@localhost:1080" > /dev/null &
  SET_PID=$!
  sleep 3
  j=$(ctl set "$PROXY_OK"); check "set during the lookup -> CONNECTED with the new proxy" "$j" ok=true state=CONNECTED code=null \
    "proxy=socks5://farm:***@127.0.0.1:1080"
  wait $SET_PID
  [[ "$(outside_ip)" == "$PROXY_IP" ]]; expect_true "after that set the tunnel works" "IP through the tun = IP of the proxy" $?
  # Nobody interrupts the slow lookup: the app gives up after 8 s, and the next attempt
  # (1 s later, not slowed any more) brings the tunnel up. set waits for that.
  n0=$(log_count "the proxy host did not resolve (no answer in 8 s)")
  ctl debug-slow-resolve > /dev/null
  j=$(ctl set "socks5://farm:$PW_ENC@localhost:1080")
  check "lookup limit: set still ends in CONNECTED" "$j" ok=true state=CONNECTED code=null
  (( $(log_count "the proxy host did not resolve (no answer in 8 s)") > n0 )); expect_true "in the log: the lookup was given up after 8 s" "a new line" $?
fi
j=$(ctl set "$PROXY_OK"); check "set by IP address again -> CONNECTED" "$j" ok=true state=CONNECTED

# ---------- 4. rotate ----------
section "4. rotate"
j=$(ctl rotate);  check "rotate without a link" "$j" ok=false code=NO_ROTATE_URL
j=$(ctl rotate-url 'ftp://example.com/x'); check "rotate-url ftp://" "$j" ok=false code=INVALID_ROTATE_URL rotate_url=null
j=$(ctl rotate-mode sideways); check "rotate-mode with a wrong value" "$j" ok=false code=INVALID_ROTATE_MODE rotate_mode=direct
j=$(ctl rotate-mode direct); check "rotate-mode direct" "$j" ok=true rotate_mode=direct
j=$(ctl rotate-url "http://127.0.0.1:8099/fail?key=$TOKEN")
check "rotate-url saved, the answer shows a mask" "$j" ok=true "rotate_url~/***" "rotate_url!~$TOKEN"
j=$(ctl rotate)
check "rotate: 500 with the token in the body -> the token is cut out" "$j" ok=false code=ROTATE_HTTP_ERROR "error~HTTP 500" "error~***" "error!~$TOKEN"

j=$(ctl rotate-url "http://127.0.0.1:8099/rotate?key=$TOKEN")
print "  ... rotate with /rotate (200): waits up to 60 s; on the rig the IP does not change (same Mac)"
j=$(ctl rotate)
check "rotate: 200, same IP -> changed=false (expected on the rig)" "$j" ok=false changed=false \
  code=IP_UNCHANGED "old_ip=$PROXY_IP" "new_ip=$PROXY_IP"

# rotate-mode proxy: remove adb reverse 8099, so the mock cannot be reached directly from the
# phone; the only way to it is through the proxy (microsocks on the Mac sees 127.0.0.1:8099).
"${A[@]}" reverse --remove tcp:8099 >/dev/null
j=$(ctl rotate-url "http://127.0.0.1:8099/fail?key=$TOKEN")
j=$(ctl rotate-mode direct); j=$(ctl rotate)
check "rotate-mode direct without a direct path -> the link is unreachable" "$j" ok=false code=ROTATE_URL_UNREACHABLE
j=$(ctl rotate-mode proxy); check "rotate-mode proxy" "$j" ok=true rotate_mode=proxy
j=$(ctl rotate)
check "rotate-mode proxy: the request arrived through the proxy (HTTP 500), token cut out" "$j" ok=false code=ROTATE_HTTP_ERROR "error~HTTP 500" "error!~$TOKEN"
"${A[@]}" reverse tcp:8099 tcp:8099 >/dev/null
ctl rotate-mode direct >/dev/null

# ---------- 5. network change ----------
section "5. Network change (the proxy is reached over USB, so the VPN must return to CONNECTED)"
n0=$(log_count "rechecking the proxy")
"${A[@]}" shell svc wifi disable; sleep 8
wifi_on
j=$(wait_state CONNECTED 60); sleep 5; j=$(wait_state CONNECTED 30)
n1=$(log_count "rechecking the proxy")
(( n1 > n0 )); expect_true "Wi-Fi off/on: the service noticed the network change" "more 'rechecking the proxy' lines ($n0 -> $n1)" $?
check "Wi-Fi off/on -> CONNECTED" "$j" state=CONNECTED
[[ "$(outside_ip)" == "$PROXY_IP" ]]; expect_true "Wi-Fi off/on: the tunnel works" "IP through the tun = IP of the proxy" $?

"${A[@]}" shell cmd connectivity airplane-mode enable; sleep 8
"${A[@]}" shell cmd connectivity airplane-mode disable
j=$(wait_state CONNECTED 60); sleep 5; j=$(wait_state CONNECTED 30)
n2=$(log_count "rechecking the proxy")
(( n2 > n1 )); expect_true "airplane mode: the service noticed the network change" "more lines ($n1 -> $n2)" $?
check "airplane mode on/off -> CONNECTED" "$j" state=CONNECTED
[[ "$(outside_ip)" == "$PROXY_IP" ]]; expect_true "airplane mode: the tunnel works" "IP through the tun = IP of the proxy" $?

# ---------- 5b. IPv6 on the mobile network ----------
section "5b. IPv6 does not go around the tunnel (mobile network; SKIP if the operator has no IPv6)"
"${A[@]}" shell svc wifi disable; sleep 10
ctl stop >/dev/null
V6_DIRECT=$(outside_v6)
if [[ -z "$V6_DIRECT" ]]; then
  print "  SKIP  without the VPN nothing answers over IPv6 (no mobile network or no IPv6 in it): nothing to compare with"
  j=$(ctl start); check "start (after SKIP)" "$j" ok=true state=CONNECTED
else
  pass "control: without the VPN a request to an IPv6 address gets a direct answer (fingerprint $V6_DIRECT)"
  [[ "$(v6_route_dev)" != tun0 ]]; expect_true "control: without the VPN the IPv6 route is not tun0" "not tun0" $?
  j=$(ctl start); check "start on the mobile network -> CONNECTED" "$j" ok=true state=CONNECTED
  M=$(outside_v6)
  [[ "$M" != "$V6_DIRECT" ]]; expect_true "VPN on: no direct-path answer over IPv6" "a fingerprint other than $V6_DIRECT, got '${M:-<no answer>}'" $?
  [[ "$(v6_route_dev)" == tun0 ]]; expect_true "VPN on: the IPv6 route leads into tun0" "dev tun0" $?
  # Kill switch: the engine is down (a proxy host that does not exist).
  c0=$(log_count "code=ENGINE_RESTARTING")
  ctl set 'socks5://u:p@no-such-host.invalid:1080' > /dev/null &
  SET_PID=$!
  t0=$SECONDS
  while (( $(log_count "code=ENGINE_RESTARTING") <= c0 && SECONDS - t0 < 40 )); do sleep 1; done
  M=$(outside_v6)
  [[ -z "$M" ]]; expect_true "engine down: no answer at all over IPv6 (kill switch)" "empty, got '$M'" $?
  [[ "$(v6_route_dev)" == tun0 ]]; expect_true "engine down: the IPv6 route is still tun0" "dev tun0" $?
  wait $SET_PID
  # This set often lands in the middle of a slow lookup of the bad name (12-27 s on this
  # network while the VPN is up). It must cancel the lookup, not end in ENGINE_HUNG.
  j=$(ctl set "$PROXY_OK"); check "set the working proxy again -> CONNECTED" "$j" ok=true state=CONNECTED
fi
wifi_on; sleep 8
j=$(wait_state CONNECTED 40); check "Wi-Fi back on -> CONNECTED" "$j" state=CONNECTED

# ---------- 6. remove from CONNECTED ----------
section "6. remove from CONNECTED -> the phone has direct network again"
j=$(ctl remove)
check "remove -> STOPPED, proxy and link deleted, ip forgotten" "$j" ok=true state=STOPPED enabled=false proxy=null rotate_url=null ip=null code=null
sleep 1
expect_tun no "no tun0 after remove"
[[ -n "$(outside_ip)" ]]; expect_true "direct internet works after remove" "ipify answers" $?
j=$(ctl start); check "start after remove -> no proxy" "$j" ok=false code=NO_PROXY enabled=false
j=$(ctl ip); check "ip after remove -> no proxy" "$j" ok=false code=NO_PROXY

# ---------- 7. damaged ciphertext ----------
section "7. Damaged ciphertext"
j=$(ctl set "$PROXY_OK"); check "set (preparation)" "$j" ok=true state=CONNECTED
ctl stop >/dev/null
"${A[@]}" exec-out run-as "$PKG" cat shared_prefs/config.xml > "$TMP/config.xml"
# Change one character of the ciphertext (the part after ':' in proxy_enc): the GCM tag will not match.
python3 -I -c 'import re, sys
p = sys.argv[1]; s = open(p).read()
m = re.search(r"(<string name=\"proxy_enc\">[^:<]+:)([^<]+)(<)", s)
if not m: sys.exit("proxy_enc not found")
ct = m.group(2); i = len(ct) // 2
ct = ct[:i] + ("B" if ct[i] == "A" else "A") + ct[i+1:]
open(p, "w").write(s[:m.start(2)] + ct + s[m.end(2):])' "$TMP/config.xml"
"${A[@]}" shell "run-as $PKG sh -c 'cat > shared_prefs/config.xml'" < "$TMP/config.xml"
# SharedPreferences are cached in the memory of the process: without force-stop the app does not re-read the file.
"${A[@]}" shell am force-stop "$PKG"
j=$(ctl start); check "start with a damaged ciphertext (VPN off): refused, the VPN stays off" "$j" ok=false code=PROXY_CORRUPT "error~run set again" enabled=false
expect_tun no "a refused start opens no tun0 (the direct network is not blocked)"
j=$(ctl ip); check "ip with a damaged ciphertext" "$j" ok=false code=PROXY_CORRUPT
j=$(ctl status); check "status does not crash, the proxy is not shown" "$j" ok=true proxy=null
j=$(ctl remove); check "remove clears the damaged value" "$j" ok=true state=STOPPED

# ---------- 7b. the saved proxy becomes unusable while the VPN is on ----------
# debug-corrupt-proxy damages the saved proxy and restarts the engine: the same path as a
# restart of the service (reboot, low memory) with enabled=true and a config that cannot be
# read. The phone must NOT fall back to its direct network.
section "7b. Unusable saved proxy with the VPN on -> traffic stays blocked"
j=$(ctl set "$PROXY_OK"); check "set (preparation)" "$j" ok=true state=CONNECTED enabled=true
j=$(ctl debug-corrupt-proxy)
if [[ "$(jf "$j" ok)" != true ]]; then
  fail "debug-corrupt-proxy is available" "a debug build is needed | answer: $j"
else
  j=$(wait_state ERROR 20)
  check "state: ERROR, PROXY_CORRUPT, still enabled" "$j" ok=true code=null error=null state=ERROR state_code=PROXY_CORRUPT enabled=true "state_error~traffic is blocked"
  expect_tun yes "tun0 stays open (kill switch)"
  TIP=$(outside_ip_literal)
  [[ -z "$TIP" ]]; expect_true "a request by IP address does not get through (no direct network)" "empty, got '$TIP'" $?
  j=$(ctl start); check "start does not help and does not open the network" "$j" ok=false state=ERROR code=PROXY_CORRUPT enabled=true "error~traffic is blocked"
  expect_tun yes "tun0 is still open after start"
  j=$(ctl set "$PROXY_OK"); check "set repairs it -> CONNECTED" "$j" ok=true state=CONNECTED enabled=true
  through_proxy_ip=$(outside_ip)
  [[ -n "$through_proxy_ip" ]]; expect_true "after set the phone has network again" "an IP, got none" $?
  ctl debug-corrupt-proxy >/dev/null
  j=$(wait_state ERROR 20); check "damaged again -> ERROR, PROXY_CORRUPT" "$j" state=ERROR state_code=PROXY_CORRUPT enabled=true
  j=$(ctl stop); check "stop gives the direct network back" "$j" ok=true state=STOPPED enabled=false
  sleep 2
  expect_tun no "no tun0 after stop"
fi
j=$(ctl remove); check "remove (cleanup of the section)" "$j" ok=true state=STOPPED
# Positive control for section 8: without the VPN both requests WORK. Otherwise "empty" in the
# kill switch checks would mean nothing (no network, broken adb, a broken request).
[[ -n "$(outside_ip)" ]]; expect_true "control: without the VPN a request by name works" "ipify answers" $?
[[ -n "$(outside_ip_literal)" ]]; expect_true "control: without the VPN a request by IP address ($IPIFY_IP) works" "ipify answers" $?

# ---------- 8. backoff + kill switch ----------
section "8. Backoff (a host that does not exist) and kill switch"
c0=$(log_count "code=ENGINE_RESTARTING")
b0=$(backoff_lines | wc -l)
ctl set 'socks5://u:p@no-such-host.invalid:1080' > "$TMP/set-bad.json" &   # set waits up to 30 s
SET_PID=$!
# ENGINE_RESTARTING is visible in status only in the pause between attempts (while the next
# attempt is running, state_code=null; the lookup of the host name may take several seconds).
# So we poll status until we catch a pause (up to 40 s).
t0=$SECONDS; j=""
while (( SECONDS - t0 < 40 )); do
  j=$(ctl status)
  [[ "$(jf "$j" state_code)" == ENGINE_RESTARTING ]] && break
done
check "backoff in progress: status shows CONNECTING and ENGINE_RESTARTING" "$j" ok=true code=null state=CONNECTING state_code=ENGINE_RESTARTING "state_error~restart in" "state_error~/5"
cm=$(log_count "code=ENGINE_RESTARTING")
(( cm > c0 )); expect_true "backoff in progress: the log already has restarts" "more than $c0, got $cm" $?
expect_tun yes "tun0 is open during backoff (kill switch)"
TIP=$(outside_ip)
[[ -z "$TIP" ]]; expect_true "during backoff a request by name does not get through (DNS does not leak)" "empty, got '$TIP'" $?
TIP=$(outside_ip_literal)
[[ -z "$TIP" ]]; expect_true "during backoff a request by IP address does not get through (TCP does not leak)" "empty, got '$TIP'" $?
wait $SET_PID
j=$(<"$TMP/set-bad.json"); check "set to an unreachable host -> ok=false with a code" "$j" ok=false "code!~null" "error!~null"
j=$(wait_state ERROR 60)
check "after 5 attempts -> ERROR" "$j" state=ERROR state_code=ENGINE_CRASHED "state_error~5 restart attempts in a row failed"
# code and error belong to the command, state_code and state_error to the state.
j=$(ctl rotate-mode direct)
check "a command that succeeds in ERROR has no code of its own" "$j" ok=true code=null error=null state=ERROR state_code=ENGINE_CRASHED
# Restarts before the FIRST ENGINE_CRASHED of this section. A network change in ERROR starts a
# new series of 5 by design, so on a phone whose network flaps the total can be 10, 15, ...
n5=$(backoff_lines | tail -n +$((b0 + 1)) | awk '/code=ENGINE_CRASHED/ { print n + 0; f = 1; exit } { n++ } END { if (!f) print "no ENGINE_CRASHED" }')
[[ "$n5" == 5 ]]; expect_true "exactly 5 restart attempts before ERROR" "5, got $n5" $?
TIP=$(outside_ip)
[[ -z "$TIP" ]]; expect_true "in ERROR a request by name does not get through" "empty, got '$TIP'" $?
TIP=$(outside_ip_literal)
[[ -z "$TIP" ]]; expect_true "in ERROR a request by IP address does not get through" "empty, got '$TIP'" $?
j=$(ctl remove); check "remove from ERROR" "$j" ok=true state=STOPPED proxy=null code=null
sleep 1
expect_tun no "no tun0 after remove from ERROR"
[[ -n "$(outside_ip)" ]]; expect_true "direct internet works after remove from ERROR" "ipify answers" $?
[[ -n "$(outside_ip_literal)" ]]; expect_true "after remove from ERROR a request by IP address works too" "ipify answers" $?

# ---------- 9. hung engine (debug-hang) ----------
section "9. Hung engine (debug build)"
print "  -- 9a: remove must give the network back"
j=$(ctl set "$PROXY_OK"); check "set (preparation)" "$j" ok=true state=CONNECTED
j=$(ctl debug-hang)
if [[ "$(jf "$j" ok)" != true ]]; then
  fail "debug-hang is available" "a debug build is needed | answer: $j"
else
  pass "debug-hang is available"
  PID0=$("${A[@]}" shell pidof "$PKG" | tr -d '\r')
  r0=$("${A[@]}" logcat -d 2>/dev/null | grep -c "Scheduling restart of crashed service $PKG" || true)
  j=$(ctl remove)   # ~5 s: stopEngine waits for run(), which never returns
  check "remove with a hung engine -> STOPPED" "$j" ok=true state=STOPPED enabled=false
  sleep 3
  expect_tun no "no tun0 3 s after remove"
  [[ -n "$(outside_ip)" ]]; expect_true "direct internet works" "ipify answers" $?
  n=$(log_count "the engine hung with the tun open")
  (( n >= 1 )); expect_true "in the log: the process ends because of the hung engine" "the line is there" $?
  sleep 10
  PID1=$("${A[@]}" shell pidof "$PKG" | tr -d '\r')
  [[ -n "$PID0" && -z "$PID1" ]]
  expect_true "process $PID0 ended and Android did not restart it (10 s)" "pidof empty, got '$PID1'" $?
  svc=$("${A[@]}" shell dumpsys activity services "$PKG" | grep -c "ServiceRecord" || true)
  [[ "$svc" == 0 ]]; expect_true "the VPN service was not restarted" "0 ServiceRecord, got $svc" $?
  r1=$("${A[@]}" logcat -d 2>/dev/null | grep -c "Scheduling restart of crashed service $PKG" || true)
  [[ "$r1" == "$r0" ]]; expect_true "the system did not schedule a service restart" "no 'Scheduling restart'" $?
  expect_tun no "the VPN did not come back"
  j=$(ctl status); check "status in the new process: STOPPED, enabled=false" "$j" state=STOPPED enabled=false proxy=null

  # 9b. A hang while the VPN is ON (set restarts the engine, and it does not return):
  # the process is not killed, traffic is blocked, the way out is stop. Then start brings the VPN up again.
  print "  -- 9b: a hang during a restart (enabled=true)"
  j=$(ctl set "$PROXY_OK"); check "set (preparation)" "$j" ok=true state=CONNECTED
  ctl debug-hang >/dev/null
  j=$(ctl set "$PROXY_OK")
  check "set with a hung engine -> ERROR with a hint, enabled=true" "$j" ok=false state=ERROR enabled=true code=ENGINE_HUNG "error~run stop, then start"
  expect_tun yes "tun0 stays open (kill switch)"
  TIP=$(outside_ip_literal)
  [[ -z "$TIP" ]]; expect_true "traffic is blocked and does not go around the proxy" "empty, got '$TIP'" $?
  j=$(ctl start); check "start in this state -> the same error" "$j" ok=false state=ERROR code=ENGINE_HUNG
  expect_tun yes "tun0 is still open after start"
  j=$(ctl stop); check "stop -> STOPPED" "$j" ok=true state=STOPPED enabled=false
  sleep 3
  expect_tun no "no tun0 3 s after stop"
  [[ -n "$(outside_ip_literal)" ]]; expect_true "direct internet works after stop" "ipify answers" $?
  j=$(ctl start); check "start in the new process -> CONNECTED" "$j" ok=true state=CONNECTED enabled=true
  [[ "$(outside_ip)" == "$PROXY_IP" ]]; expect_true "the tunnel works again" "IP through the tun = IP of the proxy" $?

  # 9c. A race: set right after remove, while the process is still exiting (1.5 s).
  # We expect a refusal that changes nothing; a retry 3 s later succeeds.
  print "  -- 9c: set inside the window where the process is exiting"
  ctl debug-hang >/dev/null
  j=$(ctl remove); check "remove with a hung engine" "$j" ok=true state=STOPPED
  j=$(ctl set "$PROXY_OK")
  if [[ "$(jf "$j" ok)" == true ]]; then
    # The 1.5 s window is already closed (adb was slower): set landed in the new process. Not an
    # error, but this run did not test the race.
    print "  SKIP  set missed the window where the process is exiting (answer: CONNECTED)"
    check "set after the window -> CONNECTED" "$j" state=CONNECTED enabled=true
  else
    check "set inside the window -> refused, nothing saved" "$j" ok=false enabled=false proxy=null code=PROCESS_EXITING
    sleep 3
    expect_tun no "no tun0"
    j=$(ctl status); check "after the process died: STOPPED, enabled=false, no proxy" "$j" state=STOPPED enabled=false proxy=null
    j=$(ctl set "$PROXY_OK"); check "set again 3 s later -> CONNECTED" "$j" ok=true state=CONNECTED enabled=true
  fi
  j=$(ctl remove); check "remove (cleanup of the section)" "$j" ok=true state=STOPPED
fi

# ---------- 10. foreign uid ----------
# A separate script (with its own log); here its verdict is one check. It prints no secrets.
section "10. Another app -> SecurityException (scripts/test-foreign-uid.sh)"
# The helper app is installed here first, with a limit of 30 s: Play Protect may open a dialog on
# the phone for an app it has not seen, and `adb install` then waits for as long as it is open.
# A FAIL with a hint is better than a run that hangs. This script changes no phone settings.
UID_APK="$ROOT/uidtest/build/outputs/apk/debug/uidtest-debug.apk"
"${A[@]}" install -r "$UID_APK" > "$TMP/uid-install.txt" 2>&1 &
UID_INST=$!
( sleep 30; kill $UID_INST 2>/dev/null ) >/dev/null 2>&1 &   # no stdout: a leftover sleep must not hold the pipe
UID_WATCH=$!
wait $UID_INST; uid_rc=$?
kill $UID_WATCH 2>/dev/null
uid_out=$(tr -d '\r' < "$TMP/uid-install.txt" | tail -3)
if (( uid_rc == 0 )) && [[ "$uid_out" == *Success* ]]; then
  expect_true "the helper app installs within 30 s" "Success" 0
  "$ROOT/scripts/test-foreign-uid.sh" "$SERIAL" | sed 's/^/    /'
  expect_true "a foreign uid is refused at every entry point" "test-foreign-uid.sh: all PASS" ${pipestatus[1]}
else
  expect_true "the helper app installs within 30 s" "Success, got exit $uid_rc: ${uid_out:-no output}" 1
  print "        Look at the phone: if Play Protect shows a dialog, answer it and run the test again."
  print "        To switch off the check of apps installed over adb (your decision, not made here):"
  print "          adb -s $SERIAL shell settings put global verifier_verify_adb_installs 0"
  expect_true "a foreign uid is refused at every entry point" "not run: the helper app is not installed" 1
  # A dialog answered after the limit can still install the app: do not leave it on the phone.
  "${A[@]}" uninstall io.github.michael2396.adbproxyvpn.uidtest >/dev/null 2>&1 </dev/null
fi

# ---------- 11. leaks in logcat ----------
section "11. logcat: password and token"
"${A[@]}" logcat -d -b all > "$TMP/logcat.txt" 2>/dev/null
for name in "password" "password (URL-encoded)" "token"; do
  case $name in
    "password") s="$PW" ;; "token") s="$TOKEN" ;; *) s="$PW_ENC" ;;
  esac
  n=$(grep -cF -- "$s" "$TMP/logcat.txt" || true)
  [[ "$n" == 0 ]]; expect_true "logcat: 0 matches for the $name" "0, got $n" $?
done
n=$(grep -cF -- "$TOKEN" "$TMP/mock.log" || true)
[[ "$n" == 0 ]]; expect_true "the mock server log has no token" "0, got $n" $?

# ---------- result ----------
print -- "\n== Result: PASS $PASS, FAIL $FAIL"
for f in "${FAILED[@]}"; do print -r -- "  FAIL: $f"; done
print -r -- "Log: $LOG"
(( FAIL == 0 ))
