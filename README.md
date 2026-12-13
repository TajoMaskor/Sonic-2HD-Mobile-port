# S2HD + SonicOrca — Android port

Desktop/Android source tree for Sonic 2 HD based on the
[SonicOrcaModding/S2HD](https://github.com/SonicOrcaModding/S2HD) and
[SonicOrcaModding/SonicOrca](https://github.com/SonicOrcaModding/SonicOrca)
repositories (including `SonicOrca.Common`, `SonicOrca.Drawing`,
`SonicOrca.Resources`, `SonicOrca.SDL2`, now vendored as sibling folders).

* Target framework: **.NET 10** (`net10.0`)
* Android APK: **arm64-v8a**, landscape, OpenGL ES 3, touch controls —
  see [README-ANDROID.md](README-ANDROID.md) for build instructions,
  the game-files folder layout, and the port notes.

```bash
# Desktop (any OS with the .NET 10 SDK)
dotnet build S2HD/S2HD.csproj -c Release

# Android APK (see README-ANDROID.md for host requirements)
bash android/build-apk.sh
# -> dist/S2HD-android-arm64.apk
```
