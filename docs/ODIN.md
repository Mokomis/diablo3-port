# D3 Odin (`org.diablo3.odin`)

Based on Desm0nt Diablo III Mobile v0.2.27 at `7ee11fb` (`odin/120hz` branch). The separate application ID is `org.diablo3.odin`. This app uses the same installed game data under `Download/Diablo3Mobile` and the same shared logs and export location. Active saves, preferences and driver caches live in each app's private storage. Finish a session before switching apps, and avoid overwriting exported saves.

## Revision 5 highlights

- **Native 1080p / 120 Hz profile:** On first launch on a 1920 × 1080 display, D3 Odin enables docked mode, native resolution (`DM_D3_HEIGHT=native`), `16:9` aspect, 120 FPS limit, disables dynamic resolution and upscaling, and (starting in r3+) enables `16×` anisotropic filtering and `2048×2048` sharper shadows.
- **True 120 FPS timing (`hle_d3_clock.c`, `d3_clock_tramp.S`):** Fixes the Diablo III Switch 2.7.7 fixed 60 Hz frame clock (`main+0x40810`, half-step 25 units / 1/3000 s when pacing at 115–125 Hz; `DM_D3_CLOCK120=0` disables) and patches `CActorMovement::Interpolate` (`main+0x2b6f40`) to use sub-tick frame time so actor movement interpolates smoothly at 120 Hz.
- **Hardware VSync phase-lock (`vsync_android.c`):** Uses `AChoreographer_postFrameCallback64` (`DM_VSYNC_PACE=0` disables) so presents lock cleanly to the 120 Hz display cadence.
- **Graphical upgrades:**
  - Anisotropic filtering (`Off / 4× / 8× / 16×`, live, `DM_GFX_ANISO`).
  - Texture LOD bias (`Off / -0.5 / -1.0`, live, `DM_GFX_LOD_BIAS`).
  - Sharper `2048×2048` shadow map + 500 MB graphics heap (`DM_D3_SHADOWS=1`, next launch).
  - Full particle/effects in co-op (`DM_D3_COOPFX=1`, default on).
  - 120 Hz-aware DRS thresholds (`0.78..0.90 × frame_budget`, `6.50..7.50 ms` at 120 Hz).
- **Extended & live camera zoom (`70%–140%`, `hle_d3_zoom.c`, `DmActivity.java`):**
  - Settings slider under gear menu (live).
  - Live in-game adjustment: hold **L2** or **L3** + **D-pad Up/Down**, press **L2/L3 + R3** to reset to `100%`, or **two-finger pinch** on screen during gameplay.
- **Audio reliability (`hle_audio.c`):** `dev_stop` waits for AAudio `STOPPED`, and `dev_start` automatically reopens disconnected/stale streams on foreground resume.

## Local build

Use JDK 17, Android SDK platform 35, build tools 35.0.0, Android NDK 29 (`29.0.14206865`), and Python 3.11+. Set `JAVA_HOME`, `ANDROID_HOME`, and `NDK`.

Build the native library (`tools/.runtime/build-arm64/libdm.so`):

```sh
cmake --build tools/.runtime/build-arm64 --target dm -j$(sysctl -n hw.ncpu)
```

Build and install the APK (reads base ARM64 APK `tools/.runtime/Diablo3-Mobile-v0.2.27-arm64.apk`, packages fresh `libdm.so`, recompiles Java/resources, signs with `tools/.runtime/odin-local.p12`):

```sh
python3 tools/build_odin.py
adb -s SERIAL install --no-incremental -r artifacts/D3-Odin-0.2.27-r5.apk
```

Keep the generated local signing key and password in the ignored `tools/.runtime` directory private, and retain them for in-place upgrades. The app requires Android's All files access permission to use the shared game folder.

## Device measurement

```sh
python3 tools/odin_fps.py SERIAL --seconds 15
python3 tools/odin_fps.py SERIAL --stock --seconds 15
```

Measure the foreground package, keeping transitions and steady gameplay in separate samples. SurfaceFlinger reports presentation timestamps; check `boot.log` (`[d3clock]`, `[vsync]`, `[d3drs] 10s`, `[perf] ADPF 10s`) to confirm native hooks and GPU/CPU frame times.
