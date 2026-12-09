#!/bin/zsh
# Set the proxy on the phone:  ./scripts/set-proxy.sh <SERIAL> 'socks5://user:pass@host:port'
#
# Why escaping. `adb shell a b c` does NOT pass the arguments separately: adb joins
# them with spaces into one string, and /system/bin/sh on the phone parses it again.
# So a password with ' & ; | $ ` space etc. would break the command or run extra commands.
# Solution: wrap the string in single quotes for the PHONE's shell. Inside '...' the shell
# interprets nothing; the only problem character is ' itself, we replace it with '\''
# (close the quote, an escaped ', open the quote again).
set -euo pipefail
SERIAL="${1:?usage: set-proxy.sh <SERIAL> <proxy-url>}"
URL="${2:?usage: set-proxy.sh <SERIAL> <proxy-url>}"

# p'a&ss  ->  'p'\''a&ss'
sh_quote() {
  local sq="'" esc="'\\''"          # sq = '   esc = '\''
  print -r -- "'${1//$sq/$esc}'"     # every ' -> '\'' and everything in '...'
}

adb -s "$SERIAL" shell content call --uri content://io.github.michael2396.adbproxyvpn.ctl \
  --method set --arg "$(sh_quote "$URL")"
