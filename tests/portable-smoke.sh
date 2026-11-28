#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p build/portable
out="$PWD/build/portable"
cpp=app/src/main/cpp
java=app/src/main/java/dev/magicvoice/local
rb=third_party/rubberband-4.0.0
jdk=${JAVA_HOME:-$(dirname "$(dirname "$(command -v javac)")")}
flags=(-std=c++17 -O2 -Wall -Wextra -pthread -fPIC -fvisibility=hidden)
clang++ "${flags[@]}" -shared -I"$rb" \
  -Wl,--version-script="$cpp/rc1/exports.map",--no-undefined,-soname,libmagicvoice_rc1.so \
  "$cpp/rc1/"{magicvoice_c.cpp,processor.cpp,playout.cpp} "$rb/single/RubberBandSingle.cpp" \
  -o "$out/libmagicvoice_rc1.so"
clang++ "${flags[@]}" -I"$jdk/include" -I"$jdk/include/linux" -shared \
  -Wl,--no-undefined,-soname,libmagicvoice_jni.so "$cpp/jni.cpp" \
  -L"$out" -lmagicvoice_rc1 -o "$out/libmagicvoice_jni.so"
javac -d "$out" "$java/"{NativeEngine,WavSink,Threading}.java tests/PortableSmoke.java
LD_LIBRARY_PATH="$out${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" \
  java -Djava.library.path="$out" -cp "$out" dev.magicvoice.local.PortableSmoke
