#!/bin/zsh
# Stage 1: builds tun2proxy (Rust) into libtun2proxy.so for arm64-v8a
# and puts it into app/src/main/jniLibs/arm64-v8a/ - from there Gradle packs the .so into the APK.
set -euo pipefail
ROOT="${0:A:h:h}"
[[ -f "$ROOT/env.sh" ]] || { print "no env.sh: cp env.sh.example env.sh and fill in your paths"; exit 1; }
source "$ROOT/env.sh"

# The tun2proxy sources are not in the repository: on the first run we download exactly the tag v0.8.7
# (the JNI interface com.github.shadowsocks.bg.Tun2proxy was checked with it).
TUN2PROXY_TAG=v0.8.7
if [[ ! -d "$ROOT/third_party/tun2proxy" ]]; then
  git clone --depth 1 --branch "$TUN2PROXY_TAG" https://github.com/tun2proxy/tun2proxy.git \
    "$ROOT/third_party/tun2proxy"
fi
cd "$ROOT/third_party/tun2proxy"
have=$(git describe --tags 2>/dev/null || echo unknown)
[[ "$have" == "$TUN2PROXY_TAG" ]] || { print "third_party/tun2proxy: $have, need $TUN2PROXY_TAG"; exit 1; }
# -t arm64-v8a : the only ABI (spec)
# -P 26        : API level = minSdk, so the .so does not need functions newer than Android 8
# -o ...       : cargo-ndk creates the arm64-v8a/ subfolder itself and copies the .so there
# --lib        : build only the library, without CLI binaries
# No --locked: the tun2proxy repository has no Cargo.lock, so cargo picks the versions
#                of its dependencies at build time (only the tun2proxy tag itself is pinned).
cargo ndk -t arm64-v8a -P 26 -o "$ROOT/app/src/main/jniLibs" build --release --lib

ls -lh "$ROOT/app/src/main/jniLibs/arm64-v8a/"
