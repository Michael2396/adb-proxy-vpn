#!/bin/zsh
# Быстрая проверка рабочего телефона на ферме (~10 с). Настройки на телефоне НЕ меняет.
#
#   ./scripts/smoke.sh <SERIAL>
#   ./scripts/smoke.sh <SERIAL> -        # + строку прокси со stdin: точная проверка пароля в logcat
#   PROXY_URL='socks5://...' ./scripts/smoke.sh <SERIAL>     # то же через переменную окружения
#
# Проверки:
#   1. status: ok, CONNECTED, enabled=true.
#   2. ip: свежая проверка IP через прокси (меняет только состояние в памяти — ip/время проверки,
#      конфиг не трогает).
#   3. IP через туннель (как у обычных приложений: tun -> tun2proxy -> прокси) == IP из шага 2.
#   4. logcat: нет строк прокси с открытым паролем (scheme://user:pass@, где pass не ***)
#      в логах приложения; если строка прокси дана — 0 совпадений самого пароля во всём logcat.
#      Пароль на телефон не отправляется: logcat скачивается и ищется на Mac.
#
# Код выхода: 0 — всё PASS, 1 — есть FAIL. Журнал — test-results/smoke-<SERIAL>-<время>.log.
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
  bad "status: ожидали ok=true, CONNECTED, enabled=true" "ответ: $j"
fi

# 2. ip через прокси
j=$(ctl ip)
PIP=$(jf "$j" ip)
if [[ "$(jf "$j" ok)" == true && "$PIP" != null && -n "$PIP" ]]; then
  ok "ip через прокси: $PIP ($(jf "$j" ip_ms) мс)"
else
  bad "ip через прокси: ожидали ok=true и IP" "ответ: $j"; PIP=""
fi

# 3. IP через туннель (curl на телефоне нет — HTTP руками через toybox nc)
TIP=$("${A[@]}" shell '(printf "GET / HTTP/1.0\r\nHost: api.ipify.org\r\n\r\n"; sleep 3) | nc -4 -w 5 api.ipify.org 80 2>/dev/null | tail -1' \
  2>/dev/null | tr -d '\r\n' | grep -Eo '^[0-9a-fA-F.:]+$' || true)
if [[ -n "$TIP" && "$TIP" == "$PIP" ]]; then
  ok "IP через туннель = IP прокси"
else
  bad "IP через туннель: ожидали '$PIP', получили '${TIP:-<нет ответа>}'"
fi

# 4. logcat
LC=$(mktemp); trap 'rm -f "$LC"' EXIT   # копия logcat только на время проверки
"${A[@]}" logcat -d -b all > "$LC" 2>/dev/null
# Строки логов приложения (теги AdbProxyVpn, tun2proxy, AndroidRuntime) с открытым паролем в URL.
n=$(grep -E ' (AdbProxyVpn|tun2proxy|AndroidRuntime) *:' "$LC" \
    | grep -cE '(socks5|http)://[^/@[:space:]:]+:[^*@[:space:]][^@[:space:]]*@' || true)
(( n == 0 )) && ok "logcat: строк прокси с открытым паролем — 0" || bad "logcat: строк прокси с открытым паролем — $n"

if [[ -n "$URL" ]]; then
  # Пароль: между первым ':' после scheme:// и последним '@'; ищем и закодированный, и
  # раскодированный. Строка идёт в python через окружение, шаблоны в grep — через файл:
  # в аргументах процессов (их видно в `ps`) пароля нет.
  PATS=$(mktemp); trap 'rm -f "$LC" "$PATS"' EXIT
  SMOKE_URL="$URL" python3 -I -c 'import os, urllib.parse as u
s = os.environ["SMOKE_URL"].strip()
info = s.split("://", 1)[-1].rsplit("@", 1)[0]
p = info.split(":", 1)[1] if ":" in info else ""
for x in sorted({p, u.unquote(p)}):
    if len(x) >= 4: print(x)' > "$PATS"
  if [[ ! -s "$PATS" ]]; then
    bad "logcat: пароль не удалось извлечь из строки прокси (или он короче 4 символов)"
  else
    n=$(grep -cF -f "$PATS" "$LC" || true)
    (( n == 0 )) && ok "logcat: строк с паролем — 0" || bad "logcat: строк с паролем — $n"
  fi
else
  print "  SKIP  logcat: точная проверка пароля (строка прокси не дана: PROXY_URL или '-')"
fi
unset URL

print "== Итог: PASS $PASS, FAIL $FAIL   (журнал: $LOG)"
(( FAIL == 0 ))
