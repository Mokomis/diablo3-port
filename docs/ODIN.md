# D3 Odin test build 2

Based on Desm0nt Diablo III Mobile v0.2.27 at 7ee11fb. The separate application ID is `org.diablo3.odin`. This app uses the same installed game data under `Download/Diablo3Mobile` and the same shared logs and export location. Active saves, preferences and driver caches live in each app's private storage. Finish a session before switching apps. Avoid overwriting exported saves.

## Native 1080p

On the first game start with a 1920 × 1080 display, revision 2 enables docked mode, native resolution and the 120 FPS limit. It disables dynamic resolution and upscaling to keep the 3D render target fixed. The forced 4:3 option switches to the normal 16:9 view. Subsequent changes in Settings persist. To return to 900p, clear Native screen resolution, choose Docked, save and restart. There is no need to uninstall or downgrade.

## Frame rate

D3 Odin defaults to 120 FPS. The gear menu offers 30, 60 and 120 under Frame rate limit. Save applies the limit live. Choose 60 if actor movement looks uneven, actions run at the wrong speed, or the device gets hot. The simulation, animation timing and native renderer are unchanged. The upstream in-app update prompt is disabled for this separate package.

## Local build

Use JDK 17, Python 3.11+, Android SDK platform 35 and build tools 35.0.0. Set JAVA_HOME and ANDROID_HOME. The builder reads the standard ARM64 APK from [upstream v0.2.27](https://github.com/Desm0nt/diablo3-port/releases/tag/v0.2.27) in `tools/.runtime/Diablo3-Mobile-v0.2.27-arm64.apk`. It checks the SHA-256 hash, recompiles the Java code and resources, then packages the original native libraries and assets. No game content or console keys go into this build.

```sh
python3 tools/build_odin.py
adb -s SERIAL install --no-incremental -r artifacts/D3-Odin-0.2.27-r2.apk
```

Keep the generated local signing key and password in the ignored tools/.runtime directory private. Retain them for upgrades. The app requires Android's All files access permission to use the shared game folder.

## Device measurement

```sh
python3 tools/odin_fps.py SERIAL --seconds 30
python3 tools/odin_fps.py SERIAL --stock --seconds 30
```

Measure the foreground package. Keep transitions and steady gameplay in separate samples. SurfaceFlinger reports presentation timestamps. These cannot establish whether the game draws unique poses for every frame. Compare movement, menus, timed actions and audio at 60 and 120 before adopting the new mode for regular play.
