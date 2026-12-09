#!/bin/zsh
# Подготовка нового телефона к работе с io.github.michael2396.adbproxyvpn — одна команда на телефон.
#
#   ./scripts/provision.sh <SERIAL>            # SERIAL — из `adb devices`
#   ./scripts/provision.sh <SERIAL> path.apk   # другой APK (по умолчанию — debug-сборка)
#
# После него остаётся одна команда:  ... --method set --arg 'socks5://user:pass@host:port'
set -euo pipefail   # остановиться на первой ошибке / неопределённой переменной

SERIAL="${1:?usage: provision.sh <SERIAL> [apk]}"
ROOT="${0:A:h:h}"   # корень проекта (папка над scripts/)
APK="${2:-$ROOT/app/build/outputs/apk/debug/app-debug.apk}"
PKG=io.github.michael2396.adbproxyvpn
A=(adb -s "$SERIAL")   # все команды — строго на этот телефон (на ферме их много)

# 1. Установить или обновить приложение. -r = переустановка с сохранением данных
#    (сохранённая прокси и ключ Keystore остаются).
"${A[@]}" install -r "$APK"

# 2. Выдать согласие на VPN без диалога на экране: appop ACTIVATE_VPN = allow.
#    После этого VpnService.prepare() возвращает null. Проверено на Android 15.
"${A[@]}" shell appops set "$PKG" ACTIVATE_VPN allow

# 3. Разрешить показ уведомления foreground-сервиса (Android 13+). Без него VPN
#    работает, но уведомление скрыто. На Android < 13 такого разрешения нет — игнорируем ошибку.
"${A[@]}" shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true

# 4. Логи. Некоторые прошивки (например, ZTE) ставят log.tag=W и выбрасывают INFO.
#    persist.* — переживает перезагрузку (нужно, чтобы видеть логи BootReceiver);
#    обычный log.tag.* — действует сразу, без перезагрузки.
for TAG in AdbProxyVpn tun2proxy; do
  "${A[@]}" shell setprop "persist.log.tag.$TAG" V
  "${A[@]}" shell setprop "log.tag.$TAG" V
done

# 5. Контрольный вызов пульта: провайдер отвечает, видно текущее состояние.
"${A[@]}" shell content call --uri content://io.github.michael2396.adbproxyvpn.ctl --method status
