#!/bin/zsh
# Prepare a new phone to work with io.github.michael2396.adbproxyvpn - one command per phone.
#
#   ./scripts/provision.sh <SERIAL>            # SERIAL - from `adb devices`
#   ./scripts/provision.sh <SERIAL> path.apk   # another APK (default - the debug build)
#
# After it, one command is left:  ... --method set --arg 'socks5://user:pass@host:port'
set -euo pipefail   # stop on the first error / undefined variable

SERIAL="${1:?usage: provision.sh <SERIAL> [apk]}"
ROOT="${0:A:h:h}"   # project root (the folder above scripts/)
APK="${2:-$ROOT/app/build/outputs/apk/debug/app-debug.apk}"
PKG=io.github.michael2396.adbproxyvpn
A=(adb -s "$SERIAL")   # all commands go strictly to this phone (the farm has many)

# 1. Install or update the app. -r = reinstall keeping data
#    (the saved proxy and the Keystore key stay).
"${A[@]}" install -r "$APK"

# 2. Give VPN consent without a dialog on the screen: appop ACTIVATE_VPN = allow.
#    After this VpnService.prepare() returns null. Checked on Android 15.
"${A[@]}" shell appops set "$PKG" ACTIVATE_VPN allow

# 3. Allow showing the foreground service notification (Android 13+). Without it the VPN
#    works, but the notification is hidden. On Android < 13 there is no such permission - ignore the error.
"${A[@]}" shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true

# 4. Logs. Some firmware (for example ZTE) sets log.tag=W and drops INFO.
#    persist.* - survives reboot (needed to see BootReceiver logs);
#    plain log.tag.* - works at once, without reboot.
for TAG in AdbProxyVpn tun2proxy; do
  "${A[@]}" shell setprop "persist.log.tag.$TAG" V
  "${A[@]}" shell setprop "log.tag.$TAG" V
done

# 5. Control call: the provider answers, the current state is visible.
"${A[@]}" shell content call --uri content://io.github.michael2396.adbproxyvpn.ctl --method status
