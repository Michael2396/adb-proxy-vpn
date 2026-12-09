<p align="center"><img src="docs/logo.png" width="160" alt="ADB Proxy VPN logo"></p>

# ADB Proxy VPN

An Android app that routes **all** traffic of a phone through a SOCKS5 or HTTP proxy, and is
controlled **only over ADB**. It has no UI. You send a command and get a JSON answer:

```sh
adb shell content call --uri content://io.github.michael2396.adbproxyvpn.ctl --method status
# Result: Bundle[{json={"ok":true,"state":"CONNECTED","ip":"203.0.113.7",...}}]
```

It is built for a rack of **your own test phones** driven from a computer: set a proxy, check
the exit IP, rotate the IP of a mobile proxy, and keep traffic from leaking past the proxy.

Under the hood it is a `VpnService` that passes the tun interface to
[tun2proxy](https://github.com/tun2proxy/tun2proxy) (Rust, via JNI).

## Features

- **Whole-device tunnel.** IPv4 and IPv6 are routed into the tun. DNS is resolved by the proxy
  (`--dns virtual`).
- **Kill switch.** While the VPN service is running, traffic does not go around the proxy,
  even while the engine is restarting or the proxy is down. See
  [its limits](#limits-of-the-kill-switch).
- **Restarts the engine with backoff** (1, 2, 5, 10, 10 s). After 5 failures it waits for a
  network change or a `start` command.
- **Survives network changes** (Wi-Fi ↔ LTE, airplane mode) and **reboots**.
- **Proxy credentials are encrypted** with an Android Keystore AES-GCM key. The password never
  appears in responses or in logcat.
- **IP rotation** for mobile proxies that have a "change IP" link.
- **Only `adb shell` (uid 2000) and root (uid 0)** may call the control provider. Any other app
  gets a `SecurityException`.

## Requirements

- An arm64-v8a phone with Android 8.0 or newer (minSdk 26). Tested on a ZTE Z2467 with
  Android 15 (API 35).
- To build: JDK 17, the Android SDK (compileSdk 37) and NDK, Rust with `cargo-ndk`.
  Copy `env.sh.example` to `env.sh` and fill in the paths for your machine.

## Build

```sh
cp env.sh.example env.sh          # once; then edit the paths inside
source env.sh
./scripts/build-tun2proxy.sh      # clones tun2proxy v0.8.7 into third_party/ on first run,
                                  # builds app/src/main/jniLibs/arm64-v8a/libtun2proxy.so
./gradlew assembleDebug           # app/build/outputs/apk/debug/app-debug.apk
```

The tun2proxy sources and the `.so` file are not stored in this repository. The build script
downloads them.

### Debug or release?

- **Debug build** — for a test phone. It is debuggable (`run-as` works, so `adb shell` can read
  the app's data) and contains the test commands `debug-hang` and `debug-slow-resolve`. `scripts/test-all.sh` needs it.
- **Release build** — for phones that do real work. It has no test hooks and is not
  debuggable. Gradle produces an unsigned APK; sign it with your own key:

```sh
./gradlew assembleRelease
./scripts/check-release-no-hooks.sh        # proves the test hook is not in the APK
BT="$ANDROID_HOME/build-tools/37.0.0"
keytool -genkeypair -keystore my-release.jks -alias proxy -keyalg RSA -keysize 2048 -validity 10000   # once
"$BT/zipalign" -f -p 4 app/build/outputs/apk/release/app-release-unsigned.apk app-release-aligned.apk
"$BT/apksigner" sign --ks my-release.jks --out app-release.apk app-release-aligned.apk
./scripts/provision.sh <SERIAL> app-release.apk
```

Keep the keystore out of the repository (`*.jks` is in `.gitignore`).

**The signing key decides what `adb install -r` can do.** Android replaces an installed app
only with an APK signed by the same key; otherwise the install is refused with
`INSTALL_FAILED_UPDATE_INCOMPATIBLE`, and the only way on is `adb uninstall`, which deletes
the saved proxy, the rotation link, the app's Keystore key and the VPN consent (run
`provision.sh` and `set` again).

- A Gradle debug build is signed with the debug key of the machine that built it
  (`~/.android/debug.keystore`). A release build signed with your own key therefore does not
  install over a debug build, or the other way round.
- Sign every release for your phones with **one** key and keep it: only then a later version
  can be installed with `-r`, keeping the saved proxy and with the VPN coming back by itself.
  A lost key means uninstalling and setting up every phone again.
- Do not sign a release for working phones with the debug key. `debug.keystore` is an
  unprotected file (its password is always `android`): whoever gets a copy can sign an APK
  that installs as an update of your app (given adb or installer access to the phone) and
  reads its data. The file is also easily lost or regenerated, and a new key means
  uninstalling on every phone.
- `-r` also needs a `versionCode` that is not lower than the installed one.

## Install on a phone

```sh
adb devices                                   # find the SERIAL
./scripts/provision.sh <SERIAL>               # or: ./scripts/provision.sh <SERIAL> path/to.apk
./scripts/set-proxy.sh <SERIAL> 'socks5://user:pass@host:1080'
```

Without a second argument `provision.sh` installs the **debug** APK. `provision.sh` does the
following:

1. Installs the APK (`install -r`, which keeps saved settings).
2. Grants VPN consent without a dialog: `appops set <pkg> ACTIVATE_VPN allow`.
3. Grants `POST_NOTIFICATIONS`, so the foreground notification is visible.
4. Turns on verbose logs for the `AdbProxyVpn` and `tun2proxy` tags (see [Device notes](#device-notes)).
5. Calls `status` to make sure the provider answers.

If `appops` is not allowed on your device, open the consent dialog once by hand:
`adb shell am start -n io.github.michael2396.adbproxyvpn/.ConsentActivity`.

## Commands

All commands have the same form:

```sh
adb -s <SERIAL> shell content call --uri content://io.github.michael2396.adbproxyvpn.ctl \
    --method <command> [--arg '<value>']
```

| Command | `--arg` | What it does |
|---|---|---|
| `status` | — | Current state. Makes no network request. |
| `set` | proxy URL | Validates the URL, saves it encrypted, (re)starts the tunnel. Waits for the result (up to ~30 s). |
| `start` | — | Starts the tunnel with the saved proxy. Sets `enabled=true`. |
| `stop` | — | Stops the tunnel and closes the tun interface. Sets `enabled=false`. |
| `remove` | — | `stop`, then deletes the proxy, the rotation link and the last IP. The phone gets direct internet back (unless [Always-on lockdown](#system-level-kill-switch-always-on-vpn-with-lockdown) is on). |
| `ip` | — | Fresh check of the exit IP through the proxy (`https://api.ipify.org`, fallback `https://ifconfig.me/ip`). |
| `rotate-url` | http(s) URL | Saves the provider's "change IP" link (encrypted). |
| `rotate-mode` | `direct` \| `proxy` | How to open that link: directly (default) or through the proxy. |
| `rotate` | — | Opens the link, then polls the exit IP every 2 s for up to 60 s. |

**Proxy URL format:** `socks5://user:pass@host:port` or `http://user:pass@host:port`.
A login and a password are required. Special characters in them must be URL-encoded
(`@` → `%40`, `:` → `%3A`, `%` → `%25`). The app decodes them exactly like tun2proxy does:
invalid percent-encoding or invalid UTF-8 is rejected, and nothing is saved.

### Response

Every command returns one JSON object:

```json
{"ok":true,"state":"CONNECTED","ip":"203.0.113.7","code":null,"error":null,
 "state_code":null,"state_error":null,
 "ip_at":"2026-12-09T12:56:11.279Z","ip_ms":344,"enabled":true,
 "proxy":"socks5://farm:***@127.0.0.1:1080","rotate_url":null,"rotate_mode":"direct"}
```

| Field | Meaning |
|---|---|
| `ok` | Whether the command succeeded. |
| `state` | `STOPPED`, `CONNECTING`, `CONNECTED` (exit IP confirmed through the proxy), `ERROR`, `REVOKED` (the system or the user turned the VPN off), `NO_CONSENT`. |
| `ip`, `ip_at`, `ip_ms` | Last successful IP check, when it ran, and how long the request took. |
| `code` | Why **this command** failed: a stable error code (see [Error codes](#error-codes)). Always `null` when `ok` is `true`. **Scripts should match on this field.** |
| `error` | The same error as English text for people, or `null`. The wording may change between versions. |
| `state_code`, `state_error` | Why the **state** is what it is (`ERROR`, `REVOKED`, `NO_CONSENT`, or `CONNECTING` between restart attempts), with the same codes and texts. `null` when the state needs no explanation. Present in every answer, whatever the command and its result. |
| `enabled` | The operator wants the VPN on. Used after a reboot. |
| `proxy`, `rotate_url` | Masked: the password and the link's path and query are replaced with `***`. |

`code` and `error` are always both set or both `null`, and so are `state_code` and
`state_error`. An answer with `ok:false` always has a `code`; an answer with `ok:true` never
has one. `status` always succeeds, so read the reason for an `ERROR` state from `state_code`
(for example `ENGINE_CRASHED`). In the table below, "state" in the second column means the
code can appear in `state_code`.

### Error codes

| Code | Returned by | Meaning |
|---|---|---|
| `UNKNOWN_COMMAND` | any | There is no such `--method`. |
| `INVALID_PROXY_URL` | `set`, `start`, `ip`, `rotate`, state | The proxy URL was rejected; `error` says why. Nothing was saved, and a running tunnel was not touched. Also the state code if a stored URL fails validation at start; with the VPN on, traffic is then blocked until `set` or `stop`. |
| `INVALID_ROTATE_URL` | `rotate-url` | The link is not `http://` or `https://` with a host. Nothing was saved. |
| `INVALID_ROTATE_MODE` | `rotate-mode` | The value is not `direct` or `proxy`. |
| `NO_PROXY` | `start`, `ip`, `rotate`, state | No proxy is saved. Run `set`. If this is found at an engine start with the VPN on, traffic is blocked until `set` or `stop`. |
| `PROXY_CORRUPT` | `start`, `ip`, `rotate`, state | The saved proxy cannot be decrypted (the Keystore key is lost or the file is damaged). Run `set` again. If this is found at an engine start with the VPN on, traffic is blocked until `set` or `stop`. |
| `NO_ROTATE_URL` | `rotate` | No rotation link is saved. Run `rotate-url`. |
| `ROTATE_URL_CORRUPT` | `rotate` | The saved rotation link cannot be decrypted. Run `rotate-url` again. |
| `NO_CONSENT` | `set`, `start`, state | The VPN consent is missing (state `NO_CONSENT`). See [Install on a phone](#install-on-a-phone). |
| `FGS_START_DENIED` | `set`, `start`, state | Android refused to start the foreground service from the background. |
| `ESTABLISH_FAILED` | state | `VpnService.Builder.establish()` threw. The tun is closed. |
| `NOT_CONNECTED` | `set`, `start` | The command waited about 30 s and the tunnel has no verdict yet. Poll `status`. (If the wait ends during a restart pause, the code is `ENGINE_RESTARTING` instead.) |
| `NOT_STOPPED` | `remove` | The settings are deleted, but the tunnel did not stop in time. Poll `status`. |
| `ENGINE_RESTARTING` | state | An attempt failed (the engine exited, or the proxy host name did not resolve) and will be repeated (state `CONNECTING`); `state_error` has the reason, the delay and the attempt number. |
| `ENGINE_CRASHED` | state | The first attempt and 5 restarts in a row failed (state `ERROR`); `state_error` has the last reason. It waits for a network change or `start`. |
| `ENGINE_HUNG` | `set`, `start`, state | The engine did not stop. Traffic is blocked. Run `stop`, then `start`. |
| `PROCESS_EXITING` | `set`, `start`, state | The app's process is ending after an engine hang. Nothing was changed; repeat the command 3 s later. |
| `VPN_REVOKED` | state | The system or the user turned the VPN off (state `REVOKED`). |
| `PROXY_UNREACHABLE` | `ip`, state | The app cannot connect to the proxy's host and port. |
| `PROXY_AUTH_FAILED` | `ip`, state | The proxy rejected the login or password, or does not offer username/password authentication, or the login or password is longer than 255 bytes. |
| `PROXY_REFUSED` | `ip`, state | The proxy accepted the login but refused or dropped the connection; `error` has the SOCKS or HTTP code. |
| `IP_CHECK_FAILED` | `ip`, state | The IP check failed for another reason (timeout, TLS, both IP services down); `error` has a short reason, usually the exception type. |
| `ROTATE_URL_UNREACHABLE` | `rotate` | The request to the rotation link failed. |
| `ROTATE_HTTP_ERROR` | `rotate` | The provider answered with a non-2xx HTTP code; `error` has the code and the start of the body. |
| `ROTATE_NO_IP` | `rotate` | After the rotation the proxy did not answer for 60 s. |
| `ROTATE_OLD_IP_UNKNOWN` | `rotate` | The IP before the rotation could not be read, so a change cannot be confirmed. |
| `IP_UNCHANGED` | `rotate` | The exit IP was still the same after 60 s. |
| `INTERNAL_ERROR` | any | An unexpected exception; `error` has its type, logcat has more. |

"state" in the second column means: the code is stored with the tunnel state, and every answer
shows it in `state_code` (with the text in `state_error`) until the state changes.
`set` and `start` wait for the result of their start attempt. If it fails, they return the
code of the resulting state, so **any code marked "state" can also come from `set` and
`start`**. For example, `set` with a wrong password answers `PROXY_AUTH_FAILED`.

### Examples

The responses have the shape the test rig returns; the IPs are documentation addresses.

```sh
# set: valid URL. The password contains ' and &, so it is quoted for the phone's shell (see below).
$ ./scripts/set-proxy.sh $SERIAL "socks5://farm:p'a&s%3As%40@127.0.0.1:1080"
{"ok":true,"state":"CONNECTED","ip":"203.0.113.7","code":null,"error":null,...,"enabled":true,
 "proxy":"socks5://farm:***@127.0.0.1:1080",...}

# set: invalid URL. Nothing is saved, and a running tunnel is not touched.
$ ... --method set --arg 'ftp://u:p@1.2.3.4:1080'
{"ok":false,"state":"STOPPED",...,"code":"INVALID_PROXY_URL","error":"invalid proxy URL: the scheme must be socks5:// or http://",...}
#   other rejections: no password, %ZZ, %FF (invalid UTF-8), port 99999, a path such as /x, an empty --arg

# ip
$ ... --method ip
{"ok":true,"state":"CONNECTED","ip":"203.0.113.7","ip_ms":323,...}

# stop / remove
$ ... --method stop
{"ok":true,"state":"STOPPED",...,"enabled":false,...}
$ ... --method remove
{"ok":true,"state":"STOPPED","ip":null,...,"enabled":false,"proxy":null,"rotate_url":null,...}

# The stored ciphertext is damaged (for example, the Keystore key is lost)
$ ... --method start
{"ok":false,...,"code":"PROXY_CORRUPT","error":"the saved proxy is damaged: run set again",...}

# The proxy host does not resolve: 5 restarts with backoff, then ERROR. The kill switch stays on.
$ ... --method status
{"ok":true,"state":"ERROR",...,"code":null,"error":null,"state_code":"ENGINE_CRASHED","state_error":"5 restart attempts in a row failed (last: the proxy host did not resolve (UnknownHostException)): waiting for a network change or a start command",...}
```

### IP rotation

```sh
$ ... --method rotate-url --arg 'https://provider.example/api/change?key=SECRET'
{"ok":true,...,"rotate_url":"https://provider.example/***",...}
$ ... --method rotate-mode --arg proxy        # open the link through the proxy; default is direct
{"ok":true,...,"rotate_mode":"proxy"}
$ ... --method rotate
{"ok":true,...,"old_ip":"203.0.113.7","new_ip":"203.0.113.99","changed":true,"ms":5400}

# Real responses from the test rig (a local proxy, so the IP cannot change):
$ ... --method rotate                          # no link saved yet
{"ok":false,...,"code":"NO_ROTATE_URL","error":"no rotation link is set: run rotate-url first"}
$ ... --method rotate-url --arg 'ftp://example.com/x'
{"ok":false,...,"code":"INVALID_ROTATE_URL","error":"invalid rotation link: it must be http:// or https:// with a host"}
$ ... --method rotate                          # the provider answers 500 and echoes the token
{"ok":false,...,"code":"ROTATE_HTTP_ERROR","error":"the provider answered HTTP 500: error: token *** is expired, contact support","old_ip":"203.0.113.7"}
$ ... --method rotate                          # the provider answers 200, the IP stays the same
{"ok":false,...,"code":"IP_UNCHANGED","error":"the IP did not change within 60 s","old_ip":"203.0.113.7","new_ip":"203.0.113.7","changed":false,"ms":62258}
```

The first `rotate` response above (`changed:true`) shows the format only. It has **not** been
observed on a real device yet; see [Status](#status).

- `changed:false` with the code `IP_UNCHANGED` means the IP did not change within 60 s.
- If the provider answers with an error, the response contains the HTTP code and the first
  200 characters of the body. Anything that looks like the token (path segments, query values,
  subdomains of the link) is cut out of the body first.
- `rotate-mode proxy` matters when the provider accepts the link only from the proxy's own
  network. `direct` sends the request from the phone's own connection, around the tunnel.

**Why the tunnel is not restarted after `rotate`.** The provider changes the exit IP on its
side. tun2proxy opens a **new** connection to the proxy for every connection an app makes, so
new connections use the new IP automatically. Restarting the tunnel would only drop existing
connections and open a short window without network.

## Checking the IP

There are two checks, and they answer different questions:

- **`ip` command.** The app itself connects through the proxy. Our app is excluded from the
  VPN, so this request does not go through the tun. It answers: does the proxy work, and what
  is its exit IP?
- **`./scripts/tunnel-ip.sh <SERIAL>`.** The request comes from the `adb shell` process, which
  is *not* excluded from the VPN. So it takes the full path tun → tun2proxy → proxy, exactly
  like any app on the phone. It answers: does the tunnel itself work?

On a healthy phone both return the same IP. The phone has no `curl` or `wget`, so the script
sends a plain HTTP request with the built-in toybox `nc`.

## How it behaves

- **Kill switch.** The tun interface stays open while the VPN service runs, also between
  engine restarts. While the engine is down, packets are dropped instead of going out directly.
  `stop`, `remove` and a revoke by the system close the tun and give the phone direct internet
  back. (Here and below, "direct internet back" assumes that
  [Always-on lockdown](#system-level-kill-switch-always-on-vpn-with-lockdown) is off: with it
  on, the system blocks the network whenever the tun is closed.)
- **Hung engine.** If tun2proxy does not exit within 5 s after it is told to stop, it still
  holds the tun descriptor, and only the end of the process can close it.
  - On `stop` or `remove` the app ends its own process 1.5 s after answering. The tun
    disappears and the phone has direct internet again. A `set` or `start` sent inside that
    1.5 s window is refused with the code `PROCESS_EXITING` and changes nothing; repeat it
    3 s later.
  - If the hang happens while the VPN must stay on (for example `set` restarts the engine),
    the state becomes `ERROR` with the code `ENGINE_HUNG`. Traffic stays blocked. Send
    `stop`, then `start`.
  - A real hang has never been observed. These paths are tested with a simulated hang in the
    debug build.
- **Backoff.** A failed engine is restarted after 1, 2, 5, 10 and 10 s. After 5 failures in a
  row the state is `ERROR` until the network changes or you send `start`.
- **Health check.** `CONNECTED` means the exit IP was confirmed through the proxy. If the proxy
  stops answering, the state becomes `ERROR`, the tunnel stays up (kill switch), and the IP is
  rechecked every 30 s.
- **Unusable saved proxy.** If the VPN is on (`enabled=true`) and the saved proxy cannot be
  used at an engine start (it cannot be decrypted, or a stored URL fails validation, for
  example after an update), the state is `ERROR` with `PROXY_CORRUPT` or `INVALID_PROXY_URL`,
  the tunnel stays up with no engine behind it, and traffic is blocked (the notification on the
  phone says so). `set` repairs it;
  `stop` gives the direct network back. With `enabled=false` nothing is blocked: `start`
  answers with the code and leaves the VPN off.
- **Network changes.** The app watches Wi-Fi and mobile networks (`INTERNET` + `NOT_VPN`) and
  rechecks the proxy after every change.
- **Reboot.** `BOOT_COMPLETED` brings the VPN back if `enabled=true`. This happens about 17 s
  after boot on the test phone.
- **Revoked.** If the VPN is turned off in Settings, or another VPN app takes over, the state
  becomes `REVOKED` and `enabled=false`. The app does not fight back. Use `start` to turn it on
  again.

### Limits of the kill switch

The kill switch lives inside the app's process. It is **not** Android's system-level
"Always-on VPN / Block connections without VPN". Traffic goes out directly in these cases:

- The process is gone: the app is updated (`install -r`), force-stopped, crashes, or is killed
  for memory. After a kill, the VPN comes back only when something starts the app again
  (`start`, a reboot). On the ZTE test phone the system did not restart the service by itself.
- No tun can be opened: `establish()` throws, or the VPN consent is gone. The state is `ERROR`
  or `NO_CONSENT`.
- After a reboot, until `BOOT_COMPLETED` brings the VPN back (about 17 s on the test phone).
- IPv6: only TCP from the shell uid was tested (see [Status](#status)). UDP and ICMP over
  IPv6 were not.

### System-level kill switch: Always-on VPN with lockdown

Android's own "Always-on VPN" with "Block connections without VPN" is meant to close the first
gap at the system level: while it is on, the system refuses the network to every app except
this one whenever the tunnel is down. On the test phone this held for the two cases tried, a
killed process and a force-stop, as seen from the shell uid. It can be switched on over adb,
without the Settings screen:

```sh
adb shell settings put secure always_on_vpn_app io.github.michael2396.adbproxyvpn
adb shell settings put secure always_on_vpn_lockdown 1
adb reboot        # on the test phone nothing changed before the reboot
```

and switched off the same way (again with a reboot; until then the block stays):

```sh
adb shell settings delete secure always_on_vpn_app
adb shell settings delete secure always_on_vpn_lockdown
adb reboot
```

Seen on the test phone (ZTE, Android 15, no device owner, proxy reached through `adb reverse`):

- After the reboot the system reports `lockdown=true alwaysOn=true` and starts the service
  itself, about 2 s before `BOOT_COMPLETED`. With `enabled=true` the VPN came back to
  `CONNECTED`.
- The app's own uid is exempt from the block: a request sent under the app's uid went out
  directly, so tun2proxy can reach the proxy.
- `kill -9` of the app's process and `am force-stop`: the tun disappears and a request from the
  shell fails with `Permission denied`: nothing leaked from the shell. The system did **not** start the VPN
  again within 25 s: the phone stays without network until `start`.
- `stop` no longer gives the direct network back: after `stop` a request from the shell failed
  with `Permission denied`. With lockdown on, a closed tun means no network at all, so the
  same is to be expected after `remove`, a revoke and a failed `start` (not tried).

Not tested under lockdown: `install -r`, a crash and a low-memory kill; apps other than the
shell; a proxy outside the phone (the rig's proxy is on loopback); IPv6 and UDP; a second user
or work profile; a boot with `enabled=false` (the system starts the service, the app stops it
again, and the phone should then have no network); whether a system update or a vendor
"cleaner" resets the two settings. `scripts/test-all.sh` and `scripts/live-check.sh --full`
expect the direct network when the VPN is off, so they do not pass with lockdown on.

## Calling from Node.js

`adb shell` does **not** pass arguments one by one. adb joins everything after `shell` into one
string, and `/bin/sh` on the phone parses it again. A password containing `' & ; | $` or a
space would break the command, or run something else. Wrap every value in single quotes, and
turn each `'` inside it into `'\''`:

```js
import { execFile } from "node:child_process";
import { promisify } from "node:util";
const run = promisify(execFile);

export function shQuote(s) {
  return "'" + String(s).replace(/'/g, "'\\''") + "'";
}

export async function ctl(serial, method, arg) {
  const args = ["-s", serial, "shell", "content", "call",
    "--uri", "content://io.github.michael2396.adbproxyvpn.ctl", "--method", method];
  if (arg !== undefined) args.push("--arg", shQuote(arg));
  const { stdout } = await run("adb", args);
  const m = stdout.match(/json=(\{.*\})\}\]\s*$/s);
  if (!m) throw new Error("unexpected output: " + stdout.slice(0, 200));
  return JSON.parse(m[1]);
}

// await ctl("SERIAL", "set", process.env.PROXY_URL)   // keeps the URL out of your shell history
```

This function was checked on the test phone with the password `p'a&s:s@`. `scripts/set-proxy.sh`
does the same in zsh (`sh_quote`).

Note: the proxy URL is still an argument of the `adb` process on the computer and of the
`content` process on the phone while the command runs. On the computer other local users can
see it in `ps`; on the phone only shell and root can. This is an accepted risk: both are
trusted in this design.

## Security model

- The control provider is exported, because otherwise `adb shell` could not reach it. Every
  entry point except `getType` checks `Binder.getCallingUid()`: only shell (2000) and root (0)
  are allowed. `getType` is not checked, because the system calls it; it always returns `null`.
- `adb shell` is fully trusted. With a debug build it can even read the app's data (`run-as`).
  Use a release build on phones that hold real credentials.
- The proxy URL and the rotation link are stored encrypted with AES-256-GCM. The key is in the
  Android Keystore and cannot be exported.
- Responses and logs show only masked values. Error texts never contain the input URL.
- `ConsentActivity` is exported only so that the consent dialog can be opened over ADB. It
  never starts the VPN.

## Device notes

Everything here was observed on one phone: a ZTE Z2467 with Android 15 (API 35).

- **VPN consent without a dialog.** `appops set <pkg> ACTIVATE_VPN allow` makes
  `VpnService.prepare()` return `null`, so no dialog is needed.
- **Logs (ZTE).** The firmware sets `log.tag=W`, which drops everything below WARN. Without a
  fix you see no INFO lines from the app or from tun2proxy. `provision.sh` sets
  `log.tag.AdbProxyVpn` and `log.tag.tun2proxy` to `V`, and the `persist.` variants so that the
  setting survives a reboot. The shell user is allowed to set these properties.
- **App update (ZTE).** `MY_PACKAGE_REPLACED` is not delivered ("ZteBrSlowDetect: all receivers
  are skipped"). After `adb install -r` the VPN does not come back by itself: send `start`.
- **Reboot.** `BOOT_COMPLETED` is delivered, about 17 s after boot. The VPN comes back if
  `enabled=true`.
- **Network changes (ZTE).** `registerDefaultNetworkCallback` reported nothing after its first
  callback to an app that is excluded from the VPN: no Wi-Fi ↔ LTE switch, no airplane mode.
  The app uses `registerNetworkCallback` with `INTERNET` + `NOT_VPN` instead, which reports
  every physical network.
- **No restart after a process kill (ZTE).** After `Process.killProcess` the system did not
  restart the service, even a running `START_STICKY` one (20 s, no "Scheduling restart" in the
  log). Do not rely on Android to bring the VPN back after the process dies.
- **No `curl` or `wget` on the phone.** HTTP checks from `adb shell` use toybox `nc`:
  - Keep stdin open, or `nc` closes the connection before the answer arrives:
    `(printf 'GET / HTTP/1.0\r\nHost: api.ipify.org\r\n\r\n'; sleep 3) | nc -4 -w 5 api.ipify.org 80`
  - Use `-4`. On a Wi-Fi network with broken IPv6 (only local `fd…` addresses) `nc` without
    `-4` hung on the name lookup until the timeout; with `-4` it answered at once.
  - `nc` cannot do TLS, so the check uses plain HTTP on port 80.
- **Foreground service.** Type `systemExempted` works for the VPN service, and it can be
  started from `ContentProvider.call()` while the app is in the background (process not
  running).
- **`content call` cannot pass an empty `--arg`.** The `content` tool itself fails. `set`
  without `--arg` answers "empty string".
- **tun2proxy JNI:**
  - The argument string must start with a program name (`tun2proxy --tun-fd ...`). clap treats
    the first token as argv[0]; without it `--tun-fd` is swallowed.
  - `run()` returning `0` does not mean success. If argument parsing fails, the error is lost
    before the logger starts, and `run()` still returns 0. The app treats every exit of `run()`
    that it did not ask for as a crash.
  - tun2proxy resolves the proxy host inside `run()` and cannot be stopped meanwhile. On the
    mobile network of the test phone the lookup of a name that does not exist took 12 and 27 s,
    and a `set` or `stop` in that window ended in `ENGINE_HUNG`. So the app resolves the name
    itself (8 s limit, IPv4 preferred) and gives the engine an IP address. A failed lookup is
    a failed attempt, and the backoff takes over. The name is resolved again at every engine
    start, and also when the proxy stops answering: if the address in use is no longer among
    the answers, the engine is restarted with the new one (at most once in 5 minutes). At most
    4 lookups run at once.
  - An IPv4 address with a leading zero (`010.0.0.1`) is rejected by `set`: Java reads it as
    decimal, other parsers read it as octal or reject it, and the engine and the IP check must
    mean the same host. A proxy saved earlier in this form must be `set` again.
  - microsocks reads each SOCKS message with a single `recv()`, so the app's own SOCKS client
    sends each message with a single `write()`.

## Tests

| Script | What it checks | Time |
|---|---|---|
| `scripts/test-all.sh <SERIAL>` | Every scenario (132 checks): validation, start/stop/remove, `ip`, the tunnel IP, rotation (with a local mock), network changes, an IPv6 leak check on the mobile network (skipped if the SIM has no IPv6), damaged ciphertext, backoff and kill switch, a hung engine, a foreign uid, no password or token in logcat. It brings up its own rig (microsocks, mock server, `adb reverse`) and removes it afterwards. **It wipes the saved proxy, clears logcat and toggles Wi-Fi and airplane mode.** It refuses to run unless the phone has a **debug** build, and it asks you to type the serial (or set `TEST_PHONE=1`). | ~7 min |
| `scripts/smoke.sh <SERIAL> [-]` | For a working phone; changes no settings. Checks: `status`, the `ip` result equals the tunnel IP, no clear-text proxy password in logcat. Pass the proxy URL on stdin (`-`) for an exact password search; the search runs on the computer. | ~10 s |
| `scripts/test-foreign-uid.sh <SERIAL>` | Installs the `uidtest` app (its own uid) and calls every provider entry point from it. Expects a `SecurityException` from all of them except `getType`, and no change in state. | ~10 s |
| `scripts/live-check.sh [--full] <SERIAL> [apk]` | A **real** proxy on one phone: installs the build with `install -r` (debug by default, never uninstalls), then `set`, `ip`, `rotate` until `changed:true`. With `--full` also a reboot (the VPN must come back), then you turn the VPN off in Settings and it expects `REVOKED`. The proxy and the rotation link are typed without echo or piped in (or `PROXY_URL` / `ROTATE_URL`), never arguments. | 2–5 min, `--full` +3 min |
| `./gradlew :app:testDebugUnitTest` | Unit tests on the JVM, no phone: `ProxyUrl.parse` (what is accepted and refused, and that no error text holds the input), `Redact.maskUrl` and `Redact.scrub` (39 tests). | 5 s |
| `scripts/check-release-no-hooks.sh` | The release APK contains no test hooks (`debug-hang` and `debug-slow-resolve` exist only in `app/src/debug`). | 1 s |

Logs go to `test-results/` (the test log and the app's own log lines for the run). While it runs, `test-all.sh` enlarges the phone's log buffer to 16 MiB and restores the previous size at the end. The scripts were run only against Android 15; they use toybox
`nc -4`, which was not checked on older Android versions.

## Status

Version 0.1. One developer, one test phone (ZTE Z2467, Android 15).

**Verified on the phone** (by `scripts/test-all.sh`, 132 checks, all passing):

- `set`, `start`, `stop`, `remove`, `status`, `ip`, with valid and invalid input.
- The tunnel carries the traffic of other apps, and the exit IP equals the proxy's IP.
- Kill switch during backoff and in `ERROR` (by name and by IP address, IPv4).
- Wi-Fi off/on and airplane mode on/off.
- **IPv6 does not go around the tunnel** (TCP, on LTE with a global IPv6 address). Without the
  VPN an HTTP request to an IPv6 address gets the direct-path answer. With the VPN on, that
  answer never arrives, neither with a working proxy nor while the engine is down, and
  `ip -6 route get` points to `tun0`. The policy rules send every uid except the app's own
  into the tun. Two caveats: the SIM had a zero balance, so the "direct-path answer" was the
  operator's redirect page, not a real site; and the test proxy has no IPv6, so IPv6 traffic
  *through* the proxy was not seen working.
- `rotate-url`, `rotate-mode` and `rotate` against a **local mock** of the provider link:
  missing link, invalid link, HTTP 500 with the token cut out, HTTP 200 with an unchanged IP,
  and the link opened through the proxy.
- Damaged ciphertext, a simulated hung engine, a call from another app's uid.
- No proxy password and no rotation token in logcat.
- A signed release build: `smoke.sh` passes, the test hook is absent, `run-as` is refused.

**Not verified yet:**

- **`rotate` with `changed:true`.** No working mobile proxy with a rotation link was available.
  The test rig is a local SOCKS proxy whose IP never changes, so only `changed:false` was seen.
- **Recovery after a network change with a remote proxy.** On the rig the proxy is reached over
  USB (`adb reverse`), so it stays reachable when the phone's network changes.
- **`onRevoke`** (turning the VPN off in Settings) was not run on the phone.
- **A real engine hang.** Only the simulated one.
- **A proxy given by a real DNS name.** Only `localhost` on the rig. The "address changed,
  restart the engine" path and the limit of 4 lookups were not run on the phone at all.
- `scripts/live-check.sh` exists for `rotate` with `changed:true` and, with `--full`, for
  `onRevoke` and the start after a reboot; with a proxy given by a DNS name it also covers that
  point. So far it was run only against the rig, up to the `rotate` step.
- **IPv6 through a proxy that supports it**, and UDP/ICMP over IPv6.
- HTTP proxies (`http://`) on a real server, Android versions other than 15, and phones other
  than this ZTE.

## Limitations

- arm64-v8a only.
- The app does not protect against a malicious root user or a compromised ADB host: both are
  trusted by design.

## Responsible use

This tool is meant for **devices you own and control**: test phones, QA labs, your own device
farm. Use it only with proxies you are allowed to use, and follow the terms of the services
you reach through it and the laws that apply to you. Do not install it on someone else's phone
or use it to hide who is behind traffic you are not entitled to send. The authors accept no
liability for misuse (see the license).

## License

MIT, see [LICENSE](LICENSE).

### Third-party

- **[tun2proxy](https://github.com/tun2proxy/tun2proxy)** v0.8.7, MIT License,
  Copyright (c) @ssrlive, B. Blechschmidt and contributors. It is compiled into
  `libtun2proxy.so` and ships inside the APK. Its license text is in
  [licenses/tun2proxy-LICENSE](licenses/tun2proxy-LICENSE). The class
  `com.github.shadowsocks.bg.Tun2proxy` keeps this package name because tun2proxy's JNI
  exports are bound to it.
- **The app icon** contains the Android robot. The Android robot is reproduced or modified
  from work created and shared by Google and used according to terms described in the
  [Creative Commons 3.0 Attribution License](https://creativecommons.org/licenses/by/3.0/).
