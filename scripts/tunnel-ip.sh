#!/bin/zsh
# Внешний IP телефона так, как его видят ОБЫЧНЫЕ приложения — через tun (VPN).
#   ./scripts/tunnel-ip.sh <SERIAL>
#
# В отличие от команды ip (запрос из нашего приложения напрямую через прокси),
# здесь запрос идёт от процесса adb shell (uid 2000). Он НЕ исключён из VPN, поэтому
# проходит весь путь: tun -> tun2proxy -> прокси. Это проверка самого туннеля.
#
# curl/wget на телефоне нет — используем встроенный toybox nc и пишем HTTP-запрос руками.
# HTTP (порт 80), не HTTPS: nc не умеет TLS.
# nc -4: в сети со сломанным IPv6 toybox nc без -4 зависал на разрешении имени.
# `sleep 3` держит вход nc открытым, иначе nc закроет соединение раньше ответа.
# tail -1 — тело ответа (IP) идёт последней строкой после заголовков.
set -euo pipefail
SERIAL="${1:?usage: tunnel-ip.sh <SERIAL>}"
adb -s "$SERIAL" shell '(printf "GET / HTTP/1.0\r\nHost: api.ipify.org\r\n\r\n"; sleep 3) | nc -4 -w 5 api.ipify.org 80 | tail -1'
echo
