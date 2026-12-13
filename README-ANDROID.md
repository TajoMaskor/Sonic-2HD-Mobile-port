# Sonic 2 HD — Android port

Mobile build of [S2HD](https://github.com/SonicOrcaModding/S2HD) on top of the
[SonicOrca](https://github.com/SonicOrcaModding/SonicOrca) engine family
(`SonicOrca`, `SonicOrca.Common`, `SonicOrca.Drawing`, `SonicOrca.Resources`,
`SonicOrca.SDL2` — all vendored as sibling directories in this repository).

* Package: `com.sonicorca.s2hd`
* ABI: **arm64-v8a only**, minSdk 24, targetSdk 35
* Orientation: **landscape hard lock**, edge-to-edge **immersive fullscreen**
  (status/navigation bars hidden; locked in the manifest and re-applied by
  the activity on start, resume and configuration changes)
* Managed runtime: **.NET 10** (`net10.0`), embedded Mono VM
  (Microsoft.NETCore.App.Runtime.Mono android-arm64 10.0.0)
* Native: SDL2 2.32 (Android video/EGL OpenGL ES, OpenSLES/AAudio audio,
  Android joystick/haptic/sensor drivers), `libmain.so` Mono host

## Repository layout

```
S2HD/                  game (S2HD.csproj, S2HD/, SonicOrca/ game context)
SonicOrca/             engine core      (formerly external/SonicOrca)
SonicOrca.Common/      common helpers
SonicOrca.Drawing/     renderers (OpenTK)
SonicOrca.Resources/   .dat (SORF) resource files
SonicOrca.SDL2/        SDL2 platform: window (OpenGL ES), audio, input/touch
android/               Android app: Java activity, touch overlay, libmain.c,
                       manifest, SDL2 build shims, tools, build-apk.sh,
                       import-game-files.sh (original PC assets)
.android-build/        build cache (downloads, SDL2 build, work dir) — git-ignored
dist/                  built APK (git-ignored)
```

## Building the APK

Requirements on the build machine (the port was originally built on a
Termux aarch64/Android host and is also built by GitHub Actions on a
standard x86_64 Linux runner — `android/build-apk.sh` resolves all tools
from the environment: `JAVA_HOME`, `ANDROID_HOME`/`ANDROID_SDK_ROOT`
build-tools, `ANDROID_NDK_HOME`, `ANDROID_JAR`):

* .NET 10 SDK
* JDK 21, `aapt2`, `d8`, `apksigner` (Android SDK build-tools, or the
  local equivalents on the Termux host)
* `cmake`, `ninja`, `git`, `curl`, `zip`, `unzip`, and a clang targeting
  `aarch64-linux-android24` — either the Android NDK clang (CI) or the
  host clang on Termux

### GitHub Actions

`.github/workflows/build-android-apk.yml` runs on every `push` and on
manual `workflow_dispatch`: it sets up JDK 21 + .NET 10 + Android SDK
(platform 35, build-tools 35.0.0, NDK 27), runs
`bash android/build-apk.sh`, verifies the result with `apksigner`/`aapt2`,
and uploads `dist/S2HD-android-arm64.apk` as the
`S2HD-android-arm64-apk` Actions artifact (30 days).

```bash
bash android/build-apk.sh
```

The script is fully reproducible from a clean checkout; it downloads the
Mono runtime pack (NuGet), SDL2 2.32 sources, and the Android 35
`android.jar` into `.android-build/downloads/` on first run, then:

1. `dotnet build S2HD/S2HD.csproj -c Release` (net10.0)
2. CMake-builds `libSDL2.so` for Android (see `android/native/sdl-shim/` for
   the two tiny local shims the host build needs: GLES1 header forwarding to
   GLES2 for SDL's ES1 renderer — unused by the game — and a cpu-features
   stub for `ANDROID_NDK` in SDL's CMake)
3. builds `libmain.so` (`android/native/main.c`): `SDL_main` → embeds Mono →
   invokes `S2HD.Program.Main`
4. compiles `org.libsdl.app.*` (SDLActivity from the SDL2 sources) +
   `com.sonicorca.s2hd.MainActivity`/`TouchOverlayView`, dexes with `d8`
5. packages with `aapt2`, aligns (`android/tools/zipalign.py` — a small
   self-contained replacement that keeps `resources.arsc` uncompressed and
   page-aligns the native libraries), signs with `apksigner`
   (v1 + v2 + v3; key: the checked-in debug keystore
   `android/debug.keystore`, so every build has the same signature and can
   be installed as an update)

Output: **`dist/S2HD-android-arm64.apk`**

## Installing

* Requires an **arm64-v8a** device (64-bit ARM) with Android 7.0+ (API 24).
* If an older build signed with a different key is already installed,
  uninstall it once (`adb uninstall com.sonicorca.s2hd` or Android settings);
  after that, updates install normally because the signing key is stable.
* The APK is signed with a debug key, not suitable for Play Store upload.
* `resources.arsc` is stored uncompressed (Android 11+ refuses a compressed
  one) and all `.so` files are 16 KiB-page aligned (Android 15 devices with
  16 KiB pages).

## Game files and troubleshooting

The APK does not contain the original game data. Copy the Sonic 2 HD
release files to the app's external files folder:

```
/sdcard/Android/data/com.sonicorca.s2hd/files/S2HD/
  data/      *.dat resource files
  shaders/   *.shader files
```

If they are missing, the app shows a dialog with this path (and the folders
it searched) instead of closing silently.

Startup and runtime logs go to logcat:

```bash
adb logcat -s S2HD S2HD-Native SDL Mono
```

* `S2HD-Native` — Mono/assembly/SDL host initialisation (`libmain.so`)
* `S2HD` — managed game code, including OpenGL/GLSL versions and exceptions

Fatal errors are also shown as a dialog on the device. A debug keystore
(`android/debug.keystore`) is checked in so every build has the same
signature; if an app signed with another key is already installed,
uninstall it once.

ELF note: host-built libraries record versioned sonames/RUNPATH from the
build host; `android/tools/patch_elf.py` rewrites them to the plain sonames
used inside an APK (`libGLESv2.so`, `libSDL2.so`, …).

## Game resource files (required, not included)

The original game's assets are **not** in this repository and **not** in the
APK: the SonicOrca/S2HD source repositories contain code only (no
`data/*.dat`, no `shaders/*.shader`, no sprites/levels/HUD). The files ship
with the PC release of Sonic 2 HD.

They are deployed to:

```
/storage/emulated/0/Android/data/com.sonicorca.s2hd/files/S2HD/
├── data/       ← *.dat resource files (SORF archives) from the original release
├── mods/       ← optional mod *.dat files
└── shaders/    ← *.shader files from the original release
```

On first launch `MainActivity` creates this skeleton (with a README.txt) if it
is missing. The same location is used via the `S2HD_DATA_DIR` environment
variable set by the native host, plus the internal `files/S2HD` folder.

### Automated import instead of manual copying

`android/import-game-files.sh` finds a PC release folder or archive, validates
every `.dat` by its `SORF` magic, copies `data/*.dat`, `mods/*.dat` and
`shaders/**`, and can pack loose asset trees with the engine's own
`ResourceFile` writer:

```bash
# direct deployment into the app files folder (when the shell can write it)
android/import-game-files.sh --from /path/to/Sonic2HD

# or stage into the APK: files are packaged in assets/game and copied to the
# app files folder automatically on first launch (never overwriting user files)
android/import-game-files.sh --from /path/to/Sonic2HD.zip --stage
bash android/build-apk.sh

# report only
android/import-game-files.sh --from /path/to/Sonic2HD --list

# pack loose <name>/sonicorca asset directories into <name>.dat
android/import-game-files.sh --from /path/to/assets --pack-loose
```

Without `--from` the script searches `S2HD_PC_DIR`, `~/storage/downloads`,
shared Downloads, `~/tmp` and the repository. Shaders are also taken from a
local SonicOrca checkout (`S2HD_SONICORCA_SRC`) when present.

`IntelOrca/SonicOrca` no longer exists on GitHub; the maintained source is
`SonicOrcaModding/SonicOrca` (vendored here as `SonicOrca/`). It contains no
game assets, so a PC release is required for `data/*.dat` and `shaders/`.

Without `data/*.dat` or `shaders/*.shader` the app shows a dialog listing the
folders it searched instead of failing later.

## Controls

* **Touch overlay** (drawn over the game, sprites from
  `android/touch_controls.png`): large analogue D-pad (bottom-left, eight
  directions while sliding), **A** = jump/confirm and **B** =
  secondary action/menu back (bottom-right), **pause/start** (top-right).
  One `TouchOverlayView` tracks every finger by
  pointer id, ORs their button masks and sends only the changed bits to SDL
  (`SDLActivity.onNativeKeyDown/Up`), so several controls can be held at once
  and a lifted finger can never leave a key stuck. The gear next to pause
  opens size / opacity / visibility settings (stored in SharedPreferences).
  `SDL2InputContext` no longer duplicates the touch mapping; physical pads and
  keyboards work as before.
* **Android Back** is forwarded to the game as Escape: it leaves a menu or
  submenu, closes the pause menu (resuming the game) and opens the pause menu
  from a level.
* **Physical gamepad / keyboard**: SDL game-controller and keyboard input are
  unchanged from desktop.
* Fullscreen toggle and other desktop keys keep their original bindings.

## Android-specific code changes

* `android/java/com/sonics2hd/MainActivity` — landscape hard lock (manifest +
  re-applied on start/resume/configuration change), Android Back forwarded to
  the game as Escape, and
  immersive sticky fullscreen (`WindowInsetsController` on Android 11+,
  `SYSTEM_UI_FLAG_*` fallback), drawing under the display cutout and
  re-applying the flags whenever the window regains focus.
* `SonicOrca.SDL2/SDL2WindowContext` — OpenGL **ES 3.0** context attributes,
  fullscreen window at real display size, no `SDL_SetWindowSize`/resize.
  On Android the window is always `SDL_WINDOW_FULLSCREEN_DESKTOP`; the
  desktop "windowed" setting is ignored so SDL can never re-show the system
  bars. OpenTK is loaded via `SDL_GL_GetProcAddress` without desktop
  `Toolkit.Init`.
* `S2HDSonicOrcaGameContext` — the 1920×1080 canvas is blitted with a
  uniform aspect-preserving scale, centred in the real drawable. It is never
  stretched or cropped, so the HUD always stays on screen; leftover space on
  non-16:9 displays is black letterbox.
* `SonicOrca.SDL2/GLShader` — desktop GLSL → **GLSL ES 3.00** conversion
  (`attribute→in`, `varying→in/out`, `texture2D→texture`,
  `gl_FragColor→pc_fragColor` + explicit out, `#version 300 es`).
* `SonicOrca.SDL2/GLVertexArray`, `GLVertexBuffer`, `QuadIndexBuffer` —
  `GL_QUADS` does not exist in GLES: quads are emitted as two triangles via a
  cached per-VAO index buffer.
* `GLTexture`/`GLGraphicsContext` — no S3TC upload, no `glGetTexImage`, no
  `glPolygonMode`, BGRA→RGBA conversion on Android.
* `SDL2InputContext` — touch overlay zones → gamepad/keyboard (above).
* `S2HD.Program` — Android user-data dir (`files/S2HD-user`), data-root
  search paths, single-instance mutex skipped on Android, OpenGL ES 3.x
  accepted by the version check.
* `S2HDSonicOrcaGameContext`, `OrcaShader` — resource/shader lookup in the
  candidate roots above instead of the (read-only) APK directory.
* `ScreenshotRenderer` — no-op on Android (System.Drawing unsupported).
* All projects: `net8.0 → net10.0`, package references bumped to 10.0.0.

## Known limitations

* Verified by building the APK and by running the embedded Mono host against
  `S2HD.Program.Main` on the build device (managed assemblies load, SDL
  platform init path executes, failures are handled). On-device install/run
  was not possible from the build sandbox (no permission to `pm install`
  as an unprivileged app); first real-device run should be checked with
  `adb logcat -s S2HD S2HD-Native SDL`.
* The original S2HD **H.264 credits film** does not play (pre-existing
  upstream limitation, Accord.Video.FFMPEG is Windows-era).
* 1920×1080 internal framebuffer is kept from desktop for visual parity;
  lower-end GPUs may want `graphics/max_performance` tuning in `sonicorca.cfg`.
