#!/bin/zsh
# Проверка: в release-APK нет тестовых крючков (debug-hang).
#
#   source env.sh && ./gradlew assembleRelease && ./scripts/check-release-no-hooks.sh [apk]
#
# Как это устроено. DebugHooks.kt лежит в двух source set'ах: app/src/debug (настоящий крючок)
# и app/src/release (пустышка). Gradle компилирует в APK только один из них — по типу сборки.
# Проверяем сам результат — байт-код (classes*.dex), а не исходники:
#   1) строк "debug-hang", "hangArmed" и вообще строк, начинающихся с "debug-", нет в dex;
#   2) у класса DebugHooks в dex нет полей, кроме INSTANCE (dexdump из build-tools).
# Обе проверки влияют на код выхода: 0 — крючков нет, 1 — есть.
set -euo pipefail
ROOT="${0:A:h:h}"
APK="${1:-$ROOT/app/build/outputs/apk/release/app-release-unsigned.apk}"
DEXDUMP=$(ls -d "${ANDROID_HOME:?source env.sh}"/build-tools/*/dexdump | tail -1)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
unzip -q -o "$APK" 'classes*.dex' -d "$T"

bad=0
# 1) Строки: имена известных крючков и любые команды вида "debug-..." (на будущее).
for s in debug-hang hangArmed '^debug-'; do
  n=$(cat "$T"/classes*.dex | strings | grep -c -- "$s" || true)
  print "строка '$s' в dex: $n"
  (( n == 0 )) || bad=1
done
# 2) Класс DebugHooks в release — пустышка: object без своих полей (только INSTANCE).
fields=()
for f in "$T"/classes*.dex; do
  "$DEXDUMP" "$f" > "$T/dump.txt"   # в файл: awk выходит раньше, и pipe дал бы SIGPIPE
  fields+=("${(@f)$(awk "/Class descriptor  : 'Lio\/github\/michael2396\/adbproxyvpn\/DebugHooks;'/{on=1} on&&/(Static|Instance) fields/{f=1} on&&/(Direct|Virtual) methods/{f=0} on&&f&&/name  /{print \$3} on&&/source_file_idx/{exit}" "$T/dump.txt")}")
done
fields=(${fields:#})
print "поля DebugHooks: ${fields[*]:-<класс не найден>}"
[[ "${fields[*]}" == "'INSTANCE'" ]] || bad=1
(( bad == 0 )) && print "OK: крючков нет ($APK)" || { print "FAIL: в APK есть тестовый крючок"; exit 1; }
