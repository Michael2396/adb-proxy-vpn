#!/bin/zsh
# Задать прокси на телефоне:  ./scripts/set-proxy.sh <SERIAL> 'socks5://user:pass@host:port'
#
# Зачем экранирование. `adb shell a b c` НЕ передаёт аргументы по отдельности: adb склеивает
# их через пробел в одну строку, и её заново разбирает /system/bin/sh на телефоне.
# Поэтому пароль с ' & ; | $ ` пробелом и т.п. сломает команду или выполнит лишнее.
# Решение: обернуть строку в одинарные кавычки для shell ТЕЛЕФОНА. Внутри '...' shell
# ничего не интерпретирует; единственный проблемный символ — сама ', её заменяем на '\''
# (закрыть кавычку, экранированная ', открыть снова).
set -euo pipefail
SERIAL="${1:?usage: set-proxy.sh <SERIAL> <proxy-url>}"
URL="${2:?usage: set-proxy.sh <SERIAL> <proxy-url>}"

# p'a&ss  ->  'p'\''a&ss'
sh_quote() {
  local sq="'" esc="'\\''"          # sq = '   esc = '\''
  print -r -- "'${1//$sq/$esc}'"     # каждую ' -> '\'' и всё в '...'
}

adb -s "$SERIAL" shell content call --uri content://io.github.michael2396.adbproxyvpn.ctl \
  --method set --arg "$(sh_quote "$URL")"
