#!/bin/zsh
# Quick check of a working phone on the farm (~10 s). Does NOT change settings on the phone.
#
#   ./scripts/smoke.sh <SERIAL>
#   ./scripts/smoke.sh <SERIAL> -        # + proxy string from stdin: exact password check in logcat
#   PROXY_URL='socks5://...' ./scripts/smoke.sh <SERIAL>     # same through an environment variable
#
# Checks:
#   1. status: ok, CONNECTED, enabled=true.
#   2. ip: a fresh IP check through the proxy (changes only in-memory state - ip/check time,
#      does not touch the config).
#   3. IP through the tunnel (like normal apps: tun -> tun2proxy -> proxy) == IP from step 2.
#   4. logcat: no proxy strings with an open password (scheme://user:pass@, where pass is not ***)
#      in the app logs; if a proxy string is given - 0 matches of the password itself in the whole logcat.
#      The password is not sent to the phone: logcat is downloaded and searched on the Mac.
#
# Exit code: 0 - all PASS, 1 - there is FAIL. Log - test-results/smoke-<SERIAL>-<time>.log.
set -uo pipefail

SERIAL="${1:?usage: smoke.sh <SERIAL> [-]}"
ROOT="${0:A:h:h}"
A=(adb -s "$SERIAL")
URI_CTL="content://io.github.michael2396.adbproxyvpn.ctl"

URL="${PROXY_URL:-}"
[[ "${2:-}" == "-" ]] && IFS= read -r URL

mkdir -p "$ROOT/test-results"
LOG="$ROOT/test-results/smoke-$SERIAL-$(date +%Y%m%d-%H%M%S).log"
exec > >(tee "$LOG") 2>&1

PASS=0; FAIL=0
ok()  { PASS=$((PASS+1)); print -r -- "  PASS  $1"; }
bad() { FAIL=$((FAIL+1)); print -r -- "  FAIL  $1"; [[ -n "${2:-}" ]] && print -r -- "        $2"; }

ctl() {
  local out
  out=$("${A[@]}" shell content call --uri "$URI_CTL" --method "$1" 2>&1)
  out=${out#Result: Bundle\[\{json=}
  print -r -- "${out%\}\]}"
}
jf() { print -r -- "$1" | jq -r ".$2" 2>/dev/null; }

print "== smoke $SERIAL $(date '+%F %T')"

# 1. status
j=$(ctl status)
if [[ "$(jf "$j" ok)" == true && "$(jf "$j" state)" == CONNECTED && "$(jf "$j" enabled)" == true ]]; then
  ok "status: CONNECTED, enabled=true"
else
  bad "status: expected ok=true, CONNECTED, enabled=true" "reply: $j"
fi

# 2. ip through the proxy
j=$(ctl ip)
PIP=$(jf "$j" ip)
if [[ "$(jf "$j" ok)" == true && "$PIP" != null && -n "$PIP" ]]; then
  ok "ip through the proxy: $PIP ($(jf "$j" ip_ms) ms)"
else
  bad "ip through the proxy: expected ok=true and an IP" "reply: $j"; PIP=""
fi

# 3. IP through the tunnel (no curl on the phone - HTTP by hand through toybox nc)
TIP=$("${A[@]}" shell '(printf "GET / HTTP/1.0\r\nHost: api.ipify.org\r\n\r\n"; sleep 3) | nc -4 -w 5 api.ipify.org 80 2>/dev/null | tail -1' \
  2>/dev/null | tr -d '\r\n' | grep -Eo '^[0-9a-fA-F.:]+$' || true)
if [[ -n "$TIP" && "$TIP" == "$PIP" ]]; then
  ok "IP through the tunnel = proxy IP"
else
  bad "IP through the tunnel: expected '$PIP', got '${TIP:-<no reply>}'"
fi

# 4. logcat
LC=$(mktemp); trap 'rm -f "$LC"' EXIT   # a copy of logcat only for the time of the check
"${A[@]}" logcat -d -b all > "$LC" 2>/dev/null
# App log lines (tags AdbProxyVpn, tun2proxy, AndroidRuntime) with an open password in the URL.
n=$(grep -E ' (AdbProxyVpn|tun2proxy|AndroidRuntime) *:' "$LC" \
    | grep -cE '(socks5|http)://[^/@[:space:]:]+:[^*@[:space:]][^@[:space:]]*@' || true)
(( n == 0 )) && ok "logcat: proxy strings with an open password - 0" || bad "logcat: proxy strings with an open password - $n"

if [[ -n "$URL" ]]; then
  # Password: between the first ':' after scheme:// and the last '@'; we search both the encoded and
  # the decoded one. The string goes to python through the environment, the grep patterns - through a file:
  # the process arguments (visible in `ps`) have no password.
  PATS=$(mktemp); trap 'rm -f "$LC" "$PATS"' EXIT
  SMOKE_URL="$URL" python3 -I -c 'import os, urllib.parse as u
s = os.environ["SMOKE_URL"].strip()
info = s.split("://", 1)[-1].rsplit("@", 1)[0]
p = info.split(":", 1)[1] if ":" in info else ""
for x in sorted({p, u.unquote(p)}):
    if len(x) >= 4: print(x)' > "$PATS"
  if [[ ! -s "$PATS" ]]; then
    bad "logcat: could not extract the password from the proxy string (or it is shorter than 4 characters)"
  else
    n=$(grep -cF -f "$PATS" "$LC" || true)
    (( n == 0 )) && ok "logcat: lines with the password - 0" || bad "logcat: lines with the password - $n"
  fi
else
  print "  SKIP  logcat: exact password check (no proxy string given: PROXY_URL or '-')"
fi
unset URL

print "== Result: PASS $PASS, FAIL $FAIL   (log: $LOG)"
(( FAIL == 0 ))
