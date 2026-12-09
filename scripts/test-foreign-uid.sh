#!/bin/zsh
# Тест: пульт content://io.github.michael2396.adbproxyvpn.ctl отказывает чужому приложению (не shell/root).
#
#   source env.sh && ./gradlew :uidtest:assembleDebug
#   ./scripts/test-foreign-uid.sh <SERIAL> [uidtest.apk]
#
# Как работает:
#   1. Ставит тестовое приложение io.github.michael2396.adbproxyvpn.uidtest (модуль uidtest/) — у него свой uid.
#   2. `am instrument -w` запускает в его процессе ForeignCaller: тот вызывает все входы
#      провайдера (call со всеми командами, query/insert/update/delete/openFile, getType),
#      а результаты возвращает строками INSTRUMENTATION_RESULT: ключ=значение.
#   3. Ожидаем SecurityException везде, кроме getType (он не защищён намеренно и возвращает null).
#   4. Сравниваем status до и после: вызовы чужого приложения ничего не изменили.
#   5. Удаляет тестовое приложение.
set -uo pipefail

SERIAL="${1:?usage: test-foreign-uid.sh <SERIAL> [uidtest.apk]}"
ROOT="${0:A:h:h}"
APK="${2:-$ROOT/uidtest/build/outputs/apk/debug/uidtest-debug.apk}"
TPKG=io.github.michael2396.adbproxyvpn.uidtest
A=(adb -s "$SERIAL")

mkdir -p "$ROOT/test-results"
LOG="$ROOT/test-results/foreign-uid-$SERIAL-$(date +%Y%m%d-%H%M%S).log"
exec > >(tee "$LOG") 2>&1

[[ -f "$APK" ]] || { print "нет $APK: source env.sh && ./gradlew :uidtest:assembleDebug"; exit 2; }

PASS=0; FAIL=0
ok()  { PASS=$((PASS+1)); print -r -- "  PASS  $1"; }
bad() { FAIL=$((FAIL+1)); print -r -- "  FAIL  $1"; [[ -n "${2:-}" ]] && print -r -- "        $2"; }

status() {
  "${A[@]}" shell content call --uri content://io.github.michael2396.adbproxyvpn.ctl --method status \
    | sed -e 's/^Result: Bundle\[{json=//' -e 's/}]$//' \
    | jq -c '{state, enabled, proxy, rotate_url, rotate_mode}'
}

print "== Чужой uid -> SecurityException ($SERIAL)"
before=$(status)
"${A[@]}" install -r "$APK" >/dev/null || { print "не удалось установить $APK"; exit 2; }
trap '"${A[@]}" uninstall '$TPKG' >/dev/null 2>&1' EXIT

out=$("${A[@]}" shell am instrument -w "$TPKG/.ForeignCaller" | tr -d '\r')
# INSTRUMENTATION_RESULT: call.status=SecurityException: uid 10234 не допускается: ...
typeset -A R
while IFS= read -r line; do
  [[ "$line" == INSTRUMENTATION_RESULT:\ * ]] || continue
  kv=${line#INSTRUMENTATION_RESULT: }
  R[${kv%%=*}]=${kv#*=}
done <<< "$out"

uid=${R[uid]:-}
if [[ "$uid" == <-> ]] && (( uid % 100000 >= 10000 )); then
  ok "тестовое приложение работает под обычным uid $uid"
else
  bad "не получили uid тестового приложения" "вывод am instrument: $out"
fi

for k in call.status call.set call.start call.stop call.remove call.ip call.rotate-url \
         call.rotate-mode call.rotate call.debug-hang call.no-such-method \
         query insert update delete openFile; do
  v=${R[$k]:-<нет результата>}
  if [[ "$v" == "SecurityException: uid $uid "* ]]; then
    ok "$k -> SecurityException"
  else
    bad "$k: ожидали SecurityException с uid $uid" "получили: $v"
  fi
done
[[ "${R[getType]:-}" == "OK: null" ]] && ok "getType -> null (не защищён намеренно, данных не отдаёт)" \
  || bad "getType: ожидали OK: null" "получили: ${R[getType]:-<нет результата>}"

after=$(status)
[[ "$before" == "$after" ]] && ok "состояние и настройки не изменились: $after" \
  || bad "состояние изменилось" "до: $before | после: $after"

print "== Итог: PASS $PASS, FAIL $FAIL   (журнал: $LOG)"
(( FAIL == 0 ))
