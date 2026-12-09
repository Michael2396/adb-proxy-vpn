#!/bin/zsh
# ADB-тесты всех сценариев пульта. У каждой проверки — ожидание и PASS/FAIL.
#
#   ./scripts/test-all.sh <SERIAL>               # спросит подтверждение (ввести serial)
#   TEST_PHONE=1 ./scripts/test-all.sh <SERIAL>  # без вопроса (для автоматического запуска)
#
# Нужно: телефон после provision.sh с DEBUG-сборкой (сценарий «зависший движок» использует
# команду debug-hang, которой в release нет); на Mac — microsocks, python3, jq.
# Скрипт сам поднимает стенд: microsocks :1080 и мок ссылки смены IP :8099 (+ adb reverse),
# а в конце убирает его (stop, kill, adb reverse --remove-all) и включает Wi-Fi обратно.
#
# ВНИМАНИЕ: тест стирает сохранённую прокси (remove), очищает logcat, выключает Wi-Fi и
# включает режим полёта на несколько секунд. Только для тестового телефона.
# Длительность — около 7 минут. Журнал — test-results/test-all-<SERIAL>-<время>.log.
#
# Секреты. Пароль стенда и случайный токен ссылки никогда не печатаются: всё, что
# выводится, проходит через redact().
set -uo pipefail

SERIAL="${1:?usage: test-all.sh <SERIAL>}"
ROOT="${0:A:h:h}"
PKG=io.github.michael2396.adbproxyvpn
URI_CTL="content://$PKG.ctl"
A=(adb -s "$SERIAL")

PW="p'a&s:s@"                                  # пароль microsocks (с ' & : @)
PW_ENC="p'a&s%3As%40"                          # он же в URL-кодировке
PROXY_OK="socks5://farm:$PW_ENC@127.0.0.1:1080"
TOKEN="tok$(openssl rand -hex 8)"              # «токен» ссылки смены IP, свой на каждый запуск

# Журнал прогона: всё, что видно на экране, ещё и в test-results/ (папка в .gitignore).
mkdir -p "$ROOT/test-results"
LOG="$ROOT/test-results/test-all-$SERIAL-$(date +%Y%m%d-%H%M%S).log"
exec > >(tee "$LOG") 2>&1

PASS=0; FAIL=0; FAILED=()
TMP=$(mktemp -d)
SOCKS_PID=""; MOCK_PID=""

# ---------- вспомогательные функции ----------

# p'a&ss -> 'p'\''a&ss' : строка для shell ТЕЛЕФОНА (как в set-proxy.sh)
sh_quote() {
  local sq="'" esc="'\\''"
  print -r -- "'${1//$sq/$esc}'"
}

# Заменяет секреты на <secret> — всё, что печатаем, проходит через неё.
redact() {
  python3 -I -c 'import sys
s = sys.stdin.read()
for x in sys.argv[1:]:
    s = s.replace(x, "<secret>")
sys.stdout.write(s)' "$PW" "$PW_ENC" "$TOKEN"
}

# ctl <method> [arg] -> печатает JSON ответа (или сырой вывод, если это не JSON).
# Без второго параметра --arg не передаётся вовсе.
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

# check <название> <json> <условие>...
#   key=value   — поле равно (true/false/null — как в JSON)
#   key~текст   — поле содержит текст
#   key!~текст  — поле НЕ содержит текст
check() {
  local name="$1" json="$2"; shift 2
  local why
  why=$(python3 -I -c 'import json, sys
try:
    j = json.loads(sys.argv[1])
    if not isinstance(j, dict): raise ValueError
except Exception:
    print("ответ не JSON-объект: " + sys.argv[1][:300]); sys.exit()
def show(v):
    return "null" if v is None else (str(v).lower() if isinstance(v, bool) else str(v))
bad = []
for c in sys.argv[2:]:
    for op in ("!~", "~", "="):
        if op in c:
            k, want = c.split(op, 1); break
    else:
        bad.append("условие без оператора: " + c); continue
    got = show(j.get(k))
    ok = (got == want) if op == "=" else ((want in got) if op == "~" else (want not in got))
    if not ok:
        bad.append("%s: ожидали %s%s, получили %s" % (k, op, want, got))
print("; ".join(bad))' "$json" "$@") || why="сама проверка упала (python)"
  if [[ -z "$why" ]]; then pass "$name"; else fail "$name" "$why | ответ: $json"; fi
}

# expect_true <название> <что ожидали> <код: 0 = PASS>
expect_true() { if [[ "$3" == 0 ]]; then pass "$1"; else fail "$1" "ожидали: $2"; fi; }

# IP, который видят ОБЫЧНЫЕ приложения (uid shell не исключён из VPN): путь tun -> прокси.
# Если VPN выключен — это прямой IP. Пусто — сети нет (kill switch или нет сети).
# nc -4: в сети со сломанным IPv6 (Wi-Fi раздавал только локальные fd..-адреса) toybox nc
# без -4 зависал на разрешении имени до таймаута, а с -4 отвечал сразу. Через tun и так идёт
# IPv4 (виртуальный DNS tun2proxy отдаёт IPv4). IPv6-путь этим тестом НЕ проверяется.
outside_ip() {
  "${A[@]}" shell '(printf "GET / HTTP/1.0\r\nHost: api.ipify.org\r\n\r\n"; sleep 3) | nc -4 -w 5 api.ipify.org 80 2>/dev/null | tail -1' \
    2>/dev/null | tr -d '\r\n' | grep -Eo '^[0-9a-fA-F.:]+$' || true
}

# То же, но по IP-адресу (его узнаём на Mac): без DNS. Нужно для kill switch: запрос по имени
# при мёртвом туннеле падает уже на DNS и доказывает только «DNS не утекает», а этот — что
# и TCP напрямую не уходит.
IPIFY_IP=$(python3 -I -c 'import socket; print(socket.gethostbyname("api.ipify.org"))' 2>/dev/null)
outside_ip_literal() {
  "${A[@]}" shell "(printf 'GET / HTTP/1.0\r\nHost: api.ipify.org\r\n\r\n'; sleep 3) | nc -4 -w 5 $IPIFY_IP 80 2>/dev/null | tail -1" \
    2>/dev/null | tr -d '\r\n' | grep -Eo '^[0-9a-fA-F.:]+$' || true
}

# IPv6: «отпечаток» ответа на HTTP-запрос по IPv6-АДРЕСУ (без DNS): первая строка, Location
# и последняя строка ответа. Без VPN это ответ прямого пути: IPv6-адрес телефона от сервиса
# или страница оператора (например, перенаправление при нулевом балансе). Если при включённом
# VPN отпечаток ТОТ ЖЕ — запрос ушёл напрямую, мимо туннеля. Пусто — ответа нет.
IPV6_ADDR=$(python3 -I -c 'import socket; print(socket.getaddrinfo("icanhazip.com", 80, socket.AF_INET6)[0][4][0])' 2>/dev/null)
outside_v6() {
  [[ -n "$IPV6_ADDR" ]] || return 0
  "${A[@]}" shell "(printf 'GET / HTTP/1.0\r\nHost: icanhazip.com\r\n\r\n'; sleep 3) | nc -6 -w 6 $IPV6_ADDR 80 2>/dev/null" \
    2>/dev/null | tr -d '\r' | awk 'NR==1{a=$0} /^Location:/{l=$0} NF{z=$0} END{if (a!="") print a "|" l "|" z}' | shasum | cut -c1-12 \
    | grep -v '^da39a3ee5e6b$' || true      # da39… — хеш пустой строки: ответа не было
}
v6_route_dev() { "${A[@]}" shell "ip -6 route get $IPV6_ADDR uid 2000 2>/dev/null | head -1" | tr -d '\r' | grep -oE 'dev [a-z_0-9]+' | cut -d' ' -f2; }

# tun_state -> yes | no | err. Сбой adb — это err, а не «tun0 нет» (иначе ложный PASS).
tun_state() {
  local out
  out=$("${A[@]}" shell ls /sys/class/net 2>/dev/null) || { print err; return; }
  [[ "$out" == *lo* ]] || { print err; return; }
  print -r -- "$out" | tr -d '\r' | grep -qx tun0 && print yes || print no
}
# expect_tun <yes|no> <название>
expect_tun() {
  local got; got=$(tun_state)
  [[ "$got" == "$1" ]]; expect_true "$2" "tun0: $1, получили $got" $?
}
jf() { print -r -- "$1" | jq -r ".$2" 2>/dev/null; }

# wait_state <STATE> <секунд> -> последний JSON; ждёт, пока state станет нужным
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

# Сколько строк logcat (тег AdbProxyVpn) содержат текст.
log_count() { "${A[@]}" logcat -d -s AdbProxyVpn:V 2>/dev/null | grep -cF -- "$1" || true; }

wifi_on() { "${A[@]}" shell svc wifi enable >/dev/null 2>&1; }

CLEANED=0
cleanup() {
  (( CLEANED )) && return; CLEANED=1
  print -- "\n== Уборка"
  "${A[@]}" shell cmd connectivity airplane-mode disable >/dev/null 2>&1
  wifi_on
  ctl stop >/dev/null 2>&1
  "${A[@]}" shell am force-stop "$PKG" >/dev/null 2>&1   # снимает взведённый debug-hang
  [[ -n "$SOCKS_PID" ]] && kill "$SOCKS_PID" 2>/dev/null
  [[ -n "$MOCK_PID" ]] && kill "$MOCK_PID" 2>/dev/null
  # Только свои пробросы: чужие adb reverse на этом телефоне не трогаем.
  "${A[@]}" reverse --remove tcp:1080 >/dev/null 2>&1
  "${A[@]}" reverse --remove tcp:8099 >/dev/null 2>&1
  rm -rf "$TMP"
}

section() { print -- "\n== $1"; }

# ---------- 0. стенд ----------
section "0. Стенд"
for t in microsocks python3 jq; do
  command -v $t >/dev/null || { print "нет $t на Mac"; exit 2; }
done
"${A[@]}" get-state >/dev/null 2>&1 || { print "телефон $SERIAL не найден"; exit 2; }
"${A[@]}" shell pm path "$PKG" >/dev/null 2>&1 || { print "$PKG не установлен: scripts/provision.sh"; exit 2; }
[[ -n "$IPIFY_IP" ]] || { print "Mac не разрешает api.ipify.org — нет интернета?"; exit 2; }
# Защита от запуска на рабочем телефоне. До этого места на телефоне ничего не меняется.
# 1) Только debug-сборка (на рабочих телефонах должна стоять release).
"${A[@]}" shell dumpsys package "$PKG" | grep -E 'pkgFlags|flags=' | grep -q DEBUGGABLE \
  || { print "на телефоне не debug-сборка $PKG: тест только для тестового телефона"; exit 2; }
# 2) Явное согласие: TEST_PHONE=1 или ввести serial руками.
if [[ "${TEST_PHONE:-}" != 1 ]]; then
  [[ -t 0 ]] || { print "тест стирает прокси и трогает сеть телефона: запустите с TEST_PHONE=1"; exit 2; }
  print -n "Тест сотрёт прокси на $SERIAL, очистит logcat, выключит Wi-Fi и включит режим полёта.\nВведите serial для подтверждения: " > /dev/tty
  read -r answer < /dev/tty
  [[ "$answer" == "$SERIAL" ]] || { print "отменено"; exit 2; }
fi
lsof -nP -iTCP:1080 -sTCP:LISTEN >/dev/null 2>&1 && { print "порт 1080 занят — остановите старый microsocks"; exit 2; }
lsof -nP -iTCP:8099 -sTCP:LISTEN >/dev/null 2>&1 && { print "порт 8099 занят"; exit 2; }
# Уборку включаем только теперь: если предыдущие проверки не прошли, телефон не трогаем.
trap cleanup EXIT
trap 'cleanup; exit 130' INT TERM
microsocks -i 127.0.0.1 -p 1080 -u farm -P "$PW" >/dev/null 2>&1 & SOCKS_PID=$!
python3 -I "$ROOT/scripts/mock-rotate-server.py" 2>"$TMP/mock.log" & MOCK_PID=$!
"${A[@]}" reverse tcp:1080 tcp:1080 >/dev/null
"${A[@]}" reverse tcp:8099 tcp:8099 >/dev/null
wifi_on
"${A[@]}" logcat -c
sleep 1
print "microsocks pid $SOCKS_PID, мок pid $MOCK_PID, adb reverse 1080/8099"

# ---------- 1. set: валидация ----------
section "1. set: невалидные строки (ничего не сохраняется)"
j=$(ctl remove); check "remove перед тестом -> STOPPED, прокси нет" "$j" ok=true state=STOPPED proxy=null

bad_set() { # bad_set <название> <ожидаемый кусок ошибки> [строка]
  local name="$1" want="$2"; shift 2
  local j; j=$(ctl set "$@")
  check "set $name" "$j" ok=false "error~$want" proxy=null enabled=false
}
bad_set "ftp://"            "схема должна быть socks5:// или http://" 'ftp://u:p@1.2.3.4:1080'
bad_set "без пароля"        "нужны логин и пароль"                    'socks5://u@1.2.3.4:1080'
# %ZZ отвергает уже java.net.URI (до нашего декодера) — отсюда другой текст ошибки.
bad_set "%ZZ"               "строка не является URL"                  'socks5://u:p%ZZ@1.2.3.4:1080'
bad_set "%FF"               "не валидный UTF-8"                       'socks5://u:%FF@1.2.3.4:1080'
bad_set "порт 99999"        "вне 1..65535"                            'socks5://u:p@1.2.3.4:99999'
bad_set "путь /x"           "лишний путь"                             'socks5://u:p@1.2.3.4:1080/x'
bad_set "без --arg"         "пустая строка"

# ---------- 2. set валидной, status, ip, туннель ----------
section "2. set (пароль с ' и &), status, ip, IP через туннель"
j=$(ctl set "$PROXY_OK")
check "set валидной -> CONNECTED, пароль замаскирован" "$j" ok=true state=CONNECTED enabled=true \
  "proxy=socks5://farm:***@127.0.0.1:1080" "proxy!~$PW_ENC"
PROXY_IP=$(jf "$j" ip)
j=$(ctl status); check "status -> CONNECTED, ip есть" "$j" ok=true state=CONNECTED "ip~."
j=$(ctl ip);     check "ip -> ok, ip через прокси" "$j" ok=true state=CONNECTED "ip=$PROXY_IP"
TIP=$(outside_ip)
[[ -n "$TIP" && "$TIP" == "$PROXY_IP" ]]
expect_true "IP через tun (как у обычных приложений) = IP прокси" "tunnel=$PROXY_IP, получили '${TIP}'" $?

# ---------- 3. stop / start ----------
section "3. stop, ip при выключенном VPN, start"
j=$(ctl stop); check "stop -> STOPPED, enabled=false" "$j" ok=true state=STOPPED enabled=false
sleep 1
expect_tun no "после stop tun0 нет"
[[ -n "$(outside_ip)" ]]; expect_true "после stop есть прямой интернет" "ipify отвечает" $?
j=$(ctl ip); check "ip при выключенном VPN (прямо через прокси)" "$j" ok=true state=STOPPED "ip=$PROXY_IP"
j=$(ctl start); check "start -> CONNECTED, enabled=true" "$j" ok=true state=CONNECTED enabled=true
j=$(ctl start); check "повторный start (уже работает) -> CONNECTED" "$j" ok=true state=CONNECTED

# ---------- 4. rotate ----------
section "4. rotate"
j=$(ctl rotate);  check "rotate без ссылки" "$j" ok=false "error=ссылка не задана"
j=$(ctl rotate-url 'ftp://example.com/x'); check "rotate-url ftp://" "$j" ok=false "error~невалидная ссылка"
j=$(ctl rotate-mode sideways); check "rotate-mode с неверным значением" "$j" ok=false "error~нужно --arg direct"
j=$(ctl rotate-mode direct); check "rotate-mode direct" "$j" ok=true rotate_mode=direct
j=$(ctl rotate-url "http://127.0.0.1:8099/fail?key=$TOKEN")
check "rotate-url сохранена, в ответе маска" "$j" ok=true "rotate_url~/***" "rotate_url!~$TOKEN"
j=$(ctl rotate)
check "rotate: ответ 500 с токеном в теле -> токен вырезан" "$j" ok=false "error~HTTP 500" "error~***" "error!~$TOKEN"

j=$(ctl rotate-url "http://127.0.0.1:8099/rotate?key=$TOKEN")
print "  ... rotate по /rotate (200): ждём до 60 с; на стенде IP не меняется (тот же Mac)"
j=$(ctl rotate)
check "rotate: 200, IP прежний -> changed=false (ожидаемо на стенде)" "$j" ok=false changed=false \
  "error=IP не сменился за 60 с" "old_ip=$PROXY_IP" "new_ip=$PROXY_IP"

# rotate-mode proxy: убираем adb reverse 8099 — напрямую с телефона мок недоступен,
# дойти до него можно только через прокси (microsocks на Mac видит 127.0.0.1:8099).
"${A[@]}" reverse --remove tcp:8099 >/dev/null
j=$(ctl rotate-url "http://127.0.0.1:8099/fail?key=$TOKEN")
j=$(ctl rotate-mode direct); j=$(ctl rotate)
check "rotate-mode direct без прямого пути -> ссылка недоступна" "$j" ok=false "error~ссылка смены IP недоступна"
j=$(ctl rotate-mode proxy); check "rotate-mode proxy" "$j" ok=true rotate_mode=proxy
j=$(ctl rotate)
check "rotate-mode proxy: запрос дошёл через прокси (HTTP 500), токен вырезан" "$j" ok=false "error~HTTP 500" "error!~$TOKEN"
"${A[@]}" reverse tcp:8099 tcp:8099 >/dev/null
ctl rotate-mode direct >/dev/null

# ---------- 5. смена сети ----------
section "5. Смена сети (прокси доступна через USB, поэтому VPN должен вернуться в CONNECTED)"
n0=$(log_count "перепроверим прокси")
"${A[@]}" shell svc wifi disable; sleep 8
wifi_on
j=$(wait_state CONNECTED 60); sleep 5; j=$(wait_state CONNECTED 30)
n1=$(log_count "перепроверим прокси")
(( n1 > n0 )); expect_true "Wi-Fi off/on: сервис заметил смену сети" "строк 'перепроверим прокси' стало больше ($n0 -> $n1)" $?
check "Wi-Fi off/on -> CONNECTED" "$j" state=CONNECTED
[[ "$(outside_ip)" == "$PROXY_IP" ]]; expect_true "Wi-Fi off/on: туннель работает" "IP через tun = IP прокси" $?

"${A[@]}" shell cmd connectivity airplane-mode enable; sleep 8
"${A[@]}" shell cmd connectivity airplane-mode disable
j=$(wait_state CONNECTED 60); sleep 5; j=$(wait_state CONNECTED 30)
n2=$(log_count "перепроверим прокси")
(( n2 > n1 )); expect_true "режим полёта: сервис заметил смену сети" "строк стало больше ($n1 -> $n2)" $?
check "режим полёта on/off -> CONNECTED" "$j" state=CONNECTED
[[ "$(outside_ip)" == "$PROXY_IP" ]]; expect_true "режим полёта: туннель работает" "IP через tun = IP прокси" $?

# ---------- 5б. IPv6 на мобильной сети ----------
section "5б. IPv6 не уходит мимо туннеля (мобильная сеть; без IPv6 у оператора — SKIP)"
"${A[@]}" shell svc wifi disable; sleep 10
ctl stop >/dev/null
V6_DIRECT=$(outside_v6)
if [[ -z "$V6_DIRECT" ]]; then
  print "  SKIP  без VPN по IPv6 никто не отвечает (нет мобильной сети или IPv6 в ней) — проверять нечем"
  j=$(ctl start); check "start (после SKIP)" "$j" ok=true state=CONNECTED
else
  pass "контроль: без VPN запрос по IPv6-адресу получает ответ напрямую (отпечаток $V6_DIRECT)"
  [[ "$(v6_route_dev)" != tun0 ]]; expect_true "контроль: без VPN IPv6-маршрут не в tun0" "не tun0" $?
  j=$(ctl start); check "start на мобильной сети -> CONNECTED" "$j" ok=true state=CONNECTED
  M=$(outside_v6)
  [[ "$M" != "$V6_DIRECT" ]]; expect_true "VPN включён: ответа прямого пути по IPv6 нет" "отпечаток не $V6_DIRECT, получили '${M:-<нет ответа>}'" $?
  [[ "$(v6_route_dev)" == tun0 ]]; expect_true "VPN включён: IPv6-маршрут ведёт в tun0" "dev tun0" $?
  # Kill switch: движок лежит (несуществующий хост прокси).
  c0=$(log_count "перезапуск через")
  ctl set 'socks5://u:p@no-such-host.invalid:1080' > /dev/null &
  SET_PID=$!
  t0=$SECONDS
  while (( $(log_count "перезапуск через") <= c0 && SECONDS - t0 < 40 )); do sleep 1; done
  M=$(outside_v6)
  [[ -z "$M" ]]; expect_true "движок лежит: по IPv6 нет никакого ответа (kill switch)" "пусто, получили '$M'" $?
  [[ "$(v6_route_dev)" == tun0 ]]; expect_true "движок лежит: IPv6-маршрут по-прежнему в tun0" "dev tun0" $?
  wait $SET_PID
  j=$(ctl set "$PROXY_OK"); check "set рабочей прокси обратно -> CONNECTED" "$j" ok=true state=CONNECTED
fi
wifi_on; sleep 8
j=$(wait_state CONNECTED 40); check "Wi-Fi включён обратно -> CONNECTED" "$j" state=CONNECTED

# ---------- 6. remove из CONNECTED ----------
section "6. remove из CONNECTED -> у телефона снова прямая сеть"
j=$(ctl remove)
check "remove -> STOPPED, прокси и ссылка стёрты, ip забыт" "$j" ok=true state=STOPPED enabled=false proxy=null rotate_url=null ip=null
sleep 1
expect_tun no "после remove tun0 нет"
[[ -n "$(outside_ip)" ]]; expect_true "после remove есть прямой интернет" "ipify отвечает" $?
j=$(ctl start); check "start после remove -> прокси не задана" "$j" ok=false "error~прокси не задана"

# ---------- 7. повреждённый шифротекст ----------
section "7. Повреждённый шифротекст"
j=$(ctl set "$PROXY_OK"); check "set (подготовка)" "$j" ok=true state=CONNECTED
ctl stop >/dev/null
"${A[@]}" exec-out run-as "$PKG" cat shared_prefs/config.xml > "$TMP/config.xml"
# Меняем один символ шифротекста (часть после ':' в proxy_enc): тег GCM не сойдётся.
python3 -I -c 'import re, sys
p = sys.argv[1]; s = open(p).read()
m = re.search(r"(<string name=\"proxy_enc\">[^:<]+:)([^<]+)(<)", s)
if not m: sys.exit("proxy_enc не найден")
ct = m.group(2); i = len(ct) // 2
ct = ct[:i] + ("B" if ct[i] == "A" else "A") + ct[i+1:]
open(p, "w").write(s[:m.start(2)] + ct + s[m.end(2):])' "$TMP/config.xml"
"${A[@]}" shell "run-as $PKG sh -c 'cat > shared_prefs/config.xml'" < "$TMP/config.xml"
# SharedPreferences кэшируются в памяти процесса: без force-stop приложение файл не перечитает.
"${A[@]}" shell am force-stop "$PKG"
j=$(ctl start); check "start с испорченным шифротекстом" "$j" ok=false "error=прокси повреждена, выполните set заново"
j=$(ctl status); check "status не падает, прокси не показывается" "$j" ok=true proxy=null
j=$(ctl remove); check "remove чистит испорченное" "$j" ok=true state=STOPPED
# Положительный контроль для раздела 8: без VPN оба запроса РАБОТАЮТ. Иначе «пусто» в
# проверках kill switch ничего бы не значило (нет сети, сломан adb, сломан сам запрос).
[[ -n "$(outside_ip)" ]]; expect_true "контроль: без VPN запрос по имени проходит" "ipify отвечает" $?
[[ -n "$(outside_ip_literal)" ]]; expect_true "контроль: без VPN запрос по IP-адресу ($IPIFY_IP) проходит" "ipify отвечает" $?

# ---------- 8. backoff + kill switch ----------
section "8. Backoff (несуществующий хост) и kill switch"
c0=$(log_count "перезапуск через")
ctl set 'socks5://u:p@no-such-host.invalid:1080' > "$TMP/set-bad.json" &   # set ждёт до 30 с
SET_PID=$!
# Текст «перезапуск через» виден в status только в паузе между попытками (пока очередной
# движок стартует, error=null; первый движок может несколько секунд ждать DNS).
# Поэтому опрашиваем status, пока не поймаем паузу (до 40 с).
t0=$SECONDS; j=""
while (( SECONDS - t0 < 40 )); do
  j=$(ctl status)
  [[ "$(jf "$j" error)" == *"перезапуск через"* ]] && break
done
check "идёт backoff: status показывает CONNECTING и «перезапуск через»" "$j" state=CONNECTING "error~перезапуск через" "error~/5"
cm=$(log_count "перезапуск через")
(( cm > c0 )); expect_true "идёт backoff: в логе уже есть перезапуски" "больше $c0, получили $cm" $?
expect_tun yes "во время backoff tun0 открыт (kill switch)"
TIP=$(outside_ip)
[[ -z "$TIP" ]]; expect_true "во время backoff запрос по имени не проходит (DNS не утекает)" "пусто, получили '$TIP'" $?
TIP=$(outside_ip_literal)
[[ -z "$TIP" ]]; expect_true "во время backoff запрос по IP-адресу не проходит (TCP не утекает)" "пусто, получили '$TIP'" $?
wait $SET_PID
j=$(<"$TMP/set-bad.json"); check "set на недоступный хост -> ok=false" "$j" ok=false
j=$(wait_state ERROR 60)
check "после 5 попыток -> ERROR" "$j" state=ERROR "error~падал 5 раз подряд"
c1=$(log_count "перезапуск через")
(( c1 - c0 == 5 )); expect_true "ровно 5 попыток перезапуска" "5, получили $((c1 - c0))" $?
TIP=$(outside_ip)
[[ -z "$TIP" ]]; expect_true "в ERROR запрос по имени не проходит" "пусто, получили '$TIP'" $?
TIP=$(outside_ip_literal)
[[ -z "$TIP" ]]; expect_true "в ERROR запрос по IP-адресу не проходит" "пусто, получили '$TIP'" $?
j=$(ctl remove); check "remove из ERROR" "$j" ok=true state=STOPPED proxy=null
sleep 1
expect_tun no "после remove из ERROR tun0 нет"
[[ -n "$(outside_ip)" ]]; expect_true "после remove из ERROR есть прямой интернет" "ipify отвечает" $?
[[ -n "$(outside_ip_literal)" ]]; expect_true "после remove из ERROR проходит и запрос по IP-адресу" "ipify отвечает" $?

# ---------- 9. зависший движок (debug-hang) ----------
section "9. Зависший движок (debug-сборка)"
print "  -- 9а: remove обязан вернуть сеть"
j=$(ctl set "$PROXY_OK"); check "set (подготовка)" "$j" ok=true state=CONNECTED
j=$(ctl debug-hang)
if [[ "$(jf "$j" ok)" != true ]]; then
  fail "debug-hang доступен" "нужна debug-сборка | ответ: $j"
else
  pass "debug-hang доступен"
  PID0=$("${A[@]}" shell pidof "$PKG" | tr -d '\r')
  r0=$("${A[@]}" logcat -d 2>/dev/null | grep -c "Scheduling restart of crashed service $PKG" || true)
  j=$(ctl remove)   # ~5 с: stopEngine ждёт run(), не дожидается
  check "remove при зависшем движке -> STOPPED" "$j" ok=true state=STOPPED enabled=false
  sleep 3
  expect_tun no "через 3 с после remove tun0 нет"
  [[ -n "$(outside_ip)" ]]; expect_true "есть прямой интернет" "ipify отвечает" $?
  n=$(log_count "движок завис с открытым tun")
  (( n >= 1 )); expect_true "в логе: процесс завершается из-за зависшего движка" "строка есть" $?
  sleep 10
  PID1=$("${A[@]}" shell pidof "$PKG" | tr -d '\r')
  [[ -n "$PID0" && -z "$PID1" ]]
  expect_true "процесс $PID0 завершён и Android его не перезапустил (10 с)" "pidof пусто, получили '$PID1'" $?
  svc=$("${A[@]}" shell dumpsys activity services "$PKG" | grep -c "ServiceRecord" || true)
  [[ "$svc" == 0 ]]; expect_true "сервис VPN не перезапущен" "0 ServiceRecord, получили $svc" $?
  r1=$("${A[@]}" logcat -d 2>/dev/null | grep -c "Scheduling restart of crashed service $PKG" || true)
  [[ "$r1" == "$r0" ]]; expect_true "система не планировала перезапуск сервиса" "нет 'Scheduling restart'" $?
  expect_tun no "VPN не поднялся обратно"
  j=$(ctl status); check "status в новом процессе: STOPPED, enabled=false" "$j" state=STOPPED enabled=false proxy=null

  # 9б. Зависание при ВКЛЮЧЁННОМ VPN (set перезапускает движок, тот не выходит):
  # процесс не убиваем, трафик заблокирован, выход — stop. Потом start поднимает VPN заново.
  print "  -- 9б: зависание при перезапуске (enabled=true)"
  j=$(ctl set "$PROXY_OK"); check "set (подготовка)" "$j" ok=true state=CONNECTED
  ctl debug-hang >/dev/null
  j=$(ctl set "$PROXY_OK")
  check "set при зависшем движке -> ERROR с подсказкой, enabled=true" "$j" ok=false state=ERROR enabled=true "error~движок завис: выполните stop"
  expect_tun yes "tun0 остаётся открытым (kill switch)"
  TIP=$(outside_ip_literal)
  [[ -z "$TIP" ]]; expect_true "трафик заблокирован, мимо прокси не идёт" "пусто, получили '$TIP'" $?
  j=$(ctl start); check "start в этом состоянии -> та же ошибка" "$j" ok=false state=ERROR "error~движок завис: выполните stop"
  expect_tun yes "после start tun0 по-прежнему открыт"
  j=$(ctl stop); check "stop -> STOPPED" "$j" ok=true state=STOPPED enabled=false
  sleep 3
  expect_tun no "через 3 с после stop tun0 нет"
  [[ -n "$(outside_ip_literal)" ]]; expect_true "после stop есть прямой интернет" "ipify отвечает" $?
  j=$(ctl start); check "start в новом процессе -> CONNECTED" "$j" ok=true state=CONNECTED enabled=true
  [[ "$(outside_ip)" == "$PROXY_IP" ]]; expect_true "туннель снова работает" "IP через tun = IP прокси" $?

  # 9в. Гонка: set сразу после remove, пока процесс ещё завершается (1,5 с).
  # Ожидаем отказ без изменений; повтор через 3 с проходит.
  print "  -- 9в: set в окне завершения процесса"
  ctl debug-hang >/dev/null
  j=$(ctl remove); check "remove при зависшем движке" "$j" ok=true state=STOPPED
  j=$(ctl set "$PROXY_OK")
  if [[ "$(jf "$j" ok)" == true ]]; then
    # Окно 1,5 с уже закрылось (adb оказался медленнее): set попал в новый процесс. Не ошибка,
    # но гонку этот прогон не проверил.
    print "  SKIP  set не попал в окно завершения процесса (ответ CONNECTED)"
    check "set после окна -> CONNECTED" "$j" state=CONNECTED enabled=true
  else
    check "set в окне -> отказ, ничего не сохранено" "$j" ok=false enabled=false proxy=null "error~процесс завершается"
    sleep 3
    expect_tun no "tun0 нет"
    j=$(ctl status); check "после гибели процесса: STOPPED, enabled=false, прокси нет" "$j" state=STOPPED enabled=false proxy=null
    j=$(ctl set "$PROXY_OK"); check "повтор set через 3 с -> CONNECTED" "$j" ok=true state=CONNECTED enabled=true
  fi
  j=$(ctl remove); check "remove (уборка раздела)" "$j" ok=true state=STOPPED
fi

# ---------- 10. чужой uid ----------
# Отдельный скрипт (свой журнал); здесь его итог — одна проверка. Секретов он не печатает.
section "10. Чужое приложение -> SecurityException (scripts/test-foreign-uid.sh)"
"$ROOT/scripts/test-foreign-uid.sh" "$SERIAL" | sed 's/^/    /'
expect_true "чужой uid получает отказ на всех входах" "test-foreign-uid.sh: все PASS" ${pipestatus[1]}

# ---------- 11. утечки в logcat ----------
section "11. logcat: пароль и токен"
"${A[@]}" logcat -d -b all > "$TMP/logcat.txt" 2>/dev/null
for name in "пароль" "пароль (URL-кодированный)" "токен"; do
  case $name in
    "пароль") s="$PW" ;; "токен") s="$TOKEN" ;; *) s="$PW_ENC" ;;
  esac
  n=$(grep -cF -- "$s" "$TMP/logcat.txt" || true)
  [[ "$n" == 0 ]]; expect_true "logcat: 0 совпадений — $name" "0, получили $n" $?
done
n=$(grep -cF -- "$TOKEN" "$TMP/mock.log" || true)
[[ "$n" == 0 ]]; expect_true "лог мок-сервера без токена" "0, получили $n" $?

# ---------- итог ----------
print -- "\n== Итог: PASS $PASS, FAIL $FAIL"
for f in "${FAILED[@]}"; do print -r -- "  FAIL: $f"; done
print -r -- "Журнал: $LOG"
(( FAIL == 0 ))
