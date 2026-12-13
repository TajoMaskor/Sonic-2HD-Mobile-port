#!/usr/bin/env bash
# Build the Sonic 2 HD Android APK (package com.sonicorca.s2hd, arm64-v8a).
#
# Pipeline (no .NET Android workload / Gradle required, so the same script
# runs on a local aarch64 host with an Android-target clang and on a standard
# x86_64 Linux CI runner with the Android NDK installed):
#   1. dotnet build the game + SonicOrca.* libraries (net10.0, Release)
#   2. fetch the net10.0 Mono runtime pack for android-arm64 (NuGet)
#   3. build SDL2 2.32 for Android (video=android/EGL GLES, audio=OpenSLES/AAudio)
#      with CMake + clang (target aarch64-linux-android24; the NDK clang is
#      used automatically when ANDROID_NDK_HOME/a NDK under ANDROID_HOME exists)
#   4. build libmain.so — SDL_main host that embeds Mono and calls
#      S2HD.Program.Main
#   5. compile SDLActivity + MainActivity + TouchOverlayView, dex with d8
#   6. package with aapt2, align (tools/zipalign.py), sign with apksigner
#
# Tool resolution honouring the environment (all optional):
#   JAVA_HOME (or javac on PATH), ANDROID_HOME/ANDROID_SDK_ROOT (build-tools
#   aapt2/d8/apksigner), ANDROID_NDK_HOME (clang/ar for android24 arm64),
#   ANDROID_JAR (falls back to downloading the SDK platform android.jar).
# Output: dist/S2HD-android-arm64.apk. Set FORCE_REBUILD=1 to force SDL2 rebuild.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BUILD="$ROOT/.android-build"
DL="$BUILD/downloads"
WORK="$BUILD/work"
DIST="$ROOT/dist"
mkdir -p "$DL" "$WORK/lib/arm64-v8a" "$WORK/assets/managed" "$DIST" "$BUILD/sdl-build"

SDL_SRC="$DL/SDL2-src"
SDL_BUILD="$BUILD/build-sdl"

# --- Tool resolution (host-agnostic) ---------------------------------------
# JAVA_HOME: respect the environment (CI setup-java), else derive it from the
# javac on PATH, else fall back to conventional JDK locations.
if [ -z "${JAVA_HOME:-}" ]; then
  if command -v javac >/dev/null 2>&1; then
    JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
  elif [ -d /usr/lib/jvm/java-21-openjdk ]; then
    JAVA_HOME=/usr/lib/jvm/java-21-openjdk
  elif ls /usr/lib/jvm/*21* >/dev/null 2>&1; then
    JAVA_HOME="$(ls -d /usr/lib/jvm/*21* | sort -V | tail -n 1)"
  else
    echo "ERROR: JAVA_HOME not set and no javac on PATH" >&2; exit 1
  fi
fi
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"

# Android SDK build-tools (aapt2/d8/apksigner) when an SDK is present.
SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK_ROOT" ]; then
  for cand in "$HOME/.android/sdk" /usr/local/lib/android/sdk; do
    if [ -d "$cand/build-tools" ]; then SDK_ROOT="$cand"; break; fi
  done
fi
if [ -n "$SDK_ROOT" ]; then
  for bt in $(ls -d "$SDK_ROOT"/build-tools/*/ 2>/dev/null | sort -V); do
    export PATH="$bt:$PATH"
  done
fi

# Fail fast (instead of failing obscurely at the packaging step, after the
# expensive SDL build) when build-tools are expected but not resolvable.
for tool in dotnet curl unzip git cmake python3 javac d8 aapt2 apksigner keytool; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "ERROR: required tool '$tool' not found on PATH" >&2
    echo "       SDK_ROOT=${SDK_ROOT:-<unset>} JAVA_HOME=$JAVA_HOME" >&2
    echo "       Install the Android SDK build-tools (aapt2/d8/apksigner) or set ANDROID_HOME." >&2
    exit 1
  fi
done

# C compiler for aarch64-linux-android24: prefer the NDK clang when an NDK is
# installed; otherwise plain clang (correct only on hosts whose clang already
# targets Android, e.g. Termux — checked below).
CLANG="${CLANG:-clang}"
AR_BIN="${AR:-ar}"
NDK_ROOT="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$NDK_ROOT" ] && [ -n "$SDK_ROOT" ]; then
  NDK_ROOT="$(ls -d "$SDK_ROOT"/ndk/* 2>/dev/null | sort -V | tail -n 1)"
fi
if [ -n "$NDK_ROOT" ]; then
  # Host tag of the prebuilt toolchain dir varies (linux-x86_64 on CI
  # runners); pick the */bin that actually contains the target clang.
  NDK_BIN=""
  for cand in "$NDK_ROOT"/toolchains/llvm/prebuilt/*/bin; do
    if [ -x "$cand/aarch64-linux-android24-clang" ]; then NDK_BIN="$cand"; break; fi
  done
  if [ -z "$NDK_BIN" ]; then
    echo "ERROR: ANDROID_NDK_HOME=$NDK_ROOT does not contain toolchains/llvm/prebuilt/*/bin/aarch64-linux-android24-clang" >&2
    exit 1
  fi
  CLANG="$NDK_BIN/aarch64-linux-android24-clang"
  [ -x "$NDK_BIN/llvm-ar" ] && AR_BIN="$NDK_BIN/llvm-ar"
  echo "Using NDK clang: $CLANG (root: $NDK_ROOT)"
fi
# Plain host clang on a desktop CI runner (x86_64-*-linux-gnu) would silently
# build x86_64 Linux binaries and then fail linking -llog/-landroid; require
# an Android-target compiler explicitly unless the NDK clang was selected.
case "$($CLANG --print-target-triple 2>/dev/null || true)" in
  *android*) ;;
  *)
    echo "ERROR: '$CLANG' does not target Android ($($CLANG --print-target-triple 2>/dev/null));" >&2
    echo "       install the Android NDK and set ANDROID_NDK_HOME (or ANDROID_HOME with ndk/*)." >&2
    exit 1
    ;;
esac

# Resolve bare tool names to absolute paths before handing them to CMake:
# a bare "-DCMAKE_AR=ar" is mangled by CMake (in cross-compiling mode) into
# "<srcdir>/ar", which does not exist — this breaks a fresh SDL build
# whenever the plain-clang fallback (not the NDK path) is used.
case "$CLANG" in */*) ;; *) CLANG="$(command -v "$CLANG" || echo "$CLANG")" ;; esac
case "$AR_BIN" in */*) ;; *) AR_BIN="$(command -v "$AR_BIN" || echo "$AR_BIN")" ;; esac
RANLIB_BIN=""
for cand in "$(dirname "$CLANG")/llvm-ranlib" "$(dirname "$CLANG")/ranlib"; do
  if [ -x "$cand" ]; then RANLIB_BIN="$cand"; break; fi
done
[ -n "$RANLIB_BIN" ] || RANLIB_BIN="ranlib"
case "$RANLIB_BIN" in */*) ;; *) RANLIB_BIN="$(command -v "$RANLIB_BIN" || echo "$RANLIB_BIN")" ;; esac

# C++ compiler for SDL's Android HIDAPI glue (src/hidapi/android/hid.cpp).
# It must target Android just like $CLANG; prefer the clang++ next to it.
CXX="${CXX:-}"
if [ -z "$CXX" ]; then
  if [ -n "${NDK_BIN:-}" ] && [ -x "$NDK_BIN/aarch64-linux-android24-clang++" ]; then
    CXX="$NDK_BIN/aarch64-linux-android24-clang++"
  elif [ -x "$(dirname "$CLANG")/clang++" ]; then
    CXX="$(dirname "$CLANG")/clang++"
  else
    CXX="clang++"
  fi
fi
case "$CXX" in */*) ;; *) CXX="$(command -v "$CXX" || echo "$CXX")" ;; esac
case "$($CXX --print-target-triple 2>/dev/null || true)" in
  *android*) ;;
  *)
    echo "ERROR: C++ compiler '$CXX' does not target Android ($($CXX --print-target-triple 2>/dev/null));" >&2
    echo "       install the Android NDK and set ANDROID_NDK_HOME." >&2
    exit 1
    ;;
esac

# libc++ is shared by default in the NDK; SDL's HIDAPI C++ code needs it at
# runtime, so it has to be packaged into the APK's lib/<abi> directory.
LIBCXX_SHARED=""
for cand in \
  "${NDK_BIN:+$(dirname "$NDK_BIN")/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so}" \
  "$(dirname "$CXX")/../lib/libc++_shared.so" \
  "$(dirname "$CXX")/../sysroot/usr/lib/aarch64-linux-android/libc++_shared.so"; do
  if [ -n "$cand" ] && [ -f "$cand" ]; then LIBCXX_SHARED="$cand"; break; fi
done
if [ -z "$LIBCXX_SHARED" ]; then
  echo "ERROR: libc++_shared.so not found next to $CXX (needed by SDL HIDAPI)" >&2
  exit 1
fi
echo "Using C++ compiler: $CXX"
echo "Using libc++: $LIBCXX_SHARED"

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
"$CLANG" -c "$ROOT/android/native/sdl-shim/glshim.c" -o "$BUILD/glshim.o"
"$AR_BIN" rcs "$BUILD/libglshim.a" "$BUILD/glshim.o"
# SDL patch version floats with the 2.32.x branch; discover the built library.
sdl_lib_before="$(ls "$SDL_BUILD"/libSDL2.so.*.*.* 2>/dev/null | head -n 1 || true)"
if [ -z "$sdl_lib_before" ] || [ "${FORCE_REBUILD:-0}" = "1" ]; then
  if ! command -v ninja >/dev/null 2>&1; then
    echo "ERROR: required tool 'ninja' not found on PATH (needed to build SDL2)" >&2
    echo "       Debian/Ubuntu: sudo apt-get install -y ninja-build cmake" >&2
    exit 1
  fi
  # CMAKE_SYSTEM_* must describe the aarch64-Android target, not the build
  # host: on an x86_64 CI runner CMake would otherwise assume a native build
  # (x86_64 processor, CMAKE_CROSSCOMPILING=false) and try to *run* the
  # aarch64 test binaries it compiles for its ABI/feature checks.
  # CMAKE_POLICY_VERSION_MINIMUM keeps SDL 2.32 (cmake_minimum_required
  # 3.0...3.10) configurable with CMake >= 4 on newer images.
  cmake -S "$SDL_SRC" -B "$SDL_BUILD" -G Ninja \
    -DANDROID=ON \
    -DANDROID_NDK="$ROOT/android/native/sdl-shim/fake-ndk" \
    -DCMAKE_SYSTEM_NAME=Linux \
    -DCMAKE_SYSTEM_PROCESSOR=aarch64 \
    -DCMAKE_POLICY_VERSION_MINIMUM=3.5 \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_C_COMPILER="$CLANG" \
    -DCMAKE_CXX_COMPILER="$CXX" \
    -DCMAKE_AR="$AR_BIN" \
    -DCMAKE_RANLIB="$RANLIB_BIN" \
    -DSDL_SHARED=ON -DSDL_STATIC=OFF -DSDL_TESTS=OFF \
    -DSDL_VULKAN=OFF -DSDL_HIDAPI=ON -DSDL_OPENGLES=ON -DSDL_SYSTEM_ICONV=OFF \
    -DCMAKE_C_FLAGS="-I$ROOT/android/native/sdl-shim/include -I$JAVA_HOME/include -I$JAVA_HOME/include/linux" \
    -DCMAKE_CXX_FLAGS="-I$ROOT/android/native/sdl-shim/include -idirafter $SDL_SRC/src/video/khronos" \
    -DCMAKE_SHARED_LINKER_FLAGS="$BUILD/libglshim.a -Wl,-z,max-page-size=16384"
  cmake --build "$SDL_BUILD" -j"$(nproc 2>/dev/null || echo 4)"
fi
SDL_LIB="$(ls "$SDL_BUILD"/libSDL2.so.*.*.* | sort -V | tail -n 1)"
# The Java sources (org.libsdl.app.*) are compiled from the same SDL tree as
# the native library; make sure the HID JNI entry points SDLActivity.java
# declares actually exist in libSDL2.so (they are only built with SDL_HIDAPI).
if ! grep -aq "Java_org_libsdl_app_HIDDeviceManager_HIDDeviceRegisterCallback" "$SDL_LIB"; then
  echo "ERROR: $SDL_LIB has no HIDDeviceManager JNI symbols, but SDLActivity.java calls them." >&2
  echo "       The Java and native SDL layers are out of sync; rebuild with -DSDL_HIDAPI=ON." >&2
  exit 1
fi
echo "SDL2 JNI/HID symbols present in $SDL_LIB"
cp -f "$SDL_LIB" "$WORK/lib/arm64-v8a/libSDL2.so"
python3 "$ROOT/android/tools/patch_elf.py" "$WORK/lib/arm64-v8a/libSDL2.so"

echo "=== [4/8] libmain.so (Mono host, SDL_main) ==="
# -Wl,-z,max-page-size=16384: load segments must be 16 KiB aligned so the
# library can be mapped on Android devices with 16 KiB memory pages.
"$CLANG" -O2 -fPIC -shared "$ROOT/android/native/main.c" -o "$WORK/lib/arm64-v8a/libmain.so" \
  -I"$SDL_BUILD/include/SDL2" -I"$SDL_BUILD/include-config-release/SDL2" \
  -I"$SDL_BUILD/include" -I"$SDL_BUILD/include-config-release" \
  -L"$SDL_BUILD" -lSDL2 -llog -landroid -ldl -Wl,-z,max-page-size=16384
python3 "$ROOT/android/tools/patch_elf.py" "$WORK/lib/arm64-v8a/libmain.so"

# Mono runtime native libraries (loaded by soname from the APK lib dir)
for lib in libmonosgen-2.0.so libSystem.Native.so libSystem.Globalization.Native.so \
           libSystem.IO.Compression.Native.so libSystem.Security.Cryptography.Native.Android.so \
           libmono-component-debugger.so libmono-component-diagnostics_tracing.so \
           libmono-component-hot_reload.so libmono-component-marshal-ilgen.so; do
  cp -f "$MONO_PACK/native/$lib" "$WORK/lib/arm64-v8a/$lib"
done
# C++ runtime required by SDL's HIDAPI glue (hid.cpp)
cp -f "$LIBCXX_SHARED" "$WORK/lib/arm64-v8a/libc++_shared.so"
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

# Optional original game files staged by android/import-game-files.sh.
# They are copied to the app files folder by MainActivity on first launch.
rm -rf "$WORK/assets/game"
if [ -d "$ROOT/android/assets/game" ]; then
  mkdir -p "$WORK/assets/game"
  cp -R "$ROOT/android/assets/game/." "$WORK/assets/game/"
  # Desktop GLSL -> valid GLSL ES 300 (int literals in float contexts,
  # illegal uniform initializers); value-preserving, no visual change.
  if [ -d "$WORK/assets/game/shaders" ]; then
    python3 "$ROOT/android/tools/normalise_shaders.py" --quiet "$WORK/assets/game/shaders"
  fi
  echo "staged game assets: $(find "$WORK/assets/game" -type f | wc -l) file(s)"
fi

# Touch-control sprite sheet used by TouchOverlayView (D-pad base, golden
# direction ring, jump button, pause icon). Kept in assets so the Java code
# needs no generated R class.
if [ -f "$ROOT/android/touch_controls.png" ]; then
  cp -f "$ROOT/android/touch_controls.png" "$WORK/assets/touch_controls.png"
fi

echo "=== [6/8] Java: SDLActivity + MainActivity + touch overlay -> dex ==="
ANDROID_JAR="${ANDROID_JAR:-}"
if [ -z "$ANDROID_JAR" ]; then
  # NOTE: a device framework.jar contains no stub classes (only resources);
  # the real compile-time android.jar comes from the SDK platform package.
  ANDROID_JAR="$DL/android.jar"
  if [ ! -f "$ANDROID_JAR" ]; then
    curl -L -o "$DL/platform-35.zip" https://dl.google.com/android/repository/platform-35_r02.zip
    unzip -q -o "$DL/platform-35.zip" "android-35/android.jar" -d "$DL/platform35"
    cp "$DL/platform35/android-35/android.jar" "$ANDROID_JAR"
  fi
fi
if [ ! -f "$ANDROID_JAR" ]; then
  echo "ERROR: android.jar not found: $ANDROID_JAR" >&2
  echo "       Install platforms;android-35 in the SDK or unset ANDROID_JAR to download it." >&2
  exit 1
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
DATE = (1980, 1, 1, 0, 0, 0)
def entry(name, data, ctype, ext_attr=0o100644 << 16):
    zi = zipfile.ZipInfo(name, DATE)
    zi.compress_type = ctype
    zi.external_attr = ext_attr
    zi.create_system = 3  # unix
    return zi, data
with zipfile.ZipFile(base) as zin, zipfile.ZipFile(out, "w") as zout:
    for info in zin.infolist():
        data = zin.read(info.filename)
        # resources.arsc MUST be stored uncompressed: with targetSdk >= 30
        # (R / Android 11+) the package manager rejects a compressed one with
        # INSTALL_PARSE_FAILED_RESOURCES_ARSC_COMPRESSED ("App not installed").
        ctype = zipfile.ZIP_STORED if info.filename == "resources.arsc" else info.compress_type
        zi, data = entry(info.filename, data, ctype, info.external_attr)
        zout.writestr(zi, data)
    with open(dex, "rb") as fh:
        zi, data = entry("classes.dex", fh.read(), zipfile.ZIP_DEFLATED)
        zout.writestr(zi, data)
    # Native libraries are stored uncompressed so they can be page-aligned
    # and mmapped directly (and so the loader sees 16 KiB-aligned ELF).
    libdir = os.path.join(libdir, "arm64-v8a")
    for name in sorted(os.listdir(libdir)):
        with open(os.path.join(libdir, name), "rb") as fh:
            zi, data = entry(f"lib/arm64-v8a/{name}", fh.read(), zipfile.ZIP_STORED)
            zout.writestr(zi, data)
print("unsigned apk written:", out)
PY

python3 "$ROOT/android/tools/zipalign.py" -p 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"

echo "=== [8/8] sign + verify ==="
# Stable signing key: the checked-in debug keystore is the same on every
# build, so an APK can be installed as an update over a previous one.
# (A freshly generated key per CI run makes Android refuse the update with
# "App not installed" / INSTALL_FAILED_UPDATE_INCOMPATIBLE.)
KEYSTORE="${KEYSTORE:-$ROOT/android/debug.keystore}"
KS_ALIAS="${KS_ALIAS:-androiddebugkey}"
KS_PASS="${KS_PASS:-android}"
KEY_PASS="${KEY_PASS:-android}"
if [ ! -f "$KEYSTORE" ]; then
  echo "Generating debug keystore at $KEYSTORE (first run only)"
  keytool -genkeypair -keystore "$KEYSTORE" -alias "$KS_ALIAS" -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass "$KS_PASS" -keypass "$KEY_PASS" \
    -dname "CN=Android Debug,O=Android,C=US"
fi
OUT_APK="$DIST/S2HD-android-arm64.apk"
# v1 (JAR) is kept for maximum installer compatibility; v2/v3 are what
# Android 7+/9+ actually verify.
apksigner sign --ks "$KEYSTORE" --ks-key-alias "$KS_ALIAS" \
  --ks-pass "pass:$KS_PASS" --key-pass "pass:$KEY_PASS" \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --out "$OUT_APK" "$WORK/aligned.apk"

echo "--- apk signature schemes ---"
apksigner verify --verbose --print-certs "$OUT_APK" | grep -E "Verifies|Verified using|Signer: certificate" | head -n 8

echo "--- zip layout (install-critical) ---"
# NOTE: the data offset must be computed from the LOCAL header, not from
# ZipInfo.extra: apksigner re-pads local headers for alignment after
# zipalign (e.g. it adds padding to a stored entry and removes padding
# elsewhere), so the central-directory extra length can differ from the
# local one. The signed APK itself is correctly aligned.
python3 - "$OUT_APK" <<'PY'
import struct, sys, zipfile
apk = sys.argv[1]

def local_layout(fh, info):
    fh.seek(info.header_offset)
    hdr = fh.read(30)
    (sig, _ver, _flags, _comp, _t, _d, _crc, _cs, _us,
     name_len, extra_len) = struct.unpack("<IHHHHHIIIHH", hdr)
    assert sig == 0x04034B50, f"{info.filename}: bad local header signature"
    name = fh.read(name_len).decode("utf-8", "replace")
    assert name == info.filename, f"{info.filename}: local/central name mismatch ({name})"
    return info.header_offset + 30 + name_len + extra_len

with zipfile.ZipFile(apk) as z, open(apk, "rb") as fh:
    for info in z.infolist():
        is_lib = info.filename.startswith("lib/") and info.filename.endswith(".so")
        if not is_lib and info.filename != "resources.arsc":
            continue
        off = local_layout(fh, info)
        assert info.compress_type == zipfile.ZIP_STORED, f"{info.filename} is compressed"
        if is_lib:
            assert off % 16384 == 0, f"{info.filename} not 16 KiB aligned (offset {off})"
            print(f"{info.filename}: stored, offset {off} (16 KiB aligned)")
        else:
            assert off % 4 == 0, f"resources.arsc not 4-byte aligned (offset {off})"
            print(f"resources.arsc: stored, offset {off} (4-byte aligned)")
PY

echo "--- ELF load alignment (16 KiB page support) ---"
for so in "$WORK"/lib/arm64-v8a/*.so; do
  # PT_LOAD p_align is at byte offset 8 of each 56-byte program header.
  python3 - "$so" <<'PY'
import struct, sys
p = sys.argv[1]
with open(p, "rb") as fh:
    d = fh.read()
assert d[:4] == b"\x7fELF" and d[4] == 2 and d[5] == 1, f"{p}: not ELF64 LE"
phoff = struct.unpack_from("<Q", d, 32)[0]
phentsize = struct.unpack_from("<H", d, 54)[0]
phnum = struct.unpack_from("<H", d, 56)[0]
aligns = [struct.unpack_from("<Q", d, phoff + i * phentsize + 48)[0]
          for i in range(phnum)
          if struct.unpack_from("<I", d, phoff + i * phentsize)[0] == 1]
assert aligns and min(aligns) >= 0x4000, f"{p}: PT_LOAD alignment {aligns} < 16 KiB"
PY
done
echo "all native libraries are 16 KiB-page compatible"

echo "APK: $OUT_APK ($(du -h "$OUT_APK" | cut -f1))"
aapt2 dump badging "$OUT_APK" | head -n 12
unzip -l "$OUT_APK" | grep -E "lib/arm64-v8a|classes.dex|AndroidManifest|resources.arsc" | head -n 20
