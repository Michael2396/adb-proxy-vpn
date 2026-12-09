#!/bin/zsh
# Этап 1: собирает tun2proxy (Rust) в libtun2proxy.so для arm64-v8a
# и кладёт его в app/src/main/jniLibs/arm64-v8a/ — оттуда Gradle упакует .so в APK.
set -euo pipefail
ROOT="${0:A:h:h}"
[[ -f "$ROOT/env.sh" ]] || { print "нет env.sh: cp env.sh.example env.sh и впишите свои пути"; exit 1; }
source "$ROOT/env.sh"

# Исходники tun2proxy в репозиторий не входят: при первом запуске скачиваем ровно тег v0.8.7
# (с ним проверен JNI-интерфейс com.github.shadowsocks.bg.Tun2proxy).
TUN2PROXY_TAG=v0.8.7
if [[ ! -d "$ROOT/third_party/tun2proxy" ]]; then
  git clone --depth 1 --branch "$TUN2PROXY_TAG" https://github.com/tun2proxy/tun2proxy.git \
    "$ROOT/third_party/tun2proxy"
fi
cd "$ROOT/third_party/tun2proxy"
have=$(git describe --tags 2>/dev/null || echo unknown)
[[ "$have" == "$TUN2PROXY_TAG" ]] || { print "third_party/tun2proxy: $have, нужен $TUN2PROXY_TAG"; exit 1; }
# -t arm64-v8a : единственный ABI (ТЗ)
# -P 26        : API level = minSdk, чтобы .so не требовал функций новее Android 8
# -o ...       : cargo-ndk сам создаст подпапку arm64-v8a/ и скопирует туда .so
# --lib        : собираем только библиотеку, без CLI-бинарников
# Без --locked: в репозитории tun2proxy нет Cargo.lock, поэтому версии его зависимостей
#                cargo выбирает при сборке (закреплён только сам тег tun2proxy).
cargo ndk -t arm64-v8a -P 26 -o "$ROOT/app/src/main/jniLibs" build --release --lib

ls -lh "$ROOT/app/src/main/jniLibs/arm64-v8a/"
