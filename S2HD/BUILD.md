# Building S2HD

The solution targets **.NET 10** (`net10.0`). Use the .NET 10 SDK or newer.

For the Android APK (arm64-v8a), see `../README-ANDROID.md` (`bash android/build-apk.sh`).

## Windows

Use Visual Studio

## Linux

Use VSCode or...:

```bash
dotnet restore S2HD.sln
dotnet build S2HD.sln -c Debug -p:Platform=x64
dotnet publish S2HD.csproj -c Release -r linux-x64 --self-contained true -p:Platform=x64
```