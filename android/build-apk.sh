#!/usr/bin/env bash
# Build the Sonic 2 HD Android APK (package com.sonicorca.s2hd, arm64-v8a).
#
# Pipeline (no .NET Android workload / Gradle required — the host here is a
# Termux aarch64 device, for which the official workload is unavailable):
#   1. dotnet build the game + SonicOrca.* libraries (net10.0, Release)
#   2. fetch the net10.0 Mono runtime pack for android-arm64 (NuGet)
#   3. build SDL2 2.32 for Android (video=android/EGL GLES, audio=OpenSLES/AAudio)
#      with CMake + Termux clang (target aarch64-linux-android24)
#   4. build libmain.so — SDL_main host that embeds Mono and calls
#      S2HD.Program.Main
#   5. compile SDLActivity + MainActivity + TouchOverlayView, dex with d8
#   6. package with aapt2, align (tools/zipalign.py), sign with apksigner
#
# Output: dist/S2HD-android-arm64.apk (also copied to ~/storage/downloads
# when that directory exists). Set FORCE_REBUILD=1 to force SDL2 rebuild.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BUILD="$ROOT/.android-build"
DL="$BUILD/downloads"
WORK="$BUILD/work"
DIST="$ROOT/dist"
mkdir -p "$DL" "$WORK/lib/arm64-v8a" "$WORK/assets/managed" "$DIST" "$BUILD/sdl-build"

export JAVA_HOME="${JAVA_HOME:-$PREFIX/lib/jvm/java-21-openjdk}"
SDL_SRC="$DL/SDL2-src"
SDL_BUILD="$BUILD/build-sdl"

echo "=== [1/8] dotnet build (net10.0, Release) ==="
dotnet build "$ROOT/S2HD/S2HD.csproj" -c Release -p:Platform=x64
APP_BIN="$ROOT/S2HD/bin/x64/Release"

echo "=== [2/8] Mono runtime pack (net10.0, android-arm64) ==="
MONO_PACK="$DL/mono-pack/runtimes/android-arm64"
if [ ! -f "$MONO_PACK/native/libmonosgen-2.0.so" ]; then
  curl -L -o "$DL/mono-android-arm64.nupkg" \
    https://api.nuget.org/v3-flatcontainer/microsoft.netcore.app.runtime.mono.android-arm64/10.0.0/microsoft.netcore.app.runtime.mono.android-arm64.10.0.0.nupkg
  unzip -q -o "$DL/mono-android-arm64.nupkg" -d "$DL/mono-pack"
fi

echo "=== [3/8] SDL2 for Android arm64-v8a ==="
if [ ! -d "$SDL_SRC" ]; then
  git clone --depth 1 --branch release-2.32.x https://github.com/libsdl-org/SDL.git "$SDL_SRC"
fi
# Local stub for the one NDK source file SDL's CMake expects (cpu-features).
clang -c "$ROOT/android/native/sdl-shim/glshim.c" -o "$BUILD/glshim.o"
ar rcs "$BUILD/libglshim.a" "$BUILD/glshim.o"
if [ ! -f "$SDL_BUILD/libSDL2.so.2.32.11" ] || [ "${FORCE_REBUILD:-0}" = "1" ]; then
  cmake -S "$SDL_SRC" -B "$SDL_BUILD" -G Ninja \
    -DANDROID=ON \
    -DANDROID_NDK="$ROOT/android/native/sdl-shim/fake-ndk" \
    -DCMAKE_BUILD_TYPE=Release \
    -DSDL_SHARED=ON -DSDL_STATIC=OFF -DSDL_TESTS=OFF \
    -DSDL_VULKAN=OFF -DSDL_HIDAPI=OFF -DSDL_OPENGLES=ON -DSDL_SYSTEM_ICONV=OFF \
    -DCMAKE_C_FLAGS="-I$ROOT/android/native/sdl-shim/include -I$JAVA_HOME/include -I$JAVA_HOME/include/linux" \
    -DCMAKE_SHARED_LINKER_FLAGS="$BUILD/libglshim.a"
  cmake --build "$SDL_BUILD" -j4
fi
cp -f "$SDL_BUILD/libSDL2.so.2.32.11" "$WORK/lib/arm64-v8a/libSDL2.so"
python3 "$ROOT/android/tools/patch_elf.py" "$WORK/lib/arm64-v8a/libSDL2.so"

echo "=== [4/8] libmain.so (Mono host, SDL_main) ==="
clang -O2 -fPIC -shared "$ROOT/android/native/main.c" -o "$WORK/lib/arm64-v8a/libmain.so" \
  -I"$SDL_BUILD/include/SDL2" -I"$SDL_BUILD/include-config-release/SDL2" \
  -I"$SDL_BUILD/include" -I"$SDL_BUILD/include-config-release" \
  -L"$SDL_BUILD" -lSDL2 -llog -landroid -ldl
python3 "$ROOT/android/tools/patch_elf.py" "$WORK/lib/arm64-v8a/libmain.so"

# Mono runtime native libraries (loaded by soname from the APK lib dir)
for lib in libmonosgen-2.0.so libSystem.Native.so libSystem.Globalization.Native.so \
           libSystem.IO.Compression.Native.so libSystem.Security.Cryptography.Native.Android.so \
           libmono-component-debugger.so libmono-component-diagnostics_tracing.so \
           libmono-component-hot_reload.so libmono-component-marshal-ilgen.so; do
  cp -f "$MONO_PACK/native/$lib" "$WORK/lib/arm64-v8a/$lib"
done
python3 "$ROOT/android/tools/patch_elf.py" "$WORK"/lib/arm64-v8a/*.so

echo "=== [5/8] managed assemblies -> assets/managed ==="
rm -rf "$WORK/assets/managed" && mkdir -p "$WORK/assets/managed"
cp "$MONO_PACK/lib/net10.0/"*.dll "$WORK/assets/managed/"
cp "$MONO_PACK/native/System.Private.CoreLib.dll" "$WORK/assets/managed/"
# Game + SonicOrca.* + OpenTK + package assemblies from the dotnet build output
for dll in "$APP_BIN"/*.dll; do
  cp -f "$dll" "$WORK/assets/managed/"
done
echo "managed assets: $(ls "$WORK/assets/managed" | wc -l) dlls"

echo "=== [6/8] Java: SDLActivity + MainActivity + touch overlay -> dex ==="
ANDROID_JAR="${ANDROID_JAR:-}"
if [ -z "$ANDROID_JAR" ]; then
  # NOTE: /system/framework/framework.jar on modern Android contains no
  # stub classes (only resources); the real compile-time android.jar comes
  # from the SDK platform package.
  ANDROID_JAR="$DL/android.jar"
  if [ ! -f "$ANDROID_JAR" ]; then
    curl -L -o "$DL/platform-35.zip" https://dl.google.com/android/repository/platform-35_r02.zip
    unzip -q -o "$DL/platform-35.zip" "android-35/android.jar" -d "$DL/platform35"
    cp "$DL/platform35/android-35/android.jar" "$ANDROID_JAR"
  fi
fi
echo "android.jar: $ANDROID_JAR"
rm -rf "$WORK/classes" && mkdir -p "$WORK/classes"
# shellcheck disable=SC2046
javac -source 17 -target 17 -cp "$ANDROID_JAR" -d "$WORK/classes" \
  "$SDL_SRC"/android-project/app/src/main/java/org/libsdl/app/*.java \
  "$ROOT"/android/java/com/sonics2hd/*.java
mkdir -p "$WORK/dex"
d8 --release --min-api 24 --lib "$ANDROID_JAR" --output "$WORK/dex" $(find "$WORK/classes" -name '*.class')

echo "=== [7/8] aapt2 package + align ==="
aapt2 compile --dir "$ROOT/android/res" -o "$WORK/res.zip"
aapt2 link -o "$WORK/base.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$ROOT/android/AndroidManifest.xml" \
  --min-sdk-version 24 --target-sdk-version 35 \
  -A "$WORK/assets" \
  "$WORK/res.zip"

python3 - "$WORK/base.apk" "$WORK/unsigned.apk" "$WORK/dex/classes.dex" "$WORK/lib" <<'PY'
import sys, zipfile, os
base, out, dex, libdir = sys.argv[1:5]
with zipfile.ZipFile(base) as zin, zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as zout:
    for info in zin.infolist():
        zout.writestr(info.filename, zin.read(info.filename))
    zout.write(dex, "classes.dex")
    for name in sorted(os.listdir(os.path.join(libdir, "arm64-v8a"))):
        zout.write(os.path.join(libdir, "arm64-v8a", name), f"lib/arm64-v8a/{name}")
print("unsigned apk written:", out)
PY

python3 "$ROOT/android/tools/zipalign.py" 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"

echo "=== [8/8] sign + verify ==="
KEYSTORE="$BUILD/debug.keystore"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -keystore "$KEYSTORE" -alias androiddebugkey -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass android -keypass android \
    -dname "CN=Android Debug,O=Android,C=US"
fi
OUT_APK="$DIST/S2HD-android-arm64.apk"
apksigner sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
  --out "$OUT_APK" "$WORK/aligned.apk"
apksigner verify --print-certs "$OUT_APK" | head -n 5
if [ -d "$HOME/storage/downloads" ]; then
  cp -f "$OUT_APK" "$HOME/storage/downloads/S2HD-android-arm64.apk"
  echo "also copied to ~/storage/downloads/S2HD-android-arm64.apk"
fi
echo "APK: $OUT_APK ($(du -h "$OUT_APK" | cut -f1))"
aapt2 dump badging "$OUT_APK" | head -n 12
unzip -l "$OUT_APK" | grep -E "lib/arm64-v8a|classes.dex|AndroidManifest|resources.arsc" | head -n 20
