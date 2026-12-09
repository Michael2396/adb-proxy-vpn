#!/bin/zsh
# The external IP of the phone as NORMAL apps see it - through tun (VPN).
#   ./scripts/tunnel-ip.sh <SERIAL>
#
# Unlike the ip command (a request from our app directly through the proxy),
# here the request comes from the adb shell process (uid 2000). It is NOT excluded from the VPN, so it
# goes the whole way: tun -> tun2proxy -> proxy. This checks the tunnel itself.
#
# There is no curl/wget on the phone - we use the built-in toybox nc and write the HTTP request by hand.
# HTTP (port 80), not HTTPS: nc cannot do TLS.
# nc -4: on a network with broken IPv6 toybox nc without -4 hung on name resolution.
# `sleep 3` keeps the nc input open, otherwise nc closes the connection before the reply.
# tail -1 - the reply body (the IP) is the last line after the headers.
set -euo pipefail
SERIAL="${1:?usage: tunnel-ip.sh <SERIAL>}"
adb -s "$SERIAL" shell '(printf "GET / HTTP/1.0\r\nHost: api.ipify.org\r\n\r\n"; sleep 3) | nc -4 -w 5 api.ipify.org 80 | tail -1'
echo
