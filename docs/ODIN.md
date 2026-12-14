# D3 Odin (`org.diablo3.odin`)

Based on Desm0nt Diablo III Mobile v0.2.27 at `7ee11fb` (`odin/120hz` branch). The separate application ID is `org.diablo3.odin`. This app uses the same installed game data under `Download/Diablo3Mobile` and the same shared logs and export location. Active saves, preferences and driver caches live in each app's private storage. Finish a session before switching apps, and avoid overwriting exported saves.

## Revision 12 highlights

- **Live Monster Density Multiplier (`hle_d3_mods.c`, `d3_clock_tramp.S`, `jni_android.c`, `DmActivity.java`):** Gear → **Mods / cheats** adds live **Monster density** (`Off / ×1.5 (PC-like) / ×2 / ×3 / ×5`), hooking `sActorAddForSpawnItem` (`main+0x94d8a4`) to scale ordinary monster pack sizes (elites, bosses, and scripted encounters stay untouched, capped at `200`).

## Revision 11 highlights

- **120 Hz real-time Identify & Legendary Gem bar timing (`hle_d3_clock.c`):** Hooks `UIInventory::Console::GetIdentifyingProgress` (`main+0x206340`, ported from `Diablo3Recomp` #61) so identify and gem upgrade bars take true `2.5 s` at 120 FPS (automatically yields when Instant Crafting is enabled).
- **64 MB Small-File LRU Read Cache (`hle_fs.c`):** Thread-safe in-memory cache for read-only game files `≤ 512 KB` (excluding `.cpk`/`.resources`/saves; `DM_FS_CACHE=0` disables), reducing repeated `pread` syscalls during UI/zone loads.
- **Live Auto-Cast Skills (`hle_d3_ui.c`, `jni_android.c`, `DmActivity.java`):** Gear → **Mods / cheats** checkboxes for `A / B / X / Y / R / ZR` and interval (`0.5 s / 1 s / 3 s / 7 s`); pulses skills live during gameplay and pauses automatically in menus/loading screens.
- **Damage Multiplier (`hle_d3_mods.c`, `d3_clock_tramp.S`, `DmActivity.java`):** Gear → **Mods / cheats** `Off / ×2 / ×5 / ×10 / ×50 / ×100 / ×1000 / ×10000` (applies to enemies/destructibles only via `PowerAPI_DoPayload` `main+0x97f670`, ported from `Diablo3Recomp` #58; next launch).

## Revisions 7–10 highlights

- **On-device 2× AI HD Texture & Normal Map Builder (`d3_hdtex.c`, `d3_hdtex_vk.cpp`, `hdtex_shaders/`, `export_sr_weights.py`, `d3_sr2x.bin`):** Standalone headless Vulkan 1.2 native FP16 compute pipeline (`SRVGGNetCompact` CC BY 4.0 weights for diffuse + zero-sharpen Catmull-Rom for normal maps, `2×2` pixel register tiling, PCA-refined BC1/BC2/BC3 encoder, Tegra block-linear swizzle, native Switch `Update2/CPKs` hotfix mounting). Also offered once on first launch when game archives are present and no HD pack exists yet, and available anytime in the gear menu with 4 presets (`Max Quality`, `Balanced`, `Fast Full` — all including diffuse + normal maps — plus standalone `Normal Maps Companion`), live enable/disable toggle, progress/cancel dialog, and delete. Verified on Odin 3 Portal (`4.3 GB` total across `HDTextures_00..03.cpk` + `HDNormals_00.cpk`, mounts in `0.9 s`, `120.4 FPS` at `2560×1440`, GPU `3.80–6.37 ms`).
- **Live OLED Color Grading & 8-bit Debanding (`shaders/grade.comp`, `vulkan_present.cpp`, `DmActivity.java`):** Present-stage Vulkan compute pass with interleaved-gradient 8-bit debanding plus live-switchable `Off / OLED Rich / Filmic ACES` presets (`DM_GFX_GRADE`).
- **One-time Odin 3 Graphics Profile prompt (`DmActivity.java`):** On fresh Odin installs, lets the user pick **Odin 3 Max Quality** (`2560×1440` supersampling, locked `120 Hz`, `16× AF`, `−0.5` LOD bias, `2048px` shadows, FXAA Off, `OLED Rich`, low-latency inline present) or **Standard 1080p** before the native runtime initializes.

## Revision 6 highlights

- **Console FXAA blur bypass (`xbg_game.cpp`, `DmActivity.java`):** Matches Diablo III Switch 2.7.7's post-FX FXAA shader (`22e0cb8cba3b1d5a`) structurally and forces its early-out path when `DM_D3_FXAA=0` (default Off on Odin under gear **Console FXAA blur filter**) for crisp PC-like edges without post-process softness.
- **Supersampling resolution tiers (`DmActivity.java`, `hle_d3_clock.c`, `vulkan_present.cpp`):** Upgrades the resolution selector to `900p / Native / 1200p / 1260p / 1440p` (`DM_D3_HEIGHT`), chains `2048×2048` shadow map heap expansion cleanly on top of large render-target heaps (up to 672–800 MB), and linearly downsamples supersampled frames (`VK_FILTER_LINEAR`) into native `1920×1080` swapchain buffers.
- **Low-latency inline present verified:** A/B tested on Odin 3 Portal at `2560×1440 / 120 Hz` — disabling **Frame output on its own thread** (`DM_GFX_PRESENT_THREAD=0`) with default `gfx-present-overlap=1` maintains locked `120.20 FPS` (`{1: 1847}`, 0 dropped frames) with lower presentation queue latency.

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
adb -s SERIAL install --no-incremental -r artifacts/D3-Odin-0.2.27-r12.apk
```

Keep the generated local signing key and password in the ignored `tools/.runtime` directory private, and retain them for in-place upgrades. The app requires Android's All files access permission to use the shared game folder.

## Device measurement

```sh
python3 tools/odin_fps.py SERIAL --seconds 15
python3 tools/odin_fps.py SERIAL --stock --seconds 15
```

Measure the foreground package, keeping transitions and steady gameplay in separate samples. SurfaceFlinger reports presentation timestamps; check `boot.log` (`[d3clock]`, `[vsync]`, `[d3drs] 10s`, `[perf] ADPF 10s`) to confirm native hooks and GPU/CPU frame times.

## Credits & Licenses

- Upstream Android port: **[Desm0nt/diablo3-port](https://github.com/Desm0nt/diablo3-port)** (`GPL-3.0-or-later`).
- Super-resolution weights (`dm/android/app/src/main/assets/d3_sr2x.bin`): **[Phhofm/models](https://github.com/Phhofm/models)** — `2xNomosUni_compact_multijpg` (`SRVGGNetCompact`) by Philip Hofmann (`CC BY 4.0`).
- Reference fixes and mods adapted from **[retrogameworld/Diablo3Recomp](https://github.com/retrogameworld/Diablo3Recomp)** and **[loremipsum1077/NSD3Recomp](https://github.com/loremipsum1077/NSD3Recomp)** (`GPL-2.0` / `GPL-3.0`).
- Odin 3 Portal Hexagon NPU enablement tool: **[The412Banner/Odin3Portal-Tools (`O3P Tools`)](https://github.com/The412Banner/Odin3Portal-Tools)**.
