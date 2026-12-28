// 安卓外壳：一个全屏横屏的 SurfaceView，原生层（libdm.so，dm/android/jni_android.c）跑宿主与游戏。
// 对应 iOS 的 main.m（启动链）与 front_ios.m（视图、触屏、生命周期）；本类只做系统对接，游戏逻辑与界面都在原生层。
// Android shell: a full-screen landscape SurfaceView; the native layer (libdm.so, dm/android/jni_android.c) runs the host and the game.
// Counterpart of iOS's main.m (startup chain) and front_ios.m (view, touch, lifecycle); this class only does system integration, game logic and UI are all in the native layer.
package com.xiaoboluo.d2r;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.hardware.display.DisplayManager;
import android.hardware.input.InputManager;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.system.ErrnoException;
import android.system.Os;
import android.text.Editable;
import android.text.InputType;
import android.text.SpanWatcher;
import android.text.Spannable;
import android.text.Spanned;
import android.text.TextWatcher;
import android.view.inputmethod.BaseInputConnection;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.content.SharedPreferences;
import android.widget.EditText;
import android.widget.FrameLayout;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;

public class DmActivity extends Activity implements SurfaceHolder.Callback, DisplayManager.DisplayListener, InputManager.InputDeviceListener, FrontMenu.Host, FrontMenu.Owner {
    static final boolean ETERNAL = "eternal".equals(BuildConfig.DM_GAME);   // [ETERNAL] DOOM Eternal: the DOOM front end, own data folder
    static final boolean XC2 = "xc2".equals(BuildConfig.DM_GAME);   // [XC2] Xenoblade Chronicles 2: the DOOM front end, own data folder
    static final boolean D3 = "d3".equals(BuildConfig.DM_GAME);   // [D3] Diablo III: Eternal Collection: the DOOM front end, own data folder
    static final boolean DOOM = "doom".equals(BuildConfig.DM_GAME) || ETERNAL || XC2 || D3;
    static final String DATA_DIR = D3 ? "Diablo3Mobile" : XC2 ? "Xenoblade2Mobile" : ETERNAL ? "DOOM Eternal Mobile" : "DOOM Mobile";   // [DOOM] Download/<DATA_DIR>/{romfs,dm,drivers}
    private DoomPadView doomPad;
    private D3Textures textures; private boolean texturesAsked;   // [D3] the on-phone ASTC texture cache (issue #20)
    private D3PadView d3Pad;   // [D3] its own on-screen controls (touch / gamepad layouts) instead of doomPad
    static native int nativeStart(String filesDir, String extDir, String romfsSrc, String lang);
    static native void nativeSurface(Object surface, int w, int h);
    static native void nativeRefresh(float hz);
    static native void nativeFrameStats(float[] out);   // [DOOM] {fps, mean ms, max ms, GPU ms} over the last 0.5 s
    // [D3] touch on the console UI (hle_d3_ui.c, docs/d3/TOUCH_DESIGN.md §7-8): a menu has the UI focus; a tap at picture fractions x, y
    // runs the tapped element's own action on the game thread. Both false when the host has it off.
    static native boolean nativeD3UiMenuOpen();
    static native int nativeD3IconSerial();   // [D3] HUD skill slot icons (hle_d3_icons.c): change counter, -1 = off
    static native int nativeD3Icons(int[] argb, int[] meta);   // 7 x 64 x 64 ARGB, 7 x {button code, state 0/1 icon/2 empty, cooldown, potion}; returns the serial
    static native boolean nativeD3UiTap(float x, float y);
    static native boolean nativeD3UiMinimapHit(float x, float y);   // [D3] the point is on the HUD minimap (a tap there opens the big map)
    static native boolean nativeD3UiScroll(float x, float y, float dy);
    static native boolean nativeD3UiMapOpen();   // [D3] the game's big map (zone view) is up: one finger pans it, two fingers zoom it
    static native boolean nativeD3UiMapZoom(float factor, float cx, float cy);   // pinch ratio since the last call (> 1 = closer), centre in picture fractions
    static native boolean nativeD3UiMapPan(float dx, float dy);   // finger travel in picture fractions   // [D3] dy = finger travel in picture heights since the last call (+ = down); false = no list under it
    static native void nativeTouch(int n, int[] ids, float[] xs, float[] ys);
    static native void nativeSetDrs(boolean on);   // [XC2] dynamic resolution on / off, live (hle_xc2.c)
    static native void nativeFocus(int ev);
    static native void nativeTextResult(long id, boolean accepted, String text);
    // Platform services (jni_android.c): rumble needs the application Context; the motion sensors the display rotation; game controllers
    // (gamepad / joystick / d-pad sources) go to the native side, which answers whether the game took a key.
    // [front] The unified front end (frontend-common, docs/FRONTEND_UNIFIED.md; the same names and signatures as nx2android's front_android.c): the
    // pause menu holds the game (nativeHold), the graceful exit (nativeQuit), the Switch operation mode live (nativeOpmode / nativeSetOpmode)
    static native void nativeHold(boolean on);
    static native boolean nativeLookDelta(float dxDp, float dyDp, float tiltSecPerDp);   // [front] the shared DoomPadView asks; D3 uses D3PadView (not in this library)
    static native void nativeQuit();
    static native int nativeOpmode();
    static native void nativeSetOpmode(int mode);
    static native void nativeCpuCores(int mode);        // [cpu-place] gear "CPU cores": 0 auto, 1 big cores, 2 all cores (live; hle_cpu_place.c)
    static native void nativeSetAniso(int level);       // [D3] gear "Anisotropic filtering": 0 off, 4/8/16 (live; xbg_game.cpp namespace aniso)
    static native void nativeSetLodBias(int tenths);    // [D3] gear "Texture LOD bias": 0, -5 (-0.5), -10 (-1.0) (live; xbg_game.cpp namespace lodbias)
    static native void nativeSetUpscale(int mode);      // [D3] gear "Upscale": 0 off, 1 auto (live; vulkan_present.cpp namespace upscale)
    static native void nativeSetGrade(int mode);        // [D3] gear "OLED color & debanding": 0 off, 1 rich, 2 filmic (live; vulkan_present.cpp)
    static native void nativeSetD3Zoom(int percent);    // [D3] gear "Camera zoom" 70..140 % (live; hle_d3_zoom.c, issue #31)
    static native void nativeSetAutoCast(int mask, int intervalMs);   // [D3] mods "Auto-cast skills" (live; hle_d3_ui.c)
    static native void nativeSetDensity(float mult);                  // [D3] mods "Monster density" (live; hle_d3_mods.c)
    static native void nativeSetDialogScale(int percent);             // [D3] gear "Dialogue box size": 100..175 % (live; hle_d3_ui.c)
    static native void nativeSetD3Drs(boolean on);      // [D3] gear "Game dynamic resolution": on = the game's DRS, off = always full resolution (live; hle_d3_drs.c)
    static native int nativeHdTexStart(String romfsDir, String weightsPath, int preset);
    static native void nativeHdTexCancel();
    static native String nativeHdTexStatus();
    static native int nativeHdTexSetEnabled(String romfsDir, boolean on);
    static native int nativeHdTexClear(String romfsDir);
    static native String nativeHdTexPackInfo(String romfsDir);
    static final String FRONT_DATA_DIR = "Diablo3Mobile";   // Download/<this>: the player's data folder; save exports go to its saves/
    private FrontMenu front;
    private SaveTransfer saves;
    static native void nativeContext(Object context);
    static native void nativeRotation(int rotation);
    static native boolean nativePadKey(int device, int keyCode, boolean down);
    static native void nativePadAxes(int device, float x, float y, float z, float rz, float lt, float rt, float hatX, float hatY);
    static native void nativePadRemoved(int device);
    static native void nativeSetPadLayout(boolean label);   // [D3] issue #36: face buttons by the printed letter (true) or by position (live; front_android.c key_bit)
    static native String nativeDriverStatus();          // [D3] "<requested>\t<active>\t<reason>\t<details>" (vk_driver.c), "" before the driver loads
    static native void nativeLog(String text);          // [DOOM] a "[java] ..." breadcrumb line into boot.log (jni_android.c)
    static native String nativeStartDetail();            // [D3] details of a failed start (-11: the damaged archives, one per line; jni_android.c d3_check_archives)
    static native String nativeCpkVerify(String src, String files);   // [D3] issue #33: the full archive check (cpkVerify); jni_android.c
    static native void nativeCpkProgress(long[] out);                  // [D3] its progress {MB read, MB total}
    static native String nativeLogPath();               // [DOOM] this run's boot.log ("" before nativeStart)
    // [D3] (from the DOOM 2016 port, its BUGS_AND_FIXES 2.22) crash logs (CrashLog.java): breadcrumbs from before the native log exists
    // wait in pendingCrumbs
    private static volatile boolean nativeLogReady;
    private static boolean crashHandlerInstalled;
    private static String lastStartError;
    private final java.util.ArrayList<String> pendingCrumbs = new java.util.ArrayList<>();

    private static WeakReference<DmActivity> current = new WeakReference<>(null);
    private static volatile int bootFailure;
    private long gameStartedAt;   // [DOOM] nativeStart time (D3: VkDrivers times its "first frames presented" line itself)
    private static boolean driverRestart;   // [D3] KB DRV-07: the restart after a failed Vulkan start with a custom driver was asked for
    private AlertDialog inputDialog;

    private SurfaceView view;
    private FrameLayout gameFrame;
    private TextView liveZoomHud;
    private final android.os.Handler liveZoomHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable hideLiveZoomHud = () -> { if (liveZoomHud != null) liveZoomHud.setVisibility(View.GONE); };
    private boolean zoomL3Held = false, zoomL2KeyHeld = false, zoomL2AxisHeld = false, zoomPadL2Held = false, zoomPadL3Held = false;
    private boolean zoomModActive() { return zoomL3Held || zoomL2KeyHeld || zoomL2AxisHeld || zoomPadL2Held || zoomPadL3Held; }
    private void clearZoomMod() { zoomL3Held = false; zoomL2KeyHeld = false; zoomL2AxisHeld = false; zoomPadL2Held = false; zoomPadL3Held = false; stopZoomRepeat(); }
    boolean onVirtualPadKey(int keyCode, boolean down) {
        if (!D3 || !started || inputDialog != null || (front != null && front.isOpen())) {
            if (!down) { zoomPadL2Held = false; zoomPadL3Held = false; if (!zoomModActive()) stopZoomRepeat(); }
            return false;
        }
        if (keyCode == KeyEvent.KEYCODE_SHIFT_LEFT) {
            zoomPadL2Held = down;
            if (!down && !zoomModActive()) stopZoomRepeat();
            return false;
        }
        if (keyCode == KeyEvent.KEYCODE_BUTTON_THUMBL) {
            zoomPadL3Held = down;
            if (!down && !zoomModActive()) stopZoomRepeat();
            return false;
        }
        if (zoomModActive()) {
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                if (down) startZoomRepeat(-1); else stopZoomRepeat();
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (down) startZoomRepeat(1); else stopZoomRepeat();
                return true;
            }
        }
        return false;
    }
    private int zoomRepeatDir = 0;
    private float pinchStartDist = 0f;
    private int pinchStartZoom = 100;
    private final Runnable zoomRepeatTick = new Runnable() {
        @Override public void run() {
            if (zoomRepeatDir == 0 || !zoomModActive() || !started || inputDialog != null
                || (front != null && front.isOpen())) { zoomRepeatDir = 0; return; }
            int cur = Math.max(70, Math.min(140, doomPrefs().getInt("d3_zoom", 100)));
            applyLiveZoom(cur + zoomRepeatDir * 2);
            liveZoomHandler.postDelayed(this, 55);
        }
    };
    private void stopZoomRepeat() {
        zoomRepeatDir = 0;
        liveZoomHandler.removeCallbacks(zoomRepeatTick);
    }
    private void startZoomRepeat(int dir) {
        if (zoomRepeatDir == dir) return;
        stopZoomRepeat();
        zoomRepeatDir = dir;
        if (dir != 0) {
            int cur = Math.max(70, Math.min(140, doomPrefs().getInt("d3_zoom", 100)));
            applyLiveZoom(cur + dir * 2);
            liveZoomHandler.postDelayed(zoomRepeatTick, 160);
        }
    }
    private void applyLiveZoom(int pct) {
        int clamped = Math.max(70, Math.min(140, pct));
        doomPrefs().edit().putInt("d3_zoom", clamped).apply();
        if (libraryLoaded && started) try { nativeSetD3Zoom(clamped); } catch (UnsatisfiedLinkError e) { /* older library */ }
        if (liveZoomHud != null) {
            liveZoomHud.setText(String.format(java.util.Locale.US, "Zoom: %d%%", clamped));
            liveZoomHud.bringToFront();
            liveZoomHud.setVisibility(View.VISIBLE);
            liveZoomHandler.removeCallbacks(hideLiveZoomHud);
            liveZoomHandler.postDelayed(hideLiveZoomHud, 1200);
        }
    }
    private TouchOverlay touchOverlay;
    private boolean started;
    private boolean importing;
    private boolean libraryLoaded;
    private boolean resumed;
    private DisplayManager displays;
    private InputManager inputs;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        // 调试包：am start … --ez dmArtDump true 只把触屏控件底图写到 files/dm/artdump/ 就退出（dm/android/tools/art_compare.sh 用）
        // Debug builds: am start … --ez dmArtDump true only writes the touch control art to files/dm/artdump/ and exits (used by dm/android/tools/art_compare.sh)
        if (BuildConfig.DEBUG && getIntent().getBooleanExtra("dmArtDump", false)) {
            try { new TouchOverlay(this, null, null).dumpArt(new File(getFilesDir(), "dm/artdump")); } catch (IOException e) { android.util.Log.e("dm", "art dump: " + e); }
            finish(); return;
        }
        current = new WeakReference<>(this);
        if (D3 && !ODIN) updates = new UpdateNotice(new Updates());   // [D3] from DOOM 2.41: started at the first frames (onFrameStats "first frames presented")
        if (DOOM) checkLastRun();   // [DOOM] crash report of the last run, before anything of this one is written
        displays = getSystemService(DisplayManager.class);
        if (displays != null) displays.registerDisplayListener(this, null);
        inputs = getSystemService(InputManager.class);
        if (inputs != null) inputs.registerInputDeviceListener(this, null);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // [DOOM] Android 10 (the minSdk 29 build) has no ALWAYS: SHORT_EDGES is the same in landscape
        getWindow().getAttributes().layoutInDisplayCutoutMode = android.os.Build.VERSION.SDK_INT >= 30
            ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        // [D3] GitHub issue #23 (MIUI 13 / Android 12: a strip at the camera cutout stayed, the firmware's "hide cutout" did not help), from the
        // DOOM 2016 port (its issue #38, KB APP-13): on API 30-34 decorFitsSystemWindows defaults to true, so the content is inset by the cutout
        // even with LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS, and the window background showed there. No decor fitting on any version, black under
        // anything still uncovered (Android 15+ with targetSdk 36 is edge to edge anyway).
        if (android.os.Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.BLACK));
        view = new SurfaceView(this);
        view.getHolder().addCallback(this);
        gameFrame = new FrameLayout(this);
        gameFrame.addView(view, new FrameLayout.LayoutParams(-1, -1));
        if (XC2 || D3) { gameFrame.setBackgroundColor(0xff000000); gameFrame.addOnLayoutChangeListener((lv, l0, t0, r0, b0, ol, ot, or0, ob) -> { if (r0 - l0 != or0 - ol || b0 - t0 != ob - ot) applyAspectLayout(); }); }
        if (D3) {
            liveZoomHud = new TextView(this);
            liveZoomHud.setTextColor(0xFFFFFFFF);
            liveZoomHud.setTextSize(14f);
            liveZoomHud.setPadding(24, 10, 24, 10);
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(0xB0181818);
            bg.setCornerRadius(24f);
            liveZoomHud.setBackground(bg);
            liveZoomHud.setFocusable(false);
            liveZoomHud.setClickable(false);
            liveZoomHud.setVisibility(View.GONE);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
            lp.gravity = android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL;
            lp.topMargin = 28;
            gameFrame.addView(liveZoomHud, lp);
        }
        setContentView(gameFrame);
        immersiveBars();
        // [front] Back (the key, the gesture) opens / closes the pause menu; targetSdk 36 delivers it only through this callback on Android 13+
        if (DOOM && android.os.Build.VERSION.SDK_INT >= 33) getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::backPressed);
    }

    // ---- [front] FrontMenu.Host: what the pause menu asks of this port (frontend-common, docs/FRONTEND_UNIFIED.md)
    private void backPressed() { if (front != null && started) front.back(); else finish(); }
    @Override public void onBackPressed() { if (DOOM) backPressed(); else super.onBackPressed(); }
    @Override public FrontMenu frontMenu() { return front; }
    @Override public boolean ready() { return started; }
    @Override public void hold(boolean on) { if (!libraryLoaded) return; try { nativeHold(on); } catch (UnsatisfiedLinkError e) { android.util.Log.e("dm", "nativeHold missing: the game is not paused (" + e.getMessage() + ")"); } }
    @Override public void gameSettings() { showDoomSettings(); }
    @Override public boolean hasMods() { return D3; }   // [D3] "Mods / cheats" is a row of the pause menu (owner 11-13), not inside the game settings
    @Override public void mods() { showD3Mods(); }
    // [D3] the on-phone ASTC texture cache (D3Textures): a pause-menu row on GPUs without BC
    @Override public boolean hasTextures() { return D3 && textures != null && D3Textures.wanted(this); }
    @Override public String texturesLabel() { return textures != null ? textures.label() : null; }
    @Override public void textures() { if (textures != null) textures.fromMenu(); }
    @Override public FrontMenu.Saves saves() { if (saves == null) saves = SaveTransfer.forGame(this, DATA_DIR); return saves; }
    @Override public boolean updates() { return updates != null; }   // [D3] the pause menu's "Check for updates"
    @Override public void checkUpdates() { if (updates != null) updates.checkNow(); }
    @Override public void quit() {
        android.util.Log.i("dm", "[java] quit from the pause menu");
        if (DOOM) CrashLog.sessionEnd(this);   // [DOOM] a clean end: no crash report at the next start
        CrashLog.stopLiveLogcat();
        try { if (libraryLoaded) nativeQuit(); } catch (UnsatisfiedLinkError e) { /* an older library: just end */ }
        if (DOOM && libraryLoaded) CrashLog.mirrorBootLogs(this);   // [DOOM] boot.log next to crash.txt (System.exit skips onStop)
        finishAndRemoveTask(); System.exit(0);
    }
    @Override public void immersive() { immersiveBars(); }
    // a save import asked for in the pause menu: done at the start, before the library loads and the game runs (SaveTransfer.applyPending)
    private void applyPendingImport() {
        String imp = ((SaveTransfer) saves()).applyPending();
        if (imp != null) android.widget.Toast.makeText(this, imp.startsWith("!") ? imp.substring(1) : imp, android.widget.Toast.LENGTH_LONG).show();
    }
    @Override public String gameName() { return "Diablo III"; }
    // [D3] the mode row: the Switch operation mode, live (nativeSetOpmode -> hle_oe.c dm_set_opmode, notifications 30 / 31; the widescreen patch
    // covers both window sizes, hle_d3.c), and kept in the gear dialog's "handheld" pref (DM_OPMODE at the next start, as before); docked = the default
    @Override public int modeKind() { return FrontMenu.MODE_OPMODE; }
    @Override public boolean docked() {
        try { if (libraryLoaded && started) return nativeOpmode() != 0; } catch (UnsatisfiedLinkError e) { /* the library has no nativeOpmode */ }
        return !doomPrefs().getBoolean("handheld", false);
    }
    @Override public boolean setDocked(boolean on) {
        try { nativeSetOpmode(on ? 1 : 0); } catch (UnsatisfiedLinkError e) { android.util.Log.e("dm", "nativeSetOpmode missing: " + e.getMessage()); return false; }
        doomPrefs().edit().putBoolean("handheld", !on).apply(); startedHandheld = !on;
        android.util.Log.i("dm", "[java] Switch mode -> " + (on ? "docked" : "handheld"));
        return true;
    }

    // ---- [D3] (from the DOOM 2016 port, its BUGS_AND_FIXES 2.22) crash logs and breadcrumbs (CrashLog.java)
    // A "[java] ..." line in boot.log (and logcat); kept until the native log exists (nativeStart opens it).
    // ---- [D3] "a new version is out" (UpdateNotice.java from DOOM 2016 2.41 / frontend-common): GitHub's releases/latest of Desm0nt/diablo3-port,
    // once per start after the first frames, a one-time dialog with the release notes; "Check for updates" in the pause menu asks now. No
    // game-files check (requiredGameFiles 0). Switches: DM_UPDATE_CHECK=0 / always, DM_UPDATE_AS=<version>; prefs "front" upd_*.
    private UpdateNotice updates;
    static final String UPDATE_REPO = "Desm0nt/diablo3-port";
    private static final String[] UPD_KEYS = {"upd_heading", "upd_version_line", "upd_check_now", "upd_check_start", "upd_checking", "upd_title", "upd_message",
        "upd_whats_new", "upd_open", "upd_close", "upd_latest", "upd_failed", "upd_err_offline", "upd_err_limit", "gf_title", "gf_message", "gf_howto", "gf_note",
        "gf_guide", "gf_line_ok", "gf_line_nostamp", "gf_line_old", "gf_line_none"};
    private static final int[] UPD_IDS = {R.string.upd_heading, R.string.upd_version_line, R.string.upd_check_now, R.string.upd_check_start, R.string.upd_checking,
        R.string.upd_title, R.string.upd_message, R.string.upd_whats_new, R.string.upd_open, R.string.upd_close, R.string.upd_latest, R.string.upd_failed,
        R.string.upd_err_offline, R.string.upd_err_limit, R.string.gf_title, R.string.gf_message, R.string.gf_howto, R.string.gf_note, R.string.gf_guide,
        R.string.gf_line_ok, R.string.gf_line_nostamp, R.string.gf_line_old, R.string.gf_line_none};
    private final class Updates implements UpdateNotice.Host {
        @Override public Activity activity() { return DmActivity.this; }
        @Override public String appName() { return "Diablo III Mobile"; }
        @Override public String repoSlug() { return UPDATE_REPO; }
        @Override public String currentVersion() { return BuildConfig.VERSION_NAME; }
        @Override public int requiredGameFiles() { return 0; }
        @Override public File gameFilesStamp() { return null; }
        @Override public int gameFilesBaseline() { return 0; }
        @Override public String gameFilesFeatures(int have, int need) { return ""; }
        @Override public SharedPreferences prefs() { return getSharedPreferences(Ui.PREFS, MODE_PRIVATE); }
        @Override public String text(String key, Object... args) {
            for (int i = 0; i < UPD_KEYS.length; i++) if (UPD_KEYS[i].equals(key)) return args.length == 0 ? getString(UPD_IDS[i]) : getString(UPD_IDS[i], args);
            return key;
        }
        @Override public void crumb(String line) { DmActivity.this.crumb(line); }
        @Override public void immersive() { immersiveBars(); }
        @Override public boolean canShowNotice() {
            return resumed && started && !isFinishing() && hasWindowFocus() && inputDialog == null
                && (front == null || !front.isOpen()) && (d3Pad == null || !d3Pad.editing());
        }
        @Override public boolean holdGame(boolean on) {
            if (on) { if (front != null && front.isOpen()) return false; if (d3Pad != null) d3Pad.releaseAll(); }
            hold(on); return true;
        }
    }

    void crumb(String s) {
        if (nativeLogReady) { try { nativeLog(s); return; } catch (Throwable t) { /* an older library */ } }
        android.util.Log.i("dm", "[java] " + s);
        if (!nativeLogReady && pendingCrumbs.size() < 64) pendingCrumbs.add(s);
    }
    private void flushCrumbs() { java.util.ArrayList<String> l = new java.util.ArrayList<>(pendingCrumbs); pendingCrumbs.clear(); for (String s : l) crumb(s); }
    private static File currentLog(android.content.Context c) {
        if (nativeLogReady) try { String p = nativeLogPath(); if (p != null && !p.isEmpty()) return new File(p); } catch (Throwable t) { /* below */ }
        return CrashLog.bootLog(c);
    }
    // Once per process: the Java exception handler (report at once, then the system's handler) and the check of the last run.
    private void checkLastRun() {
        final android.content.Context app = getApplicationContext();
        if (!crashHandlerInstalled) {
            crashHandlerInstalled = true;
            final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
                try {
                    String what = "Java exception on thread \"" + t.getName() + "\": " + e;
                    if (nativeLogReady) try { nativeLog(what); } catch (Throwable x) { /* still write the report */ }
                    CrashLog.writeNow(app, what, CrashLog.stackTrace(e), currentLog(app));
                    CrashLog.sessionEnd(app);
                } catch (Throwable x) { android.util.Log.e("dm", "crash log: " + x); }
                if (prev != null) prev.uncaughtException(t, e); else { android.os.Process.killProcess(android.os.Process.myPid()); System.exit(10); }
            });
            String last = CrashLog.checkPrevious(app, (f, why) -> runOnUiThread(() -> {
                if (f == null) return;
                crumb("crash report of the last run written: " + f.getAbsolutePath());
                android.widget.Toast.makeText(app, d3Ui().getString(R.string.d3_toast_last_crash, f.getAbsolutePath()), android.widget.Toast.LENGTH_LONG).show();
            }));
            if (last != null) crumb(last);
            // [D3] logs/logcat.txt written live (survives a kill); after checkPrevious read the old run (its report took boot.log's snapshot already).
            // Gear "Write logs" off (issue #19): no capture, and the old copies in logs/ go
            if (CrashLog.logsOn(app)) CrashLog.startLiveLogcat(app); else CrashLog.dropLogs(app);
        }
    }
    // A start / boot failure screen: the report now (the screen names it), once per message and process.
    private File startErrorReport(String message) {
        File f = CrashLog.report(this);
        if (message.equals(lastStartError)) return f;
        lastStartError = message;
        crumb("start error shown: " + message.replace('\n', ' '));
        final android.content.Context app = getApplicationContext(); final File log = currentLog(this);
        CrashLog.sessionEnd(this);   // reported now, not again at the next start
        new Thread(() -> {
            try { Thread.sleep(300); } catch (InterruptedException e) { /* write now */ }   // the last native lines reach boot.log
            CrashLog.writeNow(app, "start error: " + message, null, log);
        }, "dm-crashlog").start();
        return f;
    }
    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        // 5 / 10 / 15 running moderate / low / critical, 20 UI hidden, 40+ background (the constants below 20 are deprecated in API 34)
        if (DOOM && level >= 5) crumb("trim memory level " + level + (started ? "" : " (game not started)"));
    }

    @SuppressWarnings("deprecation")
    private void immersiveBars() {
        if (android.os.Build.VERSION.SDK_INT < 30) {   // [DOOM] Android 10 (the minSdk 29 build): the flags the insets controller replaced
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
            return;
        }
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) { c.hide(WindowInsets.Type.systemBars()); c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE); }
    }

    // 资源在玩家放的位置读（缺省 Download/S2X/D2R Mobile/data），要「所有文件访问」权限；没有就引导去系统设置页，回来再启动
    // Resources are read where the player put them (default Download/S2X/D2R Mobile/data), which needs "all files access"; without it, guide the player to the system settings page and start after returning
    // [DOOM] Android 10 (the minSdk 29 build) has no all files access: the storage permission with requestLegacyExternalStorage reads the same
    // folders. It is asked for once by itself; a tap asks again, or opens the app's settings page once the player chose "don't ask again"
    private boolean legacyStorageAsked;
    private static final String[] LEGACY_STORAGE = {android.Manifest.permission.READ_EXTERNAL_STORAGE, android.Manifest.permission.WRITE_EXTERNAL_STORAGE};
    private boolean ensureFileAccess() {
        if (SaveTransfer.allFilesAccess(this)) return true;
        boolean legacy = android.os.Build.VERSION.SDK_INT < 30;
        if (legacy && !legacyStorageAsked) { legacyStorageAsked = true; requestPermissions(LEGACY_STORAGE, 1); }
        TextView t = new TextView(this);
        t.setText(D3 ? d3Ui().getString(R.string.d3_start_permission) : getString(R.string.dmAndroidPermission));   // [D3] the shared text names d2r's Download/S2X/D2R Mobile
        t.setTextSize(20); t.setPadding(64, 64, 64, 64);
        t.setOnClickListener(v -> {
            if (!legacy) startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName())));
            else if (shouldShowRequestPermissionRationale(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)) requestPermissions(LEGACY_STORAGE, 1);
            else startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
        });
        setContentView(t);
        return false;
    }

    // 导入包：玩家在电脑上用 dm/tools/d2rm_android.py 和自己的游戏文件做出 android 文件夹，拷到 Download/S2X/D2R Mobile/ 下；
    // 这里把它拷进内部目录 files/dm/（out、shaders、overlay、derived.tsv、pack_info.txt）。pack_info.txt 与已导入的逐字相同就不再拷。
    // 先拷到 files/dm/import.part/，齐了再逐项换上，pack_info.txt 最后放：中途被杀或空间不够，下次打开从头再导，不会用到半份。
    // 原生库加载之前做：不含游戏内容的发布包，几张表在库加载时就从 derived.tsv 读（dm/host/dm_derived_rt.h）。
    // Import pack: the player makes the android folder on a computer with dm/tools/d2rm_android.py and their own game files and copies it to
    // Download/S2X/D2R Mobile/; this copies it into the internal files/dm/ (out, shaders, overlay, derived.tsv, pack_info.txt). Nothing is copied
    // when pack_info.txt is the same as the imported one. It goes to files/dm/import.part/ first and replaces the items one by one once complete,
    // pack_info.txt last: if the app is killed or runs out of space, the next start imports again and half a copy is never used.
    // Done before the native library loads: in the release APK without game content, a few tables are read from derived.tsv at load time.
    private static final String[] IMPORT_ITEMS = {"out", "shaders", "overlay", "derived.tsv", "pack_info.txt"};

    private static String readText(File f) {
        try { return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8); } catch (IOException e) { return null; }
    }

    private static String packProduct(String info) {
        if (info != null) for (String line : info.split("\n")) if (line.startsWith("PRODUCT=")) return line.substring(8).trim();
        return null;
    }

    // true = 可以接着启动；false = 正在导入或已显示错误
    // true = startup can continue; false = importing, or an error is shown
    private boolean ensureImported(File source) {
        if (importing) return false;
        File runtime = new File(getFilesDir(), "dm");
        String want = readText(new File(source, "pack_info.txt")), have = readText(new File(runtime, "pack_info.txt"));
        if (want != null && !want.equals(have)) {
            String product = packProduct(want);
            if (!BuildConfig.DM_PRODUCT.equals(product)) { showStartError(getString(R.string.dmAndroidImportVersion, product)); return false; }
            importing = true;
            TextView t = new TextView(this);
            t.setTextSize(20); t.setPadding(64, 64, 64, 64); t.setText(getString(R.string.dmAndroidImporting, 0));
            setContentView(t);
            new Thread(() -> {
                String error = null;
                try { importPack(source, runtime, percent -> runOnUiThread(() -> t.setText(getString(R.string.dmAndroidImporting, percent)))); }
                catch (IOException e) { error = e.getMessage() == null ? e.toString() : e.getMessage(); }
                String failure = error;
                runOnUiThread(() -> {
                    importing = false;
                    if (failure != null) showStartError(getString(R.string.dmAndroidImportFailed, failure));
                    else startHost();
                });
            }, "dm-import").start();
            return false;
        }
        // 已导入的是给别的版本做的（App 升级了、导入包没重做）：同样要重做导入包。开发时直接推进来的没有 pack_info.txt，不核
        // The imported pack was made for another version (the app was updated, the pack was not remade): it has to be remade too.
        // Files pushed directly during development have no pack_info.txt and are not checked
        String product = packProduct(have);
        if (have != null && !BuildConfig.DM_PRODUCT.equals(product)) { showStartError(getString(R.string.dmAndroidImportVersion, product)); return false; }
        return true;
    }

    private interface Progress { void percent(int p); }

    private static void importPack(File source, File runtime, Progress progress) throws IOException {
        for (String item : IMPORT_ITEMS) if (!new File(source, item).exists()) throw new IOException("missing " + item);
        File part = new File(runtime, "import.part");
        deleteTree(part);
        long sum = 0;
        for (String item : IMPORT_ITEMS) sum += treeSize(new File(source, item));
        final long total = sum;
        long[] done = {0}; int[] shown = {-1};
        byte[] buffer = new byte[1 << 20];
        for (String item : IMPORT_ITEMS) copyTree(new File(source, item), new File(part, item), buffer, bytes -> {
            done[0] += bytes;
            int p = (int) (done[0] * 100 / Math.max(1, total));
            if (p != shown[0]) { shown[0] = p; progress.percent(p); }
        });
        for (String item : IMPORT_ITEMS) {
            File from = new File(part, item), to = new File(runtime, item);
            deleteTree(to);
            if (!from.renameTo(to)) throw new IOException("rename " + item);
        }
        deleteTree(part);
    }

    private interface Copied { void bytes(long n); }

    private static long treeSize(File f) {
        if (!f.isDirectory()) return f.length();
        long n = 0; File[] list = f.listFiles();
        if (list != null) for (File c : list) n += treeSize(c);
        return n;
    }

    private static void copyTree(File from, File to, byte[] buffer, Copied copied) throws IOException {
        if (from.isDirectory()) {
            if (!to.isDirectory() && !to.mkdirs()) throw new IOException("mkdir " + to.getName());
            File[] list = from.listFiles();
            if (list == null) throw new IOException("list " + from.getName());
            for (File c : list) copyTree(c, new File(to, c.getName()), buffer, copied);
            return;
        }
        File parent = to.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("mkdir " + parent.getName());
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
            for (int n; (n = in.read(buffer)) > 0; ) { out.write(buffer, 0, n); copied.bytes(n); }
        }
    }

    private static void deleteTree(File f) throws IOException {
        File[] list = f.isDirectory() ? f.listFiles() : null;
        if (list != null) for (File c : list) deleteTree(c);
        if (f.exists() && !f.delete()) throw new IOException("delete " + f.getName());
    }


    // [DOOM] Graphics options (gear button on the on-screen pad). Kept in SharedPreferences and handed to the native host as
    // environment variables before the library loads (hle_args.c turns them into the game's +set arguments, vulkan_present.cpp
    // reads the sharpening), so a change applies at the next start of the game.
    static final float[] RES_FRACTIONS = {1.0f, 0.85f, 0.75f, 0.67f};
    static final String[] RES_LABELS = {"100% (720p)", "85% (612p)", "75% (540p)", "67% (480p)"};
    static final String[] SHARPEN_STOPS = {"", "1.0", "0.5", "0.2"};
    static final String[] SHARPEN_LABELS = {"Выкл", "Слабая", "Средняя", "Сильная"};
    static final float[] AA_STRENGTHS = {0f, 0.5f, 1.0f, 1.5f, 2.0f};
    static final String[] AA_LABELS = {"Как на Switch", "0.5", "1", "1.5", "2"};
    static final String[] LANG_CODES = XC2 ? new String[] {"", "en-US", "ja", "fr", "de", "es", "it"} : new String[] {"", "ru", "en-US"};
    static final String[] LANG_LABELS = XC2 ? new String[] {"Как в системе", "English", "日本語", "Français", "Deutsch", "Español", "Italiano"} : new String[] {"Как в системе", "Русский", "English"};
    // [XC2] Picture shape on a screen wider than 16:9: 0 = the game's 16:9 with black side bars, 1 = 16:9 stretched to the screen,
    // 2 = widened (DM_XC2_WIDE: the 3D sees more at the sides, the 16:9 HUD centred; next launch)
    static final String[] ASPECT_LABELS = {"Нативное 16:9 (чёрные полосы по бокам)", "Нативное, растянуть на весь экран", "Расширенное (шире обзор, со следующего запуска)"};
    static final int ASPECT_DEFAULT = 2;
    private int startedAspect = -1;   // the aspect mode the running game was started with (widened needs a restart)
    private boolean startedHandheld;  // [D3] the Switch mode the running game was started with (DM_OPMODE 0)
    private int startedResTier;       // [D3] render resolution tier the running game was started with (DM_D3_HEIGHT)
    private int startedMpPads;        // [D3] local co-op controllers mode the running game was started with (DM_MP_PADS): 2 keeps the touch pad for player 1
    static final float[] LOOK_GAINS = {0.6f, 0.8f, 1.0f, 1.3f, 1.7f};
    static final String[] LOOK_LABELS = {"0.6", "0.8", "1.0", "1.3", "1.7"};
    static final float[] DEADZONES = {0f, 0.08f, 0.15f, 0.25f};
    static final String[] DEADZONE_LABELS = {"Нет", "Малая", "Средняя", "Большая"};
    static int nearest(float[] v, float x) { int b = 0; for (int i = 1; i < v.length; i++) if (Math.abs(v[i] - x) < Math.abs(v[b] - x)) b = i; return b; }

    private SharedPreferences doomPrefs() { return getSharedPreferences("doom_graphics", MODE_PRIVATE); }

    static final int[] D3_ANISO_LEVELS = {0, 4, 8, 16};
    static final int[] D3_LOD_TENTHS = {0, -5, -10};
    static final int[] D3_RES_HEIGHTS = {900, 0, 1200, 1260, 1440};
    private static int d3ResTier(SharedPreferences p) {
        if (p.contains("d3_res_tier")) {
            int t = p.getInt("d3_res_tier", 0);
            return Math.max(0, Math.min(D3_RES_HEIGHTS.length - 1, t));
        }
        return p.getBoolean("d3_native_res", false) ? 1 : 0;
    }
    private static int d3AnisoLevel(SharedPreferences p) {
        if (p.contains("d3_aniso_level")) {
            int lv = p.getInt("d3_aniso_level", 0);
            for (int v : D3_ANISO_LEVELS) if (v == lv) return lv;
            return lv >= 16 ? 16 : lv >= 8 ? 8 : lv >= 4 ? 4 : 0;
        }
        return p.getBoolean("d3_aniso", false) ? 4 : 0;
    }
    private static int d3LodTenths(SharedPreferences p) {
        int t = p.getInt("d3_lod_bias", 0);
        return t <= -10 ? -10 : t <= -5 ? -5 : 0;
    }

    // One-time migrations for the 1080p Odin build. Respect later changes in the gear menu.
    private void applyOdinProfile(SharedPreferences prefs) {
        if (!ODIN) return;
        int[] display = screenSize();
        if (!prefs.getBoolean("odin_native_120_r2", false) && display[0] == 1920 && display[1] == 1080) {
            SharedPreferences.Editor mode = prefs.edit()
                    .putBoolean("handheld", false)
                    .putBoolean("d3_native_res", true)
                    .putInt("d3_res_tier", 1)
                    .putBoolean("d3_drs", false)
                    .putInt("d3_upscale", 0)
                    .putInt("fps_limit", 120);
            // Only the forced 4:3 mode conflicts with full-panel rendering on this screen.
            if (prefs.getInt("aspect", 0) == 3) mode.putInt("aspect", 0);
            mode.putBoolean("odin_native_120_r2", true).apply();
            crumb("D3 Odin r2: selected 1920x1080, 120 FPS, fixed resolution");
        }
        if (!prefs.getBoolean("odin_r3_defaults", false)) {
            prefs.edit()
                    .putInt("d3_aniso_level", 16)
                    .putBoolean("d3_aniso", true)
                    .putBoolean("d3_shadows", true)
                    .putBoolean("odin_r3_defaults", true)
                    .apply();
            crumb("D3 Odin r3: enabled 16x AF and 2048px shadows");
        }
        if (!prefs.getBoolean("odin_r12_density", false)) {
            SharedPreferences.Editor dEd = prefs.edit().putBoolean("odin_r12_density", true);
            if (!prefs.contains("d3_density")) dEd.putString("d3_density", "1.5");
            dEd.apply();
            crumb("D3 Odin r12: defaulted monster density to x1.5 (PC-like)");
        }
    }

    private void applyDoomSettings() {
        SharedPreferences p = doomPrefs();
        try {
            if (XC2) {   // [XC2] the game's own DRS (live toggle: nativeSetDrs) and the picture shape; the DOOM cvars do not apply
                Os.setenv("DM_XC2_DRS", p.getBoolean("xc2_drs", true) ? "1" : "0", true);
                startedAspect = p.getInt("aspect", ASPECT_DEFAULT);
                if (startedAspect == 2) Os.setenv("DM_XC2_WIDE", "1", true); else Os.unsetenv("DM_XC2_WIDE");
            } else if (D3) {   // [D3] the DOOM cvars (rs_enable / rs_forceFraction*) do not apply
                applyOdinProfile(p);
                Os.unsetenv("DM_DOOM_DRS"); Os.unsetenv("DM_DOOM_RES");
                // Frame rate limit (hle_nvn.c present_cap_hz): the largest integer fraction of the refresh rate not above it
                Os.setenv("DM_PRESENT_MAX_HZ", String.valueOf(d3FpsLimit()), true);
                // [cpu-place] Gear "CPU cores" (issue #23): auto = the capacity plan, big = every game thread on the big cores, all = no
                // affinity (the scheduler decides); the running game also gets it live (nativeCpuCores)
                Os.setenv("DM_CPU_CORES", D3_CPU_MODES[d3CpuCores()], true);
                // Resolution = the Switch operation mode the game is told (hle_oe.c GetOperationMode / GetPerformanceMode): docked
                // renders 1600x900, handheld the game's own 720p preset. dm/env still wins (it is applied after this).
                startedHandheld = p.getBoolean("handheld", false);
                Os.setenv("DM_OPMODE", startedHandheld ? "0" : "1", true);
                // Picture shape 2 = widescreen (hle_d3.c DM_D3_WIDE: the game renders at the screen's aspect, Hor+ on wider screens, Hor- down
                // to 4:3 on narrower ones), 3 = 4:3 (DM_D3_WIDE=4:3, 1200x900 with bars); next launch
                startedAspect = p.getInt("aspect", 0);
                if (startedAspect == 2) Os.setenv("DM_D3_WIDE", "1", true); else if (startedAspect == 3) Os.setenv("DM_D3_WIDE", "4:3", true); else Os.unsetenv("DM_D3_WIDE");
                // Render resolution tier (gear "d3_res_tier"): 900p, native, 1200p, 1260p, 1440p (hle_d3.c DM_D3_HEIGHT); next launch
                startedResTier = d3ResTier(p);
                int targetH = D3_RES_HEIGHTS[startedResTier];
                if (startedResTier == 1) Os.setenv("DM_D3_HEIGHT", "native", true);
                else if (targetH != 900) Os.setenv("DM_D3_HEIGHT", String.valueOf(targetH), true);
                else Os.unsetenv("DM_D3_HEIGHT");
                // Console FXAA blur bypass (xbg_game.cpp fxaa_bypass_rewrite, DM_D3_FXAA=0 disables); next launch
                Os.setenv("DM_D3_FXAA", p.getBoolean("d3_fxaa", !ODIN) ? "1" : "0", true);
                // Anisotropic filtering x4 (xbg_game.cpp namespace aniso, off by default: more texture reads, PowerVR drivers without it stay off) and
                // upscale to the screen (vulkan_present.cpp namespace upscale: 0 = the compositor stretch, auto = FSR 1 (GSR dropped 15.11));
                // both also switched live from the gear (nativeSetAniso / nativeSetUpscale)
                Os.setenv("DM_GFX_ANISO", String.valueOf(d3AnisoLevel(p)), true);
                Os.setenv("DM_GFX_LOD_BIAS", String.format(java.util.Locale.US, "%.1f", d3LodTenths(p) / 10.0), true);
                Os.setenv("DM_D3_SHADOWS", p.getBoolean("d3_shadows", false) ? "1" : "0", true);
                Os.setenv("DM_GFX_UPSCALE", p.getInt("d3_upscale", 0) == 1 ? "auto" : "0", true);
                Os.setenv("DM_GFX_GRADE", String.valueOf(Math.max(0, Math.min(2, p.getInt("d3_grade", 0)))), true);
                // The game's dynamic resolution (hle_d3_drs.c, issue #23): on = its own DRS (3D down to 0.7 when the GPU is late), off = always
                // full resolution; also switched live from the gear (nativeSetD3Drs)
                Os.setenv("DM_D3_DRS", p.getBoolean("d3_drs", true) ? "auto" : "off", true);
                // present-thread (PERF-D07: fence / acquire / blit / queue present on the thread dm-present, off the translation thread) is on by
                // default; from the second crash of the present thread itself (files/pt-crashes, one byte each, jni_android.c crash_report_hook)
                // it is off again (presents inline as before 0.2.22). A new APK version counts again.
                { File ptc = new File(getFilesDir(), "pt-crashes"); final int vc = BuildConfig.VERSION_CODE;
                  if (p.getInt("pt_crash_vc", 0) != vc) { if (ptc.delete()) crumb("present thread: crash count reset for version " + vc); p.edit().putInt("pt_crash_vc", vc).apply(); }
                  // Gear "Frame output on its own thread" (pref d3_present): 0 auto (above), 1 always on (crash count ignored), 2 off.
                  // Only a crash of dm-present itself counts: an OS kill (battery saver, low memory) never reaches the crash hook.
                  final int mode = Math.max(0, Math.min(2, p.getInt("d3_present", 0)));
                  final long n = ptc.length(); final boolean on = mode == 1 || (mode == 0 && n < 2);
                  Os.setenv("DM_GFX_PRESENT_THREAD", on ? "1" : "0", true);
                  if (mode != 0) crumb("present thread: " + (mode == 1 ? "on" : "off") + " by the gear (d3_present=" + mode + ")" + (n > 0 ? ", " + n + " crash(es) of it in this version" : ""));
                  else if (n > 0) crumb("present thread: " + n + " crash(es) of the present thread in this version (files/pt-crashes): "
                      + (on ? "still on (automatically off from the second)" : "automatically off, presents inline (DM_GFX_PRESENT_THREAD=0)")); }
                // Gear "Controller face buttons" (issue #36, pref d3_pad_layout): 0 by position as on the Switch (bottom = B), 1 by the printed
                // letter (an Xbox pad's A = A); also live from the gear (nativeSetPadLayout); the pause menu follows it (PauseMenu.byLetter)
                { final boolean byLetter = p.getInt("d3_pad_layout", 0) == 1; Os.setenv("DM_PAD_LAYOUT", byLetter ? "label" : "position", true); PauseMenu.byLetter = byLetter; }
                // Camera zoom (hle_d3_zoom.c, issue #31): 70..140 %, live via nativeSetD3Zoom
                Os.setenv("DM_D3_ZOOM", String.valueOf(Math.max(70, Math.min(140, p.getInt("d3_zoom", 100)))), true);
                // Widescreen only: loading screens' 16:9 art presented alone, stretched to the screen (hle_d3.c ls_present_crop)
                Os.setenv("DM_D3_WIDE_STRETCH_LOADING", p.getBoolean("d3_stretch_loading", true) ? "1" : "0", true);
                // Gear "Write logs" (issue #19, CrashLog.logsOn): off keeps boot.log in the private runtime dir (jni_android.c log_init)
                Os.setenv("DM_LOG_PUBLIC", CrashLog.logsOn(this) ? "1" : "0", true);
                // Mods / cheats (hle_d3_mods.c, GPL-2.0, from d3hack; all off by default, gear "Mods / cheats", showD3Mods): offline season,
                // season buffs (any number at once), cheats, speed multipliers
                int season = p.getInt("d3_season", 0);
                if (season > 0) Os.setenv("DM_D3_SEASON", String.valueOf(season), true); else Os.unsetenv("DM_D3_SEASON");
                String buffs = p.getString("d3_buffs", "");
                if (!buffs.isEmpty()) Os.setenv("DM_D3_BUFFS", buffs, true); else Os.unsetenv("DM_D3_BUFFS");
                String cheats = p.getString("d3_cheats", "");
                if (!cheats.isEmpty()) Os.setenv("DM_D3_CHEATS", cheats, true); else Os.unsetenv("DM_D3_CHEATS");
                String speed = p.getString("d3_speed", "1");
                if (!"1".equals(speed)) Os.setenv("DM_D3_SPEED", speed, true); else Os.unsetenv("DM_D3_SPEED");
                String atk = p.getString("d3_atkspeed", "1");
                if (!"1".equals(atk)) Os.setenv("DM_D3_ATKSPEED", atk, true); else Os.unsetenv("DM_D3_ATKSPEED");
                String dmg = p.getString("d3_dmg", "1");
                if (!"1".equals(dmg)) Os.setenv("DM_D3_DMG", dmg, true); else Os.unsetenv("DM_D3_DMG");
                String dens = p.getString("d3_density", "1");
                if (!"1".equals(dens)) Os.setenv("DM_D3_DENSITY", dens, true); else Os.unsetenv("DM_D3_DENSITY");
                int dlgScale = p.getInt("d3_dialog_scale", 100);
                if (dlgScale != 100) Os.setenv("DM_D3_DIALOG_SCALE", String.valueOf(dlgScale), true); else Os.unsetenv("DM_D3_DIALOG_SCALE");
                int acMask = p.getInt("d3_autocast_mask", 0) & 0x3f;
                int acMs = p.getInt("d3_autocast_ms", 1000);
                if (acMask != 0) { Os.setenv("DM_D3_AUTOCAST_MASK", String.valueOf(acMask), true); Os.setenv("DM_D3_AUTOCAST_MS", String.valueOf(acMs), true); }
                else { Os.unsetenv("DM_D3_AUTOCAST_MASK"); Os.unsetenv("DM_D3_AUTOCAST_MS"); }
                // Challenge Rift offline (issue #27): the weekly rift from the bundled dumps, its cache once a week
                if (p.getBoolean("d3_challenge", false)) Os.setenv("DM_D3_CHALLENGE", "1", true); else Os.unsetenv("DM_D3_CHALLENGE");
                // Multiplayer (gear "Multiplayer", next launch): local co-op with several controllers (hle_hid.c npads No2..No4, front_android.c:
                // 0 off = every controller is player 1, 1 = each controller its own player, the first one player 1, 2 = the touch screen is player 1,
                // controllers players 2-4); local wireless play over the LAN (hle_ldn.c, on by default: nothing opens until the game's local play does)
                startedMpPads = p.getInt("mp_pads", 0);
                Os.setenv("DM_MP_PADS", String.valueOf(startedMpPads), true);
                Os.setenv("DM_LDN", p.getBoolean("mp_lan", true) ? "1" : "0", true);
            } else {
            if (p.getBoolean("drs", false)) Os.setenv("DM_DOOM_DRS", "1", true); else Os.unsetenv("DM_DOOM_DRS");
            int res = p.getInt("res", 0);
            if (res > 0 && res < RES_FRACTIONS.length) Os.setenv("DM_DOOM_RES", String.valueOf(RES_FRACTIONS[res]), true); else Os.unsetenv("DM_DOOM_RES");
            }
            int sh = p.getInt("sharpen", 0);
            if (sh > 0 && sh < SHARPEN_STOPS.length) Os.setenv("DM_GFX_SHARPEN", SHARPEN_STOPS[sh], true); else Os.unsetenv("DM_GFX_SHARPEN");
            // Vulkan driver (vk_driver.c): adrenotools packages under <data>/drivers/<name>/ (meta.json + the library) are copied to
            // private storage (a driver must be loaded from there); the package chosen in the dialog sets DM_VK_DRIVER, which dm/env
            // can also set (DM_VK_DRIVER=<name>). The hooks adrenotools loads live in nativeLibraryDir.
            File drivers = new File(getFilesDir(), "drivers");
            if (D3) {
                // [D3] KB DRV-04 (DOOM 2016 BUGS_AND_FIXES 2.39): the shared VkDrivers as in DOOM 2016. prepare(): DM_NATIVE_LIB_DIR / DM_DRIVERS_DIR;
                // the APK's packages (the Turnip builds; PanVK JimVulkan / zenith and RADV-Xclipse as experimental options; tools/fetch_drivers.py)
                // copied only when they fit this phone (GPU family, glibc, meta.json minApi) and again after every APK update (<name>/.dm_origin; the
                // old copy-by-size never replaced a same-name package); the player's packages from Download/Diablo3Mobile/drivers (folders or zips,
                // origin "import"); the DOOM 2016 repository's drivers/manifest.json in the background (only packages of this GPU's family, not
                // the ones deleted in the driver manager). The default stays: Turnip on Adreno 6xx+, the system driver on Mali / PowerVR / Xclipse.
                vkDrivers().prepare();
                pruneDrivers(p, drivers);   // [D3] GitHub issue #9: copies of packages the player deleted from Download/.../drivers go too
            } else {
                Os.setenv("DM_NATIVE_LIB_DIR", getApplicationInfo().nativeLibraryDir, true);
                Os.setenv("DM_DRIVERS_DIR", drivers.getAbsolutePath(), true);
                vkDrivers().extractBundled(drivers);
                importDrivers(new File(Environment.getExternalStorageDirectory(), "Download/" + DATA_DIR + "/drivers"), drivers);
            }
            // Game language (DOOM takes it from the system like on the Switch: hle_oe.c GetDesiredLanguage reads DM_LANG; jni sets
            // DM_LANG from the phone locale only when it is unset). "" = follow the phone.
            // Aim assist strength (hle_hid.c DM_AA_STRENGTH: the game's single-player assist scaled; 0 = the game's weak MP-method assist)
            if (!XC2 && !D3) Os.setenv("DM_AA_STRENGTH", String.valueOf(p.getFloat("aa", 1.0f)), true);
            // Rumble (haptics_android.c): off by default since 28.10 (owner: it only drains the battery); DM_RUMBLE=0 hides the vibration devices.
            Os.setenv("DM_RUMBLE", p.getBoolean("rumble", false) ? "1" : "0", true);
            String lang = p.getString("lang", "");
            if (!lang.isEmpty()) Os.setenv("DM_LANG", lang, true);
            // [D3] KB DRV-02 / DRV-04 / DRV-07 (DOOM 2016 2.22 / 2.25 / 2.39 / 2.56, VkDrivers.choose): the saved choice or this GPU's default, the
            // hardware check at every start (another GPU family, glibc build, missing library, meta.json minApi -> the system driver, the choice
            // reset, the player told why), the crash guard (two launches without a first frame -> the system driver), the message of a
            // driver whose Vulkan start failed in the last process; sets DM_VK_DRIVER
            if (D3) vkDrivers().choose();
            else { String drv = p.getString("driver", defaultDriver()); if (!drv.isEmpty()) Os.setenv("DM_VK_DRIVER", drv, true); else Os.unsetenv("DM_VK_DRIVER"); }
            // [D3] GPUs we could not test (no Adreno kernel driver: Mali, PowerVR, Xclipse): turn on the existing text diagnostics so one
            // report shows what the renderer did - the NVN calls of the first 120 frames, a per-pass GPU profile (passes, targets,
            // draws, pipelines) every 600 frames for the first ~2 minutes.
            // Text only, no frame captures; dm/env still overrides each value. Not DM_NVN_TRACE: its wrapper takes the slot from x16,
            // which only the guest thunks set - NVN functions the host calls through a slot pointer crashed it at boot (Mali, 0.2.1);
            // GPU crumbs (DM_GFX_CRUMBS) stay off until they are checked on D3.
            if (D3 && !kgsl()) {
                Os.setenv("DM_NVN_FRAMES", "120", false);
                Os.setenv("DM_GFX_PASS_PROF", "60 600 7200", false);
                crumb("diagnostics on (not an Adreno GPU: " + hardwareSummary() + "): NVN calls of 120 frames, pass profile for ~2 min");
            }
        } catch (ErrnoException e) { android.util.Log.e("dm", "doom settings: " + e); }
    }

    // [D3] (from the DOOM 2016 port, its BUGS_AND_FIXES 2.16 / 2.22 / 2.25) Default Vulkan driver per GPU; the player's choice (pref
    // "driver") always wins. Returns a package name under files/drivers/ or "" = the system driver.
    //   Adreno 6xx / 7xx            -> turnip27 (bundled)
    //   Adreno 710 / 720 / 722      -> turnip27-a710 when downloaded, else system
    //   Adreno 8xx                  -> turnip27-a8xx when downloaded, else system
    //   Adreno 5xx and older        -> system (Turnip does not support a5xx)
    //   Mali / PowerVR / Xclipse / Maleoon (no KGSL) -> system; their optional packages (PanVK, RADV-Xclipse) stay selectable in the
    //                                  dialog when the player supplies them
    // A manifest entry with an "auto" regex that matches this Adreno (drivers/manifest.json) comes first for Adreno >= 600.
    // When gpu_model is unreadable on a Qualcomm SoC, turnip27 is tried (vk_driver.c falls back to the system driver without a GPU).
    static final String DEFAULT_DRIVER = "turnip27", DRIVER_A710 = "turnip27-a710", DRIVER_A8XX = "turnip27-a8xx";
    private String defaultDriver() {
        if (!turnipPossible()) return "";   // non-Adreno: the bundled Turnip is never the default
        File dir = new File(getFilesDir(), "drivers");
        int m = adrenoModel(gpuModel());
        if (m <= 0) return qualcommSoc() ? pkgIfPresent(dir, DEFAULT_DRIVER) : "";
        if (AdrenoModel.tooOldForTurnip(m)) return "";   // DRV-11: a two-digit model (Adreno22, SG6275P) falls through to DEFAULT_DRIVER
        String auto = autoDriverForGpu(dir); if (auto != null) return auto;
        if (m == 710 || m == 720 || m == 722) return pkgIfPresent(dir, DRIVER_A710);
        if (m >= 800 && m < 900) return pkgIfPresent(dir, DRIVER_A8XX);
        return pkgIfPresent(dir, DEFAULT_DRIVER);
    }
    private static String pkgIfPresent(File dir, String name) { return hasDriverLib(new File(dir, name)) ? name : ""; }
    // "Adreno750v2" -> 750, "Adreno22" -> 22; 0 = no readable model; -1 = a model that is not an Adreno (AdrenoModel.of, Android-free).
    static int adrenoModel(String gpu) { return AdrenoModel.of(gpu); }
    // Can Turnip (Mesa freedreno, Adreno only) work on this phone at all? It drives the GPU through Qualcomm's kernel driver KGSL, so the
    // device node (or its sysfs class) must exist, and the GPU must be an Adreno 6xx or newer (a readable gpu_model), or, when the model
    // is unreadable, the SoC must be a Qualcomm one. vk_driver.c repeats the KGSL check.
    static boolean kgsl() { return new File("/dev/kgsl-3d0").exists() || new File("/sys/class/kgsl/kgsl-3d0").exists(); }
    static boolean turnipPossible() {
        if (!kgsl()) return false;
        int m = adrenoModel(gpuModel());
        if (m <= 0) return qualcommSoc();   // unreadable, or not an Adreno string
        return !AdrenoModel.tooOldForTurnip(m);   // DRV-11: "Adreno22" (SG6275P) is newer than a6xx, not older
    }
    // "gpu_model=Adreno750v2 kgsl=true mali=false SoC=QTI SM8650" (logs, crash reports, the driver notice)
    static String hardwareSummary() {
        String g = gpuModel();
        return "gpu_model=" + (g.isEmpty() ? "-" : g) + " kgsl=" + kgsl() + " mali=" + mali() + " pvr=" + powervr() + " SoC="
            + (android.os.Build.VERSION.SDK_INT >= 31 ? android.os.Build.SOC_MANUFACTURER + " " + android.os.Build.SOC_MODEL : android.os.Build.HARDWARE);
    }
    static boolean mali() { return new File("/dev/mali0").exists(); }
    static boolean powervr() { return new File("/dev/pvrsrvkm").exists(); }
    // [D3] KB DRV-04: the package helpers (GPU family, driverProblem, reason texts, ELF DT_NEEDED) are VkDrivers' (frontend-common) since the
    // driver manager came; DOOM's texts (GearText / Ui.t, the pause menu's language)
    static boolean qualcommSoc() {
        String s = ((android.os.Build.VERSION.SDK_INT >= 31 ? android.os.Build.SOC_MANUFACTURER + " " : "") + android.os.Build.HARDWARE).toLowerCase(Locale.ROOT);
        return s.contains("qti") || s.contains("qualcomm") || s.contains("qcom");
    }
    // The GPU model as the kernel reports it, e.g. "Adreno750v2" (empty when unreadable or not an Adreno).
    static String gpuModel() {
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader("/sys/class/kgsl/kgsl-3d0/gpu_model"))) {
            String l = r.readLine(); return l == null ? "" : l.trim();
        } catch (java.io.IOException e) { return ""; }
    }
    // A downloaded package whose manifest entry has an "auto" regex matching this GPU (drivers/manifest.json, cached as <dir>/manifest.json),
    // e.g. the A710/A720 Turnip on an Adreno 720; null when none applies.
    private static String autoDriverForGpu(File dir) {
        String gpu = gpuModel(); if (gpu.isEmpty()) return null;
        try {
            org.json.JSONArray pk = new org.json.JSONObject(readSmall(new File(dir, "manifest.json"))).getJSONArray("packages");
            for (int i = 0; i < pk.length(); i++) {
                org.json.JSONObject o = pk.getJSONObject(i); String re = o.optString("auto", ""), name = o.getString("name");
                if (!re.isEmpty() && java.util.regex.Pattern.compile(re).matcher(gpu).find() && hasDriverLib(new File(dir, name))) return name;
            }
        } catch (Exception e) { /* no manifest yet */ }
        return null;
    }
    static String readSmall(File f) throws java.io.IOException {
        try (java.io.InputStream in = new java.io.FileInputStream(f)) { java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream(); byte[] buf = new byte[8192]; int n; while ((n = in.read(buf)) > 0) b.write(buf, 0, n); return b.toString("UTF-8"); }
    }
    // [D3] (from the DOOM 2016 port) Driver packages from the internet: VkDrivers.updateInBackground (prepare) reads the public manifest of the
    // DOOM 2016 port (the same packages; a copy is kept in this repository as drivers/manifest.json).
    static final String DRIVER_MANIFEST_URL = VkDrivers.MANIFEST_URL;
    static byte[] httpGet(String url, int max) throws java.io.IOException {
        for (int hop = 0; hop < 5; hop++) {   // GitHub release assets redirect to another host
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(10000); c.setReadTimeout(30000); c.setInstanceFollowRedirects(false);
            int code = c.getResponseCode();
            if (code / 100 == 3) { url = c.getHeaderField("Location"); c.disconnect(); if (url == null) break; continue; }
            if (code != 200) { c.disconnect(); throw new java.io.IOException("HTTP " + code + " " + url); }
            try (java.io.InputStream in = c.getInputStream()) {
                java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream(); byte[] buf = new byte[1 << 16]; int n;
                while ((n = in.read(buf)) > 0) { b.write(buf, 0, n); if (b.size() > max) throw new java.io.IOException("too large: " + url); }
                return b.toByteArray();
            } finally { c.disconnect(); }
        }
        throw new java.io.IOException("too many redirects");
    }
    static String sha256(byte[] d) {
        try { byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(d); StringBuilder sb = new StringBuilder(); for (byte x : h) sb.append(String.format("%02x", x)); return sb.toString(); }
        catch (java.security.NoSuchAlgorithmException e) { return ""; }
    }
    // Driver packages in private storage (imported at launch from Download/<DATA_DIR>/drivers), sorted by folder name.
    private String[] driverPackages() {
        File[] dirs = new File(getFilesDir(), "drivers").listFiles(); java.util.ArrayList<String> out = new java.util.ArrayList<>();
        // [D3] (DOOM 2.39) not the driver manager's own folders (".cache", ".stage-*") nor a half-unpacked "<name>.tmp"
        if (dirs != null) for (File d : dirs) { File[] fs = d.isDirectory() && !d.getName().startsWith(".") && !d.getName().endsWith(".tmp") ? d.listFiles() : null; if (fs == null) continue;
            for (File f : fs) if (f.getName().endsWith(".so")) { out.add(d.getName()); break; } }
        java.util.Collections.sort(out); return out.toArray(new String[0]);
    }
    // "<meta.json name> (<folder>)", or just the folder name when there is no readable meta.json.
    private String driverLabel(String name) {
        File m = new File(new File(new File(getFilesDir(), "drivers"), name), "meta.json");
        try (java.io.FileInputStream in = new java.io.FileInputStream(m)) {
            byte[] b = new byte[(int) Math.min(m.length(), 65536)]; int n = in.read(b);
            String t = new org.json.JSONObject(new String(b, 0, Math.max(n, 0), "UTF-8")).optString("name", "");
            if (!t.isEmpty()) return t + " (" + name + ")";
        } catch (Exception e) { /* no or unreadable meta.json */ }
        return name;
    }

    // Copy every driver package <src>/<name>/{meta.json, library} into <dst>/<name>/ when missing or of another size.
    private static void importDrivers(File src, File dst) {
        File[] dirs = src.listFiles(); if (dirs == null) return;
        for (File d : dirs) {
            if (D3 && d.isFile() && d.getName().endsWith(".zip")) {   // [D3] a package zip dropped as is: unpack to <dst>/<zip name>/ once (as DOOM 2016)
                String name = d.getName().substring(0, d.getName().length() - 4); File out = new File(dst, name);
                if (!hasDriverLib(out)) try (java.io.InputStream in = new java.io.FileInputStream(d)) { unzipDriver(in, out); android.util.Log.i("dm", "driver package " + name + ": unpacked from zip"); }
                catch (java.io.IOException e) { android.util.Log.e("dm", "driver package " + d.getName() + ": " + e); }
                if (hasDriverLib(out)) { markDriver(out, DRIVER_FROM_USER); if (VkDrivers.readOrigin(out) == null) VkDrivers.writeOrigin(out, "import", d.getPath()); }
                continue;
            }
            File[] files = d.isDirectory() ? d.listFiles() : null; if (files == null) continue;
            File out = new File(dst, d.getName()); out.mkdirs(); if (D3) markDriver(out, DRIVER_FROM_USER);
            if (D3) VkDrivers.writeOrigin(out, "import", d.getPath());   // [D3] (DOOM 2.39) shown by the driver manager
            for (File f : files) {
                File o = new File(out, f.getName());
                if (o.length() == f.length() || f.getName().equals(VkDrivers.ORIGIN)) continue;
                try (java.io.InputStream in = new java.io.FileInputStream(f); java.io.OutputStream os = new java.io.FileOutputStream(o)) {
                    byte[] buf = new byte[1 << 16]; int n; while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                    android.util.Log.i("dm", "driver package " + d.getName() + ": " + f.getName() + " copied");
                } catch (java.io.IOException e) { android.util.Log.e("dm", "driver package " + d.getName() + ": " + e); }
            }
        }
    }

    // [D3] Where a package in files/drivers came from (GitHub issue #9: the list kept drivers the player had deleted from Download/.../drivers,
    // their private copies stayed): a marker file in the package, written by importDrivers (the player's) and the manifest updater (the
    // manifest's). Packages from before the markers: the APK's assets and the cached manifest's names are not the player's, anything else is.
    static final String DRIVER_FROM_USER = ".from-download", DRIVER_FROM_NET = ".from-manifest";
    static void markDriver(File d, String mark) { File m = new File(d, mark); if (!m.isFile()) try { m.createNewFile(); } catch (IOException e) { /* only the pruning's hint */ } }
    private boolean userDriver(File dir, String name) {
        File d = new File(dir, name);
        try { String[] b = getAssets().list("drivers"); if (b != null && java.util.Arrays.asList(b).contains(name)) return false; } catch (IOException e) { return false; }   // bundled Turnip: never
        if (new File(d, DRIVER_FROM_USER).isFile()) return true;
        if (new File(d, DRIVER_FROM_NET).isFile()) return false;
        // [D3] KB DRV-04: installed by the driver manager (from a zip / downloaded) or bundled: never pruned (their source is not in Download/)
        String[] org = VkDrivers.readOrigin(d); if (org != null) return "import".equals(org[0]);
        try { org.json.JSONArray pk = new org.json.JSONObject(readSmall(new File(dir, "manifest.json"))).getJSONArray("packages");
            for (int i = 0; i < pk.length(); i++) if (name.equals(pk.getJSONObject(i).optString("name"))) return false; } catch (Exception e) { /* no cached manifest */ }
        return true;
    }
    // The player's packages whose source (Download/<DATA_DIR>/drivers/<name>/ or <name>.zip) is gone are removed; a saved choice of one falls back to
    // the default (the pref is dropped, defaultDriver decides). Nothing happens when the data folder cannot be listed (no file access yet).
    private void pruneDrivers(SharedPreferences p, File dir) {
        File src = new File(Environment.getExternalStorageDirectory(), "Download/" + DATA_DIR + "/drivers");
        if (src.getParentFile() == null || src.getParentFile().listFiles() == null) return;
        for (String name : driverPackages()) {
            if (new File(src, name).isDirectory() || new File(src, name + ".zip").isFile() || !userDriver(dir, name)) continue;
            deleteDriverTree(new File(dir, name));
            crumb("driver package " + name + ": gone from " + src.getName() + "/, its copy removed");
            if (name.equals(p.getString("driver", null))) { p.edit().remove("driver").apply(); crumb("driver: the saved choice " + name + " was removed, back to the default " + defaultDriver()); }
        }
    }
    // The gear's "Delete driver" (a player's package): the private copy and its source in Download/<DATA_DIR>/drivers (else the next start imports it
    // again); a chosen one falls back to the default. True when the copy is gone; a source that could not be deleted is logged.
    private boolean deleteUserDriver(String name) {
        File src = new File(Environment.getExternalStorageDirectory(), "Download/" + DATA_DIR + "/drivers");
        File sd = new File(src, name), sz = new File(src, name + ".zip");
        if (sd.isDirectory()) deleteDriverTree(sd);
        if (sz.isFile()) sz.delete();
        if (sd.exists() || sz.exists()) android.util.Log.e("dm", "driver package " + name + ": its source in " + src + " could not be deleted");
        File d = new File(new File(getFilesDir(), "drivers"), name); deleteDriverTree(d);
        SharedPreferences p = doomPrefs();
        if (name.equals(p.getString("driver", null))) p.edit().remove("driver").apply();
        // one the manifest updater fetched must not come back with the next manifest (as DriverManager.delete)
        java.util.Set<String> rm = new java.util.HashSet<>(p.getStringSet("driver_removed", java.util.Collections.emptySet())); rm.add(name);
        p.edit().putStringSet("driver_removed", rm).apply();
        crumb("driver package " + name + ": deleted by the player");
        return !d.exists();
    }
    // Every package but the APK's own (bundled Turnip): the gear's "Delete driver" list. Issue #23: it offered only the packages imported from
    // Download/.../drivers (userDriver), so the ones installed with "Install from file" (origin "file") or downloaded were missing from it.
    private String[] userDriverPackages() {
        java.util.List<String> bundled;
        try { String[] b = getAssets().list("drivers"); bundled = b != null ? java.util.Arrays.asList(b) : java.util.Collections.emptyList(); }
        catch (IOException e) { bundled = java.util.Collections.emptyList(); }
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        for (String n : driverPackages()) {
            String[] org = VkDrivers.readOrigin(new File(new File(getFilesDir(), "drivers"), n));
            if (!bundled.contains(n) && !(org != null && "bundled".equals(org[0]))) out.add(n);
        }
        return out.toArray(new String[0]);
    }

    // [D3] (from the DOOM 2016 port) adrenotools package helpers: a folder with a .so; unpack a zip (meta.json + library, at the zip
    // root or in one folder) into out/.
    static boolean hasDriverLib(File d) { File[] fs = d.listFiles(); if (fs != null) for (File f : fs) if (f.getName().endsWith(".so")) return true; return false; }
    static void deleteDriverTree(File f) { File[] fs = f.listFiles(); if (fs != null) for (File c : fs) deleteDriverTree(c); f.delete(); }
    static void unzipDriver(java.io.InputStream src, File out) throws java.io.IOException {
        File tmp = new File(out.getPath() + ".tmp"); deleteDriverTree(tmp); tmp.mkdirs();
        try (java.util.zip.ZipInputStream z = new java.util.zip.ZipInputStream(src)) {
            java.util.zip.ZipEntry e; byte[] buf = new byte[1 << 16];
            while ((e = z.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                // [DOOM] also the helper libraries a driver may ship next to it (versioned lib*.so.N) and its json / text files
                String n = new File(e.getName()).getName();
                if (!(n.endsWith(".so") || n.matches(".+\\.so\\.[0-9][0-9.]*") || n.endsWith(".json") || n.endsWith(".txt"))) continue;
                try (java.io.OutputStream os = new java.io.FileOutputStream(new File(tmp, n))) { int k; while ((k = z.read(buf)) > 0) os.write(buf, 0, k); }
            }
        }
        if (!hasDriverLib(tmp)) { deleteDriverTree(tmp); throw new java.io.IOException("no driver library in the package"); }
        deleteDriverTree(out); if (!tmp.renameTo(out)) throw new java.io.IOException("rename failed: " + out);
    }

    // [D3] KB DRV-02 / DRV-04 / DRV-07 / DRV-09: the shared Vulkan driver code of DOOM 2016 (frontend-common VkDrivers / DriverManager, its
    // BUGS_AND_FIXES 2.22 / 2.25 / 2.39 / 2.56) through the part of the shared GearHost it needs (GearHost.java here: D3 keeps its own gear dialog,
    // the driver section in it is DOOM's). VkDrivers: the start (prepare / choose: bundled packages, imports, manifest, hardware check, crash
    // guard), the watch after the start (gameStarted: guard cleared at the first frames, the fallback dialog, the in-process fallback after
    // a failed Vulkan start), graphicsFailed on the start error; DriverManager: "Manage drivers…" (list, delete, install from zip, Download…).
    // D3's own: issue #9 pruning (pruneDrivers) and its "Delete a driver…" (the package's source in Download/ goes too).
    private VkDrivers vk;
    VkDrivers vkDrivers() { if (vk == null) vk = new VkDrivers(driverHost); return vk; }
    private final float[] driverStats = new float[4];
    final GearHost driverHost = new GearHost() {
        @Override public Activity activity() { return DmActivity.this; }
        @Override public String dataDirName() { return DATA_DIR; }
        @Override public SharedPreferences gamePrefs() { return doomPrefs(); }
        @Override public boolean libraryLoaded() { return libraryLoaded; }
        @Override public boolean started() { return started; }
        @Override public void crumb(String line) { DmActivity.this.crumb(line); }
        @Override public void immersive() { immersiveBars(); }
        @Override public VkDrivers drivers() { return vkDrivers(); }
        @Override public String driverStatus() { if (!libraryLoaded) return null; try { return nativeDriverStatus(); } catch (Throwable t) { return null; } }
        @Override public float[] frameStats() { if (!libraryLoaded) return null; try { nativeFrameStats(driverStats); return driverStats; } catch (Throwable t) { return null; } }
        @Override public String defaultDriver(VkDrivers d) { return DmActivity.this.defaultDriver(); }
        @Override public boolean driverMultiPick() { return true; }   // issue #30: several zips at once (onActivityResult below hands the Intent)
    };
    // the driver manager's file pick (DriverManager.pickFile -> ACTION_OPEN_DOCUMENT)
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == DriverManager.REQ_ZIP) DriverManager.picked(driverHost, result == RESULT_OK ? data : null);   // one zip (getData) or several (ClipData)
    }
    // The gear's driver list as DOOM 2016's (frontend-common GearPages.driver): packages that cannot run here (VkDrivers.problem) are not offered,
    // a line lists them with the reason; want = the choice to keep checked after the driver manager changed the list (null = the saved one).
    private void driverList(LinearLayout drvBox, String want, String[][] names, RadioGroup[] g) {
        VkDrivers d = vkDrivers(); drvBox.removeAllViews();
        java.util.ArrayList<String> offered = new java.util.ArrayList<>(); StringBuilder hiddenWhy = new StringBuilder();
        for (String n : d.packages()) { String why = d.problem(n); if (why == null) offered.add(n); else hiddenWhy.append("\n- ").append(d.label(n)).append(": ").append(d.reasonText(why)); }
        names[0] = offered.toArray(new String[0]);
        if (hiddenWhy.length() > 0) note(drvBox, Ui.t(this, "Скрыты (не подходят этому телефону, " + VkDrivers.hardwareSummary() + "):",
            "Hidden (cannot run on this phone, " + VkDrivers.hardwareSummary() + "):") + hiddenWhy);
        String[] labels = new String[names[0].length + 1]; labels[0] = GearText.s(this, "gear_driver_system");
        for (int i = 0; i < names[0].length; i++) labels[i + 1] = d.label(names[0][i]);
        String cur = want != null && (want.isEmpty() || offered.contains(want)) ? want : doomPrefs().getString("driver", defaultDriver());
        int at = 0; for (int i = 0; i < names[0].length; i++) if (names[0][i].equals(cur)) at = i + 1;
        g[0] = radios(drvBox, labels, 7000, at, false);
    }
    private static String driverPicked(String[][] names, RadioGroup[] g) { int k = g[0] == null ? 0 : g[0].getCheckedRadioButtonId() - 7000; return k > 0 && k <= names[0].length ? names[0][k - 1] : ""; }

    // [D3] Gear dialog of Diablo III (showD3Settings). Texts are string resources (res/values/d3_settings.xml English, values-ru
    // Russian); the dialog's own language follows the phone or the "Menu language" option (pref "ui_lang", applies at once: the
    // dialog reopens in it). Options and how they reach the game:
    //   next launch (SharedPreferences "doom_graphics" -> environment before the library loads, applyDoomSettings; dm/env still wins):
    //     game language (DM_LANG -> hle_oe.c GetDesiredLanguage), resolution = Switch mode (DM_OPMODE 1 docked 1600x900 / 0 handheld
    //     720p; the labels show the size for the picked picture shape, widescreen W x 900 / W*4/5 x 720: d3RenderSize), frame rate limit (DM_PRESENT_MAX_HZ 30 / 60 / 120 -> hle_nvn.c), sharpening (DM_GFX_SHARPEN -> RCAS in vulkan_present.cpp),
    //     Vulkan driver (DM_VK_DRIVER -> vk_driver.c), vibration (DM_RUMBLE), native screen resolution (experimental, DM_D3_HEIGHT=native -> hle_d3.c);
    //   live and at the next launch: upscale off / auto (DM_GFX_UPSCALE, nativeSetUpscale -> vulkan_present.cpp), anisotropic filtering x4
    //     (DM_GFX_ANISO, nativeSetAniso -> xbg_game.cpp), CPU cores (DM_CPU_CORES, nativeCpuCores), game dynamic resolution (DM_D3_DRS,
    //     nativeSetD3Drs -> hle_d3_drs.c);
    //   immediately: picture shape (16:9 bars / stretched: the SurfaceView size, applyAspectLayout), and "doom_controls" read by
    //     D3PadView.reloadSettings: FPS counter, stick dead-zone compensation, settings button look (normal / faded + opacity),
    //     control layout ("d3_layout" touch / gamepad, on pick), skill icons on the buttons ("d3_icons", hle_d3_icons.c via nativeD3Icons), layout opacity / size ("d3_opacity" / "d3_scale" %, live sliders),
    //     touch walking hero height / depth correction ("d3_hero_y" / "d3_depth" %, live), menu swipes ("d3_menu_swipe" stick / d-pad);
    //     "Edit control positions" saves the dialog and puts the pad in its edit mode (positions "d3_pos_<layout>_<group>").
    // The Odin test package uses separate preferences and saves. Leave upstream builds at 30/60.
    static final boolean ODIN = "org.diablo3.odin".equals(BuildConfig.APPLICATION_ID);
    static final int[] D3_FPS_LIMITS = ODIN ? new int[] {30, 60, 120} : new int[] {30, 60};
    static final String[] D3_LANG_CODES = {"", "ru", "en-US", "en-GB"};
    static final String[] D3_LANG_LABELS = {null /* d3_system */, "Русский", "English (US)", "English (UK)"};   // game languages keep their own names
    static final String[] D3_UI_LANGS = {"", "ru", "en", "zh"};
    static final String[] D3_UI_LANG_LABELS = {null /* d3_system */, "Русский", "English", "简体中文"};
    static final int[] D3_SHARPEN_LABELS = {R.string.d3_off, R.string.d3_low, R.string.d3_medium, R.string.d3_high};   // SHARPEN_STOPS
    static final int[] D3_DZ_LABELS = {R.string.d3_dz_none, R.string.d3_dz_small, R.string.d3_dz_medium, R.string.d3_dz_large};   // DEADZONES
    static final int[] D3_GEAR_LABELS = {R.string.d3_gear_normal, R.string.d3_gear_faded};   // DoomPadView.GEAR_*
    private int d3FpsLimit() {
        int cap = doomPrefs().getInt("fps_limit", ODIN ? 120 : 60);
        for (int v : D3_FPS_LIMITS) if (cap == v) return cap;
        return 60;
    }
    static final String[] D3_CPU_MODES = {"auto", "big", "all"};   // [cpu-place] DM_CPU_CORES; pref "cpu_cores" = the index
    static final int[] D3_CPU_LABELS = {R.string.d3_cpu_auto, R.string.d3_cpu_big, R.string.d3_cpu_all};
    private int d3CpuCores() { return Math.max(0, Math.min(D3_CPU_MODES.length - 1, doomPrefs().getInt("cpu_cores", 0))); }
    // [D3] The game's render size, as the native side picks it: docked 1600x900, handheld 1280x720; widescreen (aspect 2, DM_D3_WIDE=1,
    // hle_d3.c dm_d3_wide_install) W x 900 with W = front_game_res(1) (front_android.c: 900 x screen aspect, rounded to 8, max 4096)
    // rounded to 16 (max 3200), or for a screen narrower than 16:9 900 x its aspect rounded to 16, at least 1200 (4:3); 4:3 (aspect 3,
    // DM_D3_WIDE=4:3) 1200x900; handheld (W x 4/5 rounded to 16) x 720. 2400x1080 -> 2000x900 / 1600x720, 2048x1536 -> 1200x900 / 960x720.
    // Native screen resolution (native, DM_D3_HEIGHT=native): height = the screen's short side (720..2160, even), width = that 900-high width
    // x height / 900 rounded to 16 (max 4096): 2400x1080 widescreen -> 2400x1080 / 1920x864, 16:9 -> 1920x1080.
    static int[] d3RenderSize(int aspect, boolean handheld, int sw, int sh, int resTier) {
        int w = 1600;
        if (aspect == 3) w = 1200;
        else if (aspect == 2 && sw > 0 && sh > 0 && (long) sw * 9 > (long) sh * 16) {
            long bw = Math.round(900.0 * sw / sh / 8) * 8; if (bw > 4096) bw = 4096;
            w = (int) Math.min(3200, (bw + 8) / 16 * 16);
        } else if (aspect == 2 && sw > 0 && sh > 0 && (long) sw * 9 < (long) sh * 16) w = (int) Math.max(1200, Math.round(900.0 * sw / sh / 16) * 16);
        int reqH = D3_RES_HEIGHTS[Math.max(0, Math.min(D3_RES_HEIGHTS.length - 1, resTier))];
        int h = reqH == 0 ? ((sh >= 720 && sh <= 2160) ? (sh & ~1) : 900) : reqH;
        if (h != 900) { w = (int) Math.min(4096, Math.round((double) w * h / 900.0 / 16) * 16); }
        if (w == 1600 && h == 900) return handheld ? new int[] {1280, 720} : new int[] {1600, 900};
        return handheld ? new int[] {(w * 4 / 5 + 8) / 16 * 16, (h * 4 / 5 + 4) / 8 * 8} : new int[] {w, h};
    }
    @SuppressWarnings("deprecation")
    private int[] screenSize() {   // landscape: the long side first (the size the game's surface had at start)
        int w, h;
        if (android.os.Build.VERSION.SDK_INT >= 30) { android.graphics.Rect b = getWindowManager().getCurrentWindowMetrics().getBounds(); w = b.width(); h = b.height(); }
        else { android.graphics.Point pt = new android.graphics.Point(); getWindowManager().getDefaultDisplay().getRealSize(pt); w = pt.x; h = pt.y; }   // [D3] Android 10 build
        return new int[] {Math.max(w, h), Math.min(w, h)};
    }
    // The running game's render size (as the native side picks it); null before the game starts.
    int[] d3RenderSize() {
        if (startedAspect < 0) return null;
        int[] sc = screenSize();
        return d3RenderSize(startedAspect, startedHandheld, sc[0], sc[1], startedResTier);
    }
    SurfaceView gameSurface() { return view; }
    private void d3ModeLabels(RadioGroup modeG, android.content.Context ui, int aspect, int resTier) {
        int[] sc = screenSize(), dk = d3RenderSize(aspect, false, sc[0], sc[1], resTier), hh = d3RenderSize(aspect, true, sc[0], sc[1], resTier);
        ((RadioButton) modeG.getChildAt(0)).setText(ui.getString(R.string.d3_mode_docked, dk[0] + "×" + dk[1]));
        ((RadioButton) modeG.getChildAt(1)).setText(ui.getString(R.string.d3_mode_handheld, hh[0] + "×" + hh[1]));
    }
    // Resources in the dialog's language: the phone's, or the one picked in the dialog (also D3PadView's labels).
    android.content.Context d3Ui() {
        String l = doomPrefs().getString("ui_lang", "");
        if (l.isEmpty()) return this;
        android.content.res.Configuration c = new android.content.res.Configuration(getResources().getConfiguration());
        c.setLocale(Locale.forLanguageTag(l));
        return createConfigurationContext(c);
    }
    private static int indexOf(String[] v, String x) { for (int i = 0; i < v.length; i++) if (v[i].equals(x)) return i; return 0; }
    private static int indexOf(int[] v, int x) { for (int i = 0; i < v.length; i++) if (v[i] == x) return i; return 0; }
    private String d3RomfsDir() {
        return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), DATA_DIR + "/romfs").getAbsolutePath();
    }
    private File ensureHdTexWeights() throws IOException {
        File out = new File(getFilesDir(), "d3_sr2x.bin");
        try (java.io.InputStream in = getAssets().open("d3_sr2x.bin")) {
            byte[] data = in.readAllBytes();
            if (out.length() != data.length) {
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) { fos.write(data); }
            }
        }
        return out;
    }
    private int[] parseHdPackInfo() {
        int[] r = {0, 0, 0};
        if (!libraryLoaded) return r;
        try {
            String[] p = nativeHdTexPackInfo(d3RomfsDir()).split("\\|", -1);
            for (int i = 0; i < 3 && i < p.length; i++) r[i] = Integer.parseInt(p[i]);
        } catch (Throwable ignored) {}
        return r;
    }
    private String formatHdPackStatus(android.content.Context ui, int[] info) {
        int total = info[0] + info[1];
        if (total == 0) return ui.getString(R.string.d3_hdtex_empty);
        String state = info[0] > 0 ? ui.getString(R.string.d3_hdtex_on) : ui.getString(R.string.d3_hdtex_off);
        return ui.getString(R.string.d3_hdtex_ready, total, info[2], state);
    }
    private void startHdTexBuilder(android.content.Context ui, int preset, Runnable onDone) {
        if (!libraryLoaded) return;
        String weightsPath = "";
        if (preset < 2) {
            try { weightsPath = ensureHdTexWeights().getAbsolutePath(); }
            catch (IOException e) { android.widget.Toast.makeText(this, "Missing d3_sr2x.bin: " + e.getMessage(), android.widget.Toast.LENGTH_LONG).show(); return; }
        }
        if (nativeHdTexStart(d3RomfsDir(), weightsPath, preset) != 0) {
            android.widget.Toast.makeText(this, "HD texture builder already running", android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        LinearLayout panel = new LinearLayout(this); panel.setOrientation(LinearLayout.VERTICAL); panel.setPadding(48, 28, 48, 12);
        android.widget.ProgressBar bar = new android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000); bar.setIndeterminate(true);
        TextView msg = new TextView(this); msg.setPadding(0, 16, 0, 0); msg.setText("Indexing archives…");
        panel.addView(bar); panel.addView(msg);
        final boolean[] stopped = {false};
        AlertDialog prog = new AlertDialog.Builder(this)
            .setTitle(ui.getString(R.string.d3_hdtex_building))
            .setView(panel)
            .setCancelable(false)
            .setNegativeButton(ui.getString(R.string.d3_cancel), (d, w) -> nativeHdTexCancel())
            .show();
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        Runnable poll = new Runnable() {
            @Override public void run() {
                if (stopped[0]) return;
                String raw = "";
                try { raw = nativeHdTexStatus(); } catch (Throwable ignored) {}
                String[] f = raw.split("\\|", 6);
                int st = f.length > 0 ? Integer.parseInt(f[0]) : -1;
                int done = f.length > 1 ? Integer.parseInt(f[1]) : 0;
                int tot = f.length > 2 ? Integer.parseInt(f[2]) : 0;
                int tps10 = f.length > 3 ? Integer.parseInt(f[3]) : 0;
                int eta = f.length > 4 ? Integer.parseInt(f[4]) : 0;
                String text = f.length > 5 ? f[5] : "";
                if (tot > 0) {
                    bar.setIndeterminate(false);
                    bar.setProgress((int) Math.min(1000L, (long) done * 1000L / tot));
                    int pct = (int) Math.min(100L, (long) done * 100L / tot);
                    String rate = tps10 > 0 ? String.format(Locale.US, " · %.1f tex/s", tps10 / 10.0) : "";
                    String etaStr = eta > 0 ? String.format(Locale.US, " · %dm %02ds left", eta / 60, eta % 60) : "";
                    msg.setText(done + " / " + tot + " (" + pct + "%)" + rate + etaStr);
                } else {
                    bar.setIndeterminate(true);
                    msg.setText(text);
                }
                if (st == 1) {
                    h.postDelayed(this, 250);
                } else {
                    stopped[0] = true;
                    getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    if (prog.isShowing()) prog.dismiss();
                    android.widget.Toast.makeText(DmActivity.this, (st == 2 && started) ? ui.getString(R.string.d3_hdtex_restart) : text, android.widget.Toast.LENGTH_LONG).show();
                    if (onDone != null) onDone.run();
                }
            }
        };
        h.postDelayed(poll, 250);
    }
    private boolean odinProfilePromptShowing = false;
    private boolean maybePromptOdinProfileOnFirstStart() {
        if (odinProfilePromptShowing) return true;
        SharedPreferences p = doomPrefs();
        if (p.getBoolean("odin_profile_chosen", false) || p.getBoolean("odin_native_120_r2", false)) return false;
        odinProfilePromptShowing = true;
        android.content.Context ui = d3Ui();
        new AlertDialog.Builder(this)
            .setTitle(ui.getString(R.string.odin_profile_title))
            .setMessage(ui.getString(R.string.odin_profile_msg))
            .setCancelable(false)
            .setPositiveButton(ui.getString(R.string.odin_profile_max), (d, w) -> {
                SharedPreferences.Editor ed = p.edit()
                    .putBoolean("handheld", false)
                    .putBoolean("d3_native_res", false)
                    .putInt("d3_res_tier", 4)
                    .putBoolean("d3_drs", false)
                    .putInt("d3_upscale", 0)
                    .putInt("fps_limit", 120)
                    .putInt("d3_aniso_level", 16)
                    .putBoolean("d3_aniso", true)
                    .putInt("d3_lod_bias", -5)
                    .putBoolean("d3_shadows", true)
                    .putBoolean("d3_fxaa", false)
                    .putInt("d3_grade", 1)
                    .putInt("d3_present", 2)
                    .putString("d3_density", "1.5")
                    .putBoolean("odin_native_120_r2", true)
                    .putBoolean("odin_r3_defaults", true)
                    .putBoolean("odin_r12_density", true)
                    .putBoolean("odin_profile_chosen", true);
                if (p.getInt("aspect", 0) == 3) ed.putInt("aspect", 0);
                ed.apply();
                crumb("D3 Odin: selected Odin 3 Max Quality profile (1440p, 120 Hz, 16x AF, -0.5 LOD, 2048px shadows, FXAA off, OLED Rich, inline present, PC-like monster density x1.5)");
                odinProfilePromptShowing = false;
                startHost();
            })
            .setNegativeButton(ui.getString(R.string.odin_profile_std), (d, w) -> {
                p.edit().putBoolean("odin_profile_chosen", true).apply();
                odinProfilePromptShowing = false;
                startHost();
            })
            .show();
        return true;
    }
    private boolean hdTexPromptShowing = false;
    private boolean maybePromptHdTexOnFirstStart() {
        if (hdTexPromptShowing) return true;
        SharedPreferences p = doomPrefs();
        if (p.getBoolean("d3_hdtex_prompted", false)) return false;
        File romfs = new File(d3RomfsDir());
        File cpks = new File(romfs, "CPKs");
        String[] cpkList = cpks.isDirectory() ? cpks.list() : null;
        if (cpkList == null || cpkList.length == 0) return false;
        int[] info = parseHdPackInfo();
        if (info[0] + info[1] > 0) { p.edit().putBoolean("d3_hdtex_prompted", true).apply(); return false; }
        File upd2 = new File(romfs, "Update2/CPKs");
        String[] u2 = upd2.isDirectory() ? upd2.list() : null;
        if (u2 != null) for (String n : u2) {
            if (n.toLowerCase(Locale.US).startsWith("ps4textures")) {
                p.edit().putBoolean("d3_hdtex_prompted", true).apply();
                return false;
            }
        }
        hdTexPromptShowing = true;
        android.content.Context ui = d3Ui();
        new AlertDialog.Builder(this)
            .setTitle(ui.getString(R.string.d3_hdtex_first_title))
            .setMessage(ui.getString(R.string.d3_hdtex_first_msg))
            .setCancelable(false)
            .setPositiveButton(ui.getString(R.string.d3_hdtex_first_build), (d, w) -> {
                String[] choices = {
                    ui.getString(R.string.d3_hdtex_p0),
                    ui.getString(R.string.d3_hdtex_p1),
                    ui.getString(R.string.d3_hdtex_p2)
                };
                new AlertDialog.Builder(this)
                    .setTitle(ui.getString(R.string.d3_hdtex_pick_title))
                    .setCancelable(false)
                    .setItems(choices, (d2, which) -> {
                        p.edit().putBoolean("d3_hdtex_prompted", true).apply();
                        startHdTexBuilder(ui, which, () -> { hdTexPromptShowing = false; startHost(); });
                    })
                    .setNegativeButton(ui.getString(R.string.d3_cancel), (d2, w2) -> {
                        p.edit().putBoolean("d3_hdtex_prompted", true).apply();
                        hdTexPromptShowing = false;
                        startHost();
                    })
                    .show();
            })
            .setNegativeButton(ui.getString(R.string.d3_hdtex_first_skip), (d, w) -> {
                p.edit().putBoolean("d3_hdtex_prompted", true).apply();
                hdTexPromptShowing = false;
                startHost();
            })
            .show();
        return true;
    }
    private static String when(android.content.Context ui, int label, boolean now) {
        return ui.getString(R.string.d3_label_fmt, ui.getString(label), ui.getString(now ? R.string.d3_when_now : R.string.d3_when_next));
    }
    private TextView heading(LinearLayout box, String text) { TextView t = new TextView(this); t.setText(text); t.setPadding(0, 24, 0, 0); box.addView(t); return t; }
    private TextView note(LinearLayout box, String text) { TextView t = new TextView(this); t.setText(text); t.setAlpha(0.7f); box.addView(t); return t; }
    private RadioGroup radios(LinearLayout box, String[] labels, int idBase, int checked, boolean horizontal) {
        RadioGroup g = new RadioGroup(this); g.setOrientation(horizontal ? RadioGroup.HORIZONTAL : RadioGroup.VERTICAL);
        for (int i = 0; i < labels.length; i++) { RadioButton r = new RadioButton(this); r.setText(labels[i]); r.setId(idBase + i); g.addView(r); }
        g.check(idBase + Math.min(Math.max(0, checked), labels.length - 1)); box.addView(g); return g;
    }
    private static String[] texts(android.content.Context ui, int[] ids) { String[] s = new String[ids.length]; for (int i = 0; i < ids.length; i++) s[i] = ui.getString(ids[i]); return s; }
    private static int picked(RadioGroup g, int idBase, int n) { return Math.min(Math.max(0, g.getCheckedRadioButtonId() - idBase), n - 1); }

    void showD3Settings() {
        runOnUiThread(() -> {
            android.content.Context ui = d3Ui();
            SharedPreferences p = doomPrefs(), cp = getSharedPreferences("doom_controls", MODE_PRIVATE);
            LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(48, 24, 48, 0);
            heading(box, when(ui, R.string.d3_ui_lang, true));
            String[] uiLabels = D3_UI_LANG_LABELS.clone(); uiLabels[0] = ui.getString(R.string.d3_system);
            final String uiWas = p.getString("ui_lang", "");
            RadioGroup uiG = radios(box, uiLabels, 9100, indexOf(D3_UI_LANGS, uiWas), true);
            heading(box, when(ui, R.string.d3_game_lang, false));
            String[] langLabels = D3_LANG_LABELS.clone(); langLabels[0] = ui.getString(R.string.d3_system);
            RadioGroup langG = radios(box, langLabels, 5000, indexOf(D3_LANG_CODES, p.getString("lang", "")), true);
            note(box, ui.getString(R.string.d3_game_lang_note));
            heading(box, when(ui, R.string.d3_mode, false));
            RadioGroup modeG = radios(box, new String[] {"", ""}, 1000, p.getBoolean("handheld", false) ? 1 : 0, false);
            note(box, ui.getString(R.string.d3_mode_note));
            // Render resolution tier (hle_d3.c DM_D3_HEIGHT): 900p / Native / 1200p / 1260p / 1440p; next launch
            heading(box, when(ui, R.string.d3_res_tier, false));
            RadioGroup resG = radios(box, new String[] {"900p", ui.getString(R.string.d3_res_native), "1200p", "1260p", "1440p"}, 8800, d3ResTier(p), true);
            note(box, ui.getString(R.string.d3_res_tier_note));
            d3ModeLabels(modeG, ui, p.getInt("aspect", 0), d3ResTier(p));   // the size the next launch renders at
            heading(box, when(ui, R.string.d3_aspect, true));
            RadioGroup aspG = radios(box, new String[] {ui.getString(R.string.d3_aspect_bars), ui.getString(R.string.d3_aspect_stretch), ui.getString(R.string.d3_aspect_wide), ui.getString(R.string.d3_aspect_43)}, 8000, p.getInt("aspect", 0), false);
            note(box, ui.getString(R.string.d3_aspect_wide_note));
            CheckBox stretchL = new CheckBox(this); stretchL.setText(when(ui, R.string.d3_stretch_loading, false)); stretchL.setChecked(p.getBoolean("d3_stretch_loading", true)); box.addView(stretchL);
            aspG.setOnCheckedChangeListener((g, id) -> d3ModeLabels(modeG, ui, id - 8000, picked(resG, 8800, D3_RES_HEIGHTS.length)));
            resG.setOnCheckedChangeListener((g, id) -> d3ModeLabels(modeG, ui, picked(aspG, 8000, 4), id - 8800));
            heading(box, when(ui, R.string.d3_sharpen, false));
            RadioGroup sh = radios(box, texts(ui, D3_SHARPEN_LABELS), 2000, p.getInt("sharpen", 0), true);
            // Upscale to the screen (vulkan_present.cpp namespace upscale): off = the compositor stretch, auto = FSR 1 (GSR dropped 15.11); live
            heading(box, when(ui, R.string.d3_upscale, true));
            RadioGroup upG = radios(box, new String[] {ui.getString(R.string.d3_off), ui.getString(R.string.d3_upscale_auto)}, 9600, Math.max(0, Math.min(1, p.getInt("d3_upscale", 0))), true);
            note(box, ui.getString(R.string.d3_upscale_note));
            // Anisotropic filtering (xbg_game.cpp namespace aniso): Off / 4x / 8x / 16x; live
            heading(box, when(ui, R.string.d3_aniso_title, true));
            int anisoAt = indexOf(D3_ANISO_LEVELS, d3AnisoLevel(p));
            RadioGroup anisoG = radios(box, new String[] {ui.getString(R.string.d3_off), "4×", "8×", "16×"}, 8600, anisoAt < 0 ? 0 : anisoAt, true);
            note(box, ui.getString(R.string.d3_aniso_note));
            // Texture LOD bias (xbg_game.cpp namespace lodbias): Off / -0.5 / -1.0; live
            heading(box, when(ui, R.string.d3_lod_bias, true));
            int lodAt = indexOf(D3_LOD_TENTHS, d3LodTenths(p));
            RadioGroup lodG = radios(box, new String[] {ui.getString(R.string.d3_off), "-0.5", "-1.0"}, 8700, lodAt < 0 ? 0 : lodAt, true);
            note(box, ui.getString(R.string.d3_lod_bias_note));
            // Sharper shadows (2048x2048 shadow map + graphics heap expansion, hle_d3_clock.c DM_D3_SHADOWS); next launch
            CheckBox shadowC = new CheckBox(this); shadowC.setText(when(ui, R.string.d3_shadows, false)); shadowC.setChecked(p.getBoolean("d3_shadows", false)); box.addView(shadowC);
            note(box, ui.getString(R.string.d3_shadows_note));
            // Console FXAA blur filter (xbg_game.cpp DM_D3_FXAA); next launch
            CheckBox fxaaC = new CheckBox(this); fxaaC.setText(when(ui, R.string.d3_fxaa, false)); fxaaC.setChecked(p.getBoolean("d3_fxaa", !ODIN)); box.addView(fxaaC);
            note(box, ui.getString(R.string.d3_fxaa_note));
            // OLED color & debanding (vulkan_present.cpp DM_GFX_GRADE); live
            heading(box, when(ui, R.string.d3_grade_title, true));
            RadioGroup gradeG = radios(box, new String[] {ui.getString(R.string.d3_off), ui.getString(R.string.d3_grade_rich), ui.getString(R.string.d3_grade_filmic)}, 8900, Math.max(0, Math.min(2, p.getInt("d3_grade", 0))), true);
            note(box, ui.getString(R.string.d3_grade_note));
            // 2x AI HD Textures (d3_hdtex.c + d3_hdtex_vk.cpp); next launch
            heading(box, when(ui, R.string.d3_hdtex_title, false));
            final int[] hdInit = parseHdPackInfo();
            CheckBox hdC = new CheckBox(this); hdC.setText(when(ui, R.string.d3_hdtex_enable, false));
            hdC.setChecked(hdInit[0] > 0); hdC.setEnabled(hdInit[0] + hdInit[1] > 0); box.addView(hdC);
            final TextView hdStatusT = note(box, formatHdPackStatus(ui, hdInit));
            LinearLayout hdBtns = new LinearLayout(this); hdBtns.setOrientation(LinearLayout.HORIZONTAL);
            android.widget.Button hdBuildB = new android.widget.Button(this); hdBuildB.setText(ui.getString(R.string.d3_hdtex_build)); hdBuildB.setAllCaps(false); hdBtns.addView(hdBuildB);
            android.widget.Button hdClearB = new android.widget.Button(this); hdClearB.setText(ui.getString(R.string.d3_hdtex_clear)); hdClearB.setAllCaps(false);
            hdClearB.setVisibility(hdInit[0] + hdInit[1] > 0 ? View.VISIBLE : View.GONE); hdBtns.addView(hdClearB);
            box.addView(hdBtns);
            note(box, ui.getString(R.string.d3_hdtex_note));
            Runnable refreshHd = () -> {
                int[] info = parseHdPackInfo();
                boolean hasPack = info[0] + info[1] > 0;
                hdC.setEnabled(hasPack); hdC.setChecked(info[0] > 0);
                hdStatusT.setText(formatHdPackStatus(ui, info));
                hdClearB.setVisibility(hasPack ? View.VISIBLE : View.GONE);
            };
            hdBuildB.setOnClickListener(v -> {
                String[] choices = {
                    ui.getString(R.string.d3_hdtex_p0),
                    ui.getString(R.string.d3_hdtex_p1),
                    ui.getString(R.string.d3_hdtex_p2),
                    ui.getString(R.string.d3_hdtex_p3)
                };
                new AlertDialog.Builder(this)
                    .setTitle(ui.getString(R.string.d3_hdtex_pick_title))
                    .setItems(choices, (d, which) -> startHdTexBuilder(ui, which, refreshHd))
                    .setNegativeButton(ui.getString(R.string.d3_cancel), null)
                    .show();
            });
            hdClearB.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setMessage(ui.getString(R.string.d3_hdtex_confirm_clear))
                .setPositiveButton(ui.getString(R.string.d3_driver_delete_yes), (d, w) -> {
                    if (libraryLoaded) nativeHdTexClear(d3RomfsDir());
                    refreshHd.run();
                    android.widget.Toast.makeText(this, ui.getString(R.string.d3_hdtex_deleted), android.widget.Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(ui.getString(R.string.d3_cancel), null).show());
            // The game's dynamic resolution (hle_d3_drs.c DM_D3_DRS); live
            CheckBox drsC = new CheckBox(this); drsC.setText(when(ui, R.string.d3_drs, true)); drsC.setChecked(p.getBoolean("d3_drs", true)); box.addView(drsC);
            note(box, ui.getString(R.string.d3_drs_note));
            // Frame output on its own thread (PERF-D07, DM_GFX_PRESENT_THREAD): auto = on, off by itself after two crashes of that thread
            heading(box, when(ui, R.string.d3_present, false));
            RadioGroup presentG = radios(box, new String[] {ui.getString(R.string.d3_present_auto), ui.getString(R.string.d3_present_on), ui.getString(R.string.d3_off)}, 9700, Math.max(0, Math.min(2, p.getInt("d3_present", 0))), true);
            note(box, ui.getString(R.string.d3_present_note));
            // Camera zoom (hle_d3_zoom.c DM_D3_ZOOM): 70..140 %, saved and applied live while the slider moves
            final int zoomWas = Math.max(70, Math.min(140, p.getInt("d3_zoom", 100)));
            final TextView zoomT = heading(box, ui.getString(R.string.d3_label_fmt, ui.getString(R.string.d3_zoom, zoomWas), ui.getString(R.string.d3_when_now)));
            android.widget.SeekBar zoomS = new android.widget.SeekBar(this); zoomS.setMax(70); zoomS.setProgress(zoomWas - 70); box.addView(zoomS);
            zoomS.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
                public void onProgressChanged(android.widget.SeekBar sb, int v, boolean user) {
                    int pct = v + 70;
                    zoomT.setText(ui.getString(R.string.d3_label_fmt, ui.getString(R.string.d3_zoom, pct), ui.getString(R.string.d3_when_now)));
                    p.edit().putInt("d3_zoom", pct).apply();
                    if (libraryLoaded && started) try { nativeSetD3Zoom(pct); } catch (UnsatisfiedLinkError e) { /* an older library */ }
                }
                public void onStartTrackingTouch(android.widget.SeekBar sb) {}
                public void onStopTrackingTouch(android.widget.SeekBar sb) {}
            });
            note(box, ui.getString(R.string.d3_zoom_note));
            CheckBox pinchZoomC = new CheckBox(this);
            pinchZoomC.setText(when(ui, R.string.d3_pinch_zoom, true));
            pinchZoomC.setChecked(p.getBoolean("d3_pinch_zoom", false));
            pinchZoomC.setOnCheckedChangeListener((v, on) -> {
                p.edit().putBoolean("d3_pinch_zoom", on).apply();
                if (!on) pinchStartDist = 0f;
            });
            box.addView(pinchZoomC);
            note(box, ui.getString(R.string.d3_pinch_zoom_note));
            // Conversation / lore dialog box + text size (hle_d3_ui.c DM_D3_DIALOG_SCALE): 100 / 125 / 150 / 175 %, live
            final int[] dlgStops = {100, 125, 150, 175};
            final String[] dlgLabels = {"100%", "125%", "150%", "175%"};
            int dlgCur = p.getInt("d3_dialog_scale", 100), dlgAt = 0;
            for (int i = 0; i < dlgStops.length; i++) if (dlgStops[i] == dlgCur) dlgAt = i;
            heading(box, when(ui, R.string.d3_dialog_scale, true));
            RadioGroup dlgG = radios(box, dlgLabels, 9780, dlgAt, true);
            dlgG.setOnCheckedChangeListener((g, id) -> {
                int idx = Math.max(0, Math.min(dlgStops.length - 1, id - 9780));
                int pct = dlgStops[idx];
                p.edit().putInt("d3_dialog_scale", pct).apply();
                if (libraryLoaded && started) try { nativeSetDialogScale(pct); } catch (UnsatisfiedLinkError ignored) {}
            });
            note(box, ui.getString(R.string.d3_dialog_scale_note));
            heading(box, when(ui, R.string.d3_fps_limit, true));   // [pace-vote] live: PaceVote.setCap in save
            String[] limLabels = new String[D3_FPS_LIMITS.length]; int limAt = 0;
            for (int i = 0; i < limLabels.length; i++) { limLabels[i] = String.valueOf(D3_FPS_LIMITS[i]); if (D3_FPS_LIMITS[i] == d3FpsLimit()) limAt = i; }
            RadioGroup fpsLim = radios(box, limLabels, 8500, limAt, true);
            final int fpsWas = d3FpsLimit();
            note(box, ui.getString(ODIN ? R.string.odin_fps_note : R.string.d3_fps_note));
            // [cpu-place] Which cores the game's threads may use (issue #23: some phones are faster with one, some with another); live
            heading(box, when(ui, R.string.d3_cpu_cores, true));
            RadioGroup cpuG = radios(box, texts(ui, D3_CPU_LABELS), 9500, d3CpuCores(), false);
            note(box, ui.getString(R.string.d3_cpu_cores_note));
            // Vulkan driver: the system one, or any adrenotools package under files/drivers/<name>/ (bundled Turnip 27, or imported from
            // Download/Diablo3Mobile/drivers), labelled with the name from its meta.json; below it, what the running game actually uses.
            heading(box, when(ui, R.string.d3_driver, false));
            // [D3] KB DRV-04: DOOM 2016's driver section (frontend-common GearPages.driver, its texts: GearText / Ui.t): the list (packages that
            // cannot run here hidden with the reason), what the running game uses, and "Manage drivers…" (DriverManager: installed packages, delete,
            // install from a zip, Download… from drivers/sources.json); the list is filled again when the manager changed it.
            pruneDrivers(p, new File(getFilesDir(), "drivers"));   // issue #9: a package deleted from Download/.../drivers while the game runs leaves the list now
            final LinearLayout drvBox = new LinearLayout(this); drvBox.setOrientation(LinearLayout.VERTICAL); box.addView(drvBox);
            final String[][] drvNames = {new String[0]}; final RadioGroup[] drvG = {null};
            driverList(drvBox, null, drvNames, drvG);
            String[] st = vkDrivers().status();
            if (st != null) {
                VkDrivers vd = vkDrivers(); boolean fell = !st[0].isEmpty() && "system".equals(st[1]);
                note(box, fell ? GearText.s(this, "gear_driver_active_fallback", vd.label(st[0]))
                               : GearText.s(this, "gear_driver_active", st[0].isEmpty() || "system".equals(st[1]) ? GearText.s(this, "gear_driver_system_short") : vd.label(st[0])));
                // (DOOM 2.25) why it fell back, or what the GPU reports for the custom driver (vk_driver.c verified it)
                if (fell || (st.length > 3 && !st[0].isEmpty())) note(box, (fell ? vd.reasonText(st[2]) + (st.length > 3 ? "; " : "") : "") + (st.length > 3 ? st[3] : ""));
            }
            android.widget.Button mgrDrv = new android.widget.Button(this); mgrDrv.setText(Ui.t(this, "Драйверы…", "Manage drivers…")); mgrDrv.setAllCaps(false); box.addView(mgrDrv);
            mgrDrv.setOnClickListener(v -> new DriverManager(vkDrivers(), () -> driverList(drvBox, driverPicked(drvNames, drvG), drvNames, drvG)).show());
            note(box, ui.getString(R.string.d3_driver_note));
            final String[] userDrv = userDriverPackages();   // [D3] issue #9 / #23: every package but the bundled one can be deleted here
            android.widget.Button delDrv = new android.widget.Button(this); delDrv.setText(ui.getString(R.string.d3_driver_delete));
            if (userDrv.length > 0) box.addView(delDrv);
            CheckBox rumble = new CheckBox(this); rumble.setText(when(ui, R.string.d3_rumble, false)); rumble.setChecked(p.getBoolean("rumble", false)); box.addView(rumble);
            // Controller face buttons (issue #36): by position as on the Switch, or by the letter printed on the pad (Xbox layout)
            heading(box, when(ui, R.string.d3_pad_layout, true));
            RadioGroup padLayG = radios(box, new String[] {ui.getString(R.string.d3_pad_layout_switch), ui.getString(R.string.d3_pad_layout_letter)}, 9800, Math.max(0, Math.min(1, p.getInt("d3_pad_layout", 0))), true);
            note(box, ui.getString(R.string.d3_pad_layout_note));
            CheckBox fps = new CheckBox(this); fps.setText(when(ui, R.string.d3_fps_counter, true)); fps.setChecked(cp.getBoolean("fps", true)); box.addView(fps);
            // [front] the throttle dot beside the counter (frontend-common FpsOverlay, pad "fps_dot", on by default; only with the counter)
            CheckBox fpsDot = new CheckBox(this); fpsDot.setText(when(ui, R.string.d3_fps_dot, true)); fpsDot.setChecked(cp.getBoolean(FpsOverlay.PREF_DOT, true)); box.addView(fpsDot);
            TextView fpsDotNote = note(box, ui.getString(R.string.d3_fps_dot_note));
            int fpsIn = Math.round(28 * getResources().getDisplayMetrics().density);
            ((LinearLayout.LayoutParams) fpsDot.getLayoutParams()).leftMargin = fpsIn; ((LinearLayout.LayoutParams) fpsDotNote.getLayoutParams()).leftMargin = fpsIn;
            fpsDot.setEnabled(fps.isChecked()); fpsDotNote.setEnabled(fps.isChecked());
            fps.setOnCheckedChangeListener((v, on) -> { fpsDot.setEnabled(on); fpsDotNote.setEnabled(on); });
            CheckBox logsC = new CheckBox(this); logsC.setText(when(ui, R.string.d3_logs, false)); logsC.setChecked(p.getBoolean("d3_logs", true)); box.addView(logsC);   // CrashLog.logsOn
            note(box, ui.getString(R.string.d3_logs_note));
            // [D3] Multiplayer: local co-op on this phone with several controllers (players 2-4 on their own npads, as on a docked Switch) and
            // local wireless play with other phones on the same Wi-Fi / hotspot (nn::ldn over the LAN); both from the next launch
            heading(box, when(ui, R.string.d3_mp_pads, false));
            RadioGroup mpG = radios(box, new String[] {ui.getString(R.string.d3_mp_pads_off), ui.getString(R.string.d3_mp_pads_each), ui.getString(R.string.d3_mp_pads_touch)}, 9400, Math.max(0, Math.min(2, p.getInt("mp_pads", 0))), false);
            note(box, ui.getString(R.string.d3_mp_pads_note));
            CheckBox lanC = new CheckBox(this); lanC.setText(when(ui, R.string.d3_mp_lan, false)); lanC.setChecked(p.getBoolean("mp_lan", true)); box.addView(lanC);
            note(box, ui.getString(R.string.d3_mp_lan_note));
            // On-screen controls (D3PadView): layout touch / gamepad (applies when picked, the pad is visible behind the dialog), opacity and
            // size of the whole layout (live sliders), and the edit mode for positions (kept per layout).
            heading(box, when(ui, R.string.d3_layout, true));
            boolean touchWas = D3PadView.LAYOUT_TOUCH.equals(cp.getString("d3_layout", D3PadView.LAYOUT_DEFAULT));
            RadioGroup layG = radios(box, new String[] {ui.getString(R.string.d3_layout_touch), ui.getString(R.string.d3_layout_gamepad)}, 9200, touchWas ? 0 : 1, false);
            layG.setOnCheckedChangeListener((g, id) -> {
                cp.edit().putString("d3_layout", id == 9200 ? D3PadView.LAYOUT_TOUCH : D3PadView.LAYOUT_GAMEPAD).apply();
                if (d3Pad != null) d3Pad.reloadSettings();
            });
            note(box, ui.getString(R.string.d3_layout_note));
            d3Slider(box, ui, R.string.d3_opacity, cp, "d3_opacity", D3PadView.OPACITY_MIN, D3PadView.OPACITY_MAX, D3PadView.OPACITY_DEFAULT);
            d3Slider(box, ui, R.string.d3_scale, cp, "d3_scale", D3PadView.SCALE_MIN, D3PadView.SCALE_MAX, D3PadView.SCALE_DEFAULT);
            CheckBox iconsC = new CheckBox(this); iconsC.setText(when(ui, R.string.d3_skill_icons, true)); iconsC.setChecked(cp.getBoolean("d3_icons", true)); box.addView(iconsC);
            CheckBox hideSt = new CheckBox(this); hideSt.setText(when(ui, R.string.d3_hide_sticks, true)); hideSt.setChecked(cp.getBoolean("d3_hide_sticks", true)); box.addView(hideSt);
            note(box, ui.getString(R.string.d3_skill_icons_note));
            android.widget.Button editB = new android.widget.Button(this); editB.setText(ui.getString(R.string.d3_edit)); box.addView(editB);
            note(box, ui.getString(R.string.d3_edit_note));
            heading(box, when(ui, R.string.d3_deadzone, true));
            RadioGroup dz = radios(box, texts(ui, D3_DZ_LABELS), 4000, nearest(DEADZONES, cp.getFloat("move_dz", 0f)), true);
            // Touch layout: walking toward a held finger (D3PadView.HERO_* / DEPTH_*) and what menu-mode swipes press.
            heading(box, when(ui, R.string.d3_touch_walk, true));
            d3Slider(box, ui, R.string.d3_hero_y, cp, "d3_hero_y", D3PadView.HERO_Y_MIN, D3PadView.HERO_Y_MAX, D3PadView.HERO_Y_DEFAULT);
            d3Slider(box, ui, R.string.d3_depth, cp, "d3_depth", D3PadView.DEPTH_MIN, D3PadView.DEPTH_MAX, D3PadView.DEPTH_DEFAULT);
            note(box, ui.getString(R.string.d3_touch_walk_note));
            heading(box, when(ui, R.string.d3_menu_swipe, true));
            RadioGroup swG = radios(box, new String[] {ui.getString(R.string.d3_menu_swipe_stick), ui.getString(R.string.d3_menu_swipe_dpad)}, 9300,
                cp.getInt("d3_menu_swipe", D3PadView.MENU_SWIPE_STICK), true);
            // Settings button (DoomPadView.GEAR_*): normal / faded, with the faded opacity slider below (saved and shown on the pad while
            // sliding: the pad is visible behind the dialog).
            heading(box, when(ui, R.string.d3_gear, true));
            RadioGroup gearG = radios(box, texts(ui, D3_GEAR_LABELS), 9000, cp.getInt("gear_mode", DoomPadView.GEAR_NORMAL), true);
            note(box, ui.getString(R.string.d3_gear_note));
            final int alphaWas = Math.max(1, Math.min(100, cp.getInt("gear_alpha", DoomPadView.GEAR_ALPHA_DEFAULT)));
            final TextView alphaT = new TextView(this); alphaT.setText(ui.getString(R.string.d3_gear_alpha, alphaWas)); box.addView(alphaT);
            android.widget.SeekBar alphaS = new android.widget.SeekBar(this); alphaS.setMax(99); alphaS.setProgress(alphaWas - 1); box.addView(alphaS);
            alphaS.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
                public void onProgressChanged(android.widget.SeekBar sb, int v, boolean user) {
                    alphaT.setText(ui.getString(R.string.d3_gear_alpha, v + 1)); cp.edit().putInt("gear_alpha", v + 1).apply();
                    if (d3Pad != null) d3Pad.reloadSettings();
                }
                public void onStartTrackingTouch(android.widget.SeekBar sb) {}
                public void onStopTrackingTouch(android.widget.SeekBar sb) {}
            });
            android.widget.ScrollView scroll = new android.widget.ScrollView(this); scroll.addView(box);
            Runnable save = () -> {
                final int anisoLv = D3_ANISO_LEVELS[picked(anisoG, 8600, D3_ANISO_LEVELS.length)];
                final int lodTenths = D3_LOD_TENTHS[picked(lodG, 8700, D3_LOD_TENTHS.length)];
                final int resTier = picked(resG, 8800, D3_RES_HEIGHTS.length);
                p.edit().putString("ui_lang", D3_UI_LANGS[picked(uiG, 9100, D3_UI_LANGS.length)]).putString("lang", D3_LANG_CODES[picked(langG, 5000, D3_LANG_CODES.length)])
                    .putBoolean("handheld", picked(modeG, 1000, 2) == 1).putInt("aspect", picked(aspG, 8000, 4))
                    .putInt("sharpen", picked(sh, 2000, SHARPEN_STOPS.length)).putInt("fps_limit", D3_FPS_LIMITS[picked(fpsLim, 8500, D3_FPS_LIMITS.length)])
                    .putString("driver", driverPicked(drvNames, drvG)).putBoolean("rumble", rumble.isChecked())
                    .putBoolean("d3_stretch_loading", stretchL.isChecked()).putBoolean("d3_logs", logsC.isChecked())
                    .putInt("mp_pads", picked(mpG, 9400, 3)).putBoolean("mp_lan", lanC.isChecked()).putInt("cpu_cores", picked(cpuG, 9500, D3_CPU_MODES.length))
                    .putInt("d3_res_tier", resTier).putBoolean("d3_native_res", resTier != 0).putInt("d3_upscale", picked(upG, 9600, 2))
                    .putInt("d3_aniso_level", anisoLv).putBoolean("d3_aniso", anisoLv > 0)
                    .putInt("d3_lod_bias", lodTenths).putBoolean("d3_shadows", shadowC.isChecked()).putBoolean("d3_fxaa", fxaaC.isChecked())
                    .putInt("d3_grade", picked(gradeG, 8900, 3))
                    .putBoolean("d3_drs", drsC.isChecked()).putInt("d3_present", picked(presentG, 9700, 3)).putInt("d3_pad_layout", picked(padLayG, 9800, 2))
                    .putBoolean("d3_pinch_zoom", pinchZoomC.isChecked())
                    .putInt("d3_dialog_scale", dlgStops[picked(dlgG, 9780, dlgStops.length)]).apply();
                PauseMenu.byLetter = picked(padLayG, 9800, 2) == 1;
                // [pace-vote] the limit applies at once (hle_nvn.c nvn_present_cap_set; the window's vote and display mode follow); only a real
                // change, so a dm/env DM_PRESENT_MAX_HZ stays until the player picks another limit
                if (libraryLoaded && started && d3FpsLimit() != fpsWas) PaceVote.setCap(d3FpsLimit());
                if (libraryLoaded && started) try { nativeSetPadLayout(PauseMenu.byLetter); } catch (UnsatisfiedLinkError e) { /* an older library */ }
                if (libraryLoaded && started) try { nativeCpuCores(d3CpuCores()); } catch (UnsatisfiedLinkError e) { /* a library without the module */ }
                if (libraryLoaded && started) try { nativeSetAniso(anisoLv); nativeSetLodBias(lodTenths); nativeSetUpscale(picked(upG, 9600, 2)); nativeSetGrade(picked(gradeG, 8900, 3)); } catch (UnsatisfiedLinkError e) { /* an older library */ }
                if (libraryLoaded && started) try { nativeSetD3Drs(drsC.isChecked()); } catch (UnsatisfiedLinkError e) { /* an older library */ }
                if (libraryLoaded && hdC.isEnabled()) try { nativeHdTexSetEnabled(d3RomfsDir(), hdC.isChecked()); } catch (UnsatisfiedLinkError ignored) {}
                cp.edit().putBoolean("fps", fps.isChecked()).putBoolean(FpsOverlay.PREF_DOT, fpsDot.isChecked()).putBoolean("d3_icons", iconsC.isChecked()).putBoolean("d3_hide_sticks", hideSt.isChecked()).putFloat("move_dz", DEADZONES[picked(dz, 4000, DEADZONES.length)])
                    .putInt("gear_mode", picked(gearG, 9000, D3_GEAR_LABELS.length)).putInt("d3_menu_swipe", picked(swG, 9300, 2)).apply();
                if (d3Pad != null) d3Pad.reloadSettings();
                applyAspectLayout();
            };
            AlertDialog dlg = new AlertDialog.Builder(this).setTitle(ui.getString(R.string.d3_title)).setView(scroll)
                .setPositiveButton(ui.getString(R.string.d3_save), (d, w) -> {
                    save.run();
                    if (!D3_UI_LANGS[picked(uiG, 9100, D3_UI_LANGS.length)].equals(uiWas)) showD3Settings();   // the menu language applies at once: reopen in it
                })
                .setNegativeButton(ui.getString(R.string.d3_cancel), null).show();
            editB.setOnClickListener(v -> { save.run(); dlg.dismiss(); if (d3Pad != null) d3Pad.startEdit(); });   // drag controls on the pad; "Done" there ends it
            delDrv.setOnClickListener(v -> {   // pick one, confirm, delete; the dialog is saved first (as the editor button) and reopened with the new list
                String[] labels = new String[userDrv.length]; for (int i = 0; i < userDrv.length; i++) labels[i] = vkDrivers().label(userDrv[i]);
                new AlertDialog.Builder(this).setTitle(ui.getString(R.string.d3_driver_delete)).setItems(labels, (d, w) -> new AlertDialog.Builder(this)
                    .setMessage(ui.getString(R.string.d3_driver_delete_confirm, labels[w]))
                    .setPositiveButton(ui.getString(R.string.d3_driver_delete_yes), (d2, w2) -> {
                        save.run(); dlg.dismiss();
                        boolean ok = deleteUserDriver(userDrv[w]);
                        android.widget.Toast.makeText(this, ui.getString(ok ? R.string.d3_driver_deleted : R.string.d3_driver_delete_failed, labels[w]), android.widget.Toast.LENGTH_LONG).show();
                        showD3Settings();
                    }).setNegativeButton(ui.getString(R.string.d3_cancel), null).show())
                    .setNegativeButton(ui.getString(R.string.d3_cancel), null).show();
            });
        });
    }
    // [D3] "Mods / cheats" (hle_d3_mods.c, GPL-2.0, partly ported from d3hack by god-jester, see docs/THIRD_PARTY.md). Saved in "doom_graphics":
    // d3_season (0 = off, else the season number) -> DM_D3_SEASON; d3_buffs (comma separated buff keys, any number) -> DM_D3_BUFFS;
    // d3_cheats (comma separated keys) -> DM_D3_CHEATS; d3_speed / d3_atkspeed ("1" = off) -> DM_D3_SPEED / DM_D3_ATKSPEED; d3_challenge ->
    // DM_D3_CHALLENGE=1. All apply on the next launch (applyDoomSettings). Groups: Season, Challenge Rift, Season buffs (checkboxes), Cheats.
    static final int D3_SEASON_FIRST = 14, D3_SEASON_LAST = 37;   // the seasons with a known theme (hle_d3_mods.c k_themes)
    static final String[] D3_BUFF_KEYS = {"goblins", "bags", "grandeur", "nightmares", "triune", "pandemonium", "kanai", "tempests", "clones", "cube4",
        "ethereal", "shards", "swarm", "sanctified", "alchemy", "nesting", "keystones", "bloodshards", "anniversary", "eggworld", "igr"};   // hle_d3_mods.c k_buffs keys
    static final int[] D3_BUFF_LABELS = {R.string.d3_buff_goblins, R.string.d3_buff_bags, R.string.d3_buff_grandeur, R.string.d3_buff_nightmares,
        R.string.d3_buff_triune, R.string.d3_buff_pandemonium, R.string.d3_buff_kanai, R.string.d3_buff_tempests, R.string.d3_buff_clones,
        R.string.d3_buff_cube4, R.string.d3_buff_ethereal, R.string.d3_buff_shards, R.string.d3_buff_swarm, R.string.d3_buff_sanctified,
        R.string.d3_buff_alchemy, R.string.d3_buff_nesting, R.string.d3_buff_keystones, R.string.d3_buff_bloodshards, R.string.d3_buff_anniversary,
        R.string.d3_buff_eggworld, R.string.d3_buff_igr};
    // season -> its theme buffs (hle_d3_mods.c k_themes), for "Tick the chosen season's theme"
    static final String[] D3_THEMES = {"14 goblins", "15 bags", "16 grandeur", "17 nightmares", "18 triune", "19 pandemonium", "20 kanai", "21 tempests",
        "22 clones cube4", "24 ethereal", "25 shards", "26 swarm", "27 sanctified", "28 alchemy", "29 nesting", "30 shards", "31 kanai", "32 ethereal",
        "33 clones cube4", "34 sanctified", "35 pandemonium", "36 shards", "37 kanai"};
    static final String[] D3_CHEAT_KEYS = {"god", "easykill", "dbgflags", "difficulty", "portal", "cooldowns", "resource", "craft", "cube", "gem100", "gemfast",
        "orbs", "legendary", "equipany", "reddmg"};   // hle_d3_mods.c k_sites features and hooks
    static final int[] D3_CHEAT_LABELS = {R.string.d3_cheat_god, R.string.d3_cheat_easykill, R.string.d3_cheat_dbgflags, R.string.d3_cheat_difficulty, R.string.d3_cheat_portal,
        R.string.d3_cheat_cooldowns, R.string.d3_cheat_resource, R.string.d3_cheat_craft, R.string.d3_cheat_cube, R.string.d3_cheat_gem100,
        R.string.d3_cheat_gemfast, R.string.d3_cheat_orbs, R.string.d3_cheat_legendary, R.string.d3_cheat_equipany, R.string.d3_cheat_reddmg};
    static final String[] D3_LOOT_KEYS = {"", "ancient", "primal", "noprimal", "noancient"};   // also in d3_cheats (hooks LootRollForAncientLegendary)
    static final String[] D3_MULTS = {"1", "1.25", "1.5", "2", "3"};
    static final String[] D3_DMG_MULTS = {"1", "2", "5", "10", "50", "100", "1000", "10000"};
    static final String[] D3_DENSITY_VALS = {"1", "1.5", "2", "3", "5"};
    static final int[] D3_AC_MS = {500, 1000, 3000, 7000};
    static final String[] D3_AC_LABELS = {"A", "B", "X", "Y", "R", "ZR"};
    private android.widget.Spinner d3Spinner(LinearLayout box, String[] items, int at) {
        android.widget.Spinner sp = new android.widget.Spinner(this);
        sp.setAdapter(new android.widget.ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, items));
        sp.setSelection(Math.max(0, Math.min(items.length - 1, at))); box.addView(sp); return sp;
    }
    private static String[] multLabels(android.content.Context ui) {
        String[] l = new String[D3_MULTS.length]; l[0] = ui.getString(R.string.d3_off);
        for (int i = 1; i < l.length; i++) l[i] = "×" + D3_MULTS[i];
        return l;
    }
    void showD3Mods() {
        runOnUiThread(() -> {
            android.content.Context ui = d3Ui();
            SharedPreferences p = doomPrefs();
            LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(48, 24, 48, 0);
            note(box, ui.getString(R.string.d3_mods_note));
            // Season: the number seasonal heroes are created for
            heading(box, when(ui, R.string.d3_season, false));
            String[] seasons = new String[D3_SEASON_LAST - D3_SEASON_FIRST + 2]; seasons[0] = ui.getString(R.string.d3_off);
            for (int i = 1; i < seasons.length; i++) seasons[i] = ui.getString(R.string.d3_season_n, D3_SEASON_FIRST + i - 1);
            int sWas = p.getInt("d3_season", 0);
            android.widget.Spinner seasonS = d3Spinner(box, seasons, sWas >= D3_SEASON_FIRST && sWas <= D3_SEASON_LAST ? sWas - D3_SEASON_FIRST + 1 : 0);
            note(box, ui.getString(R.string.d3_season_note));
            // Challenge Rift offline (issue #27)
            heading(box, when(ui, R.string.d3_challenge, false));
            CheckBox challengeC = new CheckBox(this); challengeC.setText(ui.getString(R.string.d3_challenge_on)); challengeC.setChecked(p.getBoolean("d3_challenge", false)); box.addView(challengeC);
            note(box, ui.getString(R.string.d3_challenge_note));
            // Season buffs: every season's theme on its own, any number at once
            heading(box, when(ui, R.string.d3_buffs, false));
            java.util.List<String> bWas = java.util.Arrays.asList(p.getString("d3_buffs", "").split(","));
            CheckBox[] buffC = new CheckBox[D3_BUFF_KEYS.length];
            for (int i = 0; i < D3_BUFF_KEYS.length; i++) {
                buffC[i] = new CheckBox(this); buffC[i].setText(ui.getString(D3_BUFF_LABELS[i])); buffC[i].setChecked(bWas.contains(D3_BUFF_KEYS[i])); box.addView(buffC[i]);
            }
            android.widget.Button themeB = new android.widget.Button(this); themeB.setText(ui.getString(R.string.d3_buffs_theme)); box.addView(themeB);
            themeB.setOnClickListener(v -> {
                int s = seasonS.getSelectedItemPosition(); if (s == 0) return;
                String n = String.valueOf(D3_SEASON_FIRST + s - 1);
                for (String t : D3_THEMES) { String[] f = t.split(" "); if (!f[0].equals(n)) continue;
                    for (int k = 1; k < f.length; k++) for (int i = 0; i < D3_BUFF_KEYS.length; i++) if (D3_BUFF_KEYS[i].equals(f[k])) buffC[i].setChecked(true); }
            });
            note(box, ui.getString(R.string.d3_buffs_note));
            // Cheats
            heading(box, when(ui, R.string.d3_cheats, false));
            java.util.List<String> cWas = java.util.Arrays.asList(p.getString("d3_cheats", "").split(","));
            CheckBox[] cheatC = new CheckBox[D3_CHEAT_KEYS.length];
            for (int i = 0; i < D3_CHEAT_KEYS.length; i++) {
                cheatC[i] = new CheckBox(this); cheatC[i].setText(ui.getString(D3_CHEAT_LABELS[i])); cheatC[i].setChecked(cWas.contains(D3_CHEAT_KEYS[i])); box.addView(cheatC[i]);
            }
            TextView lootT = new TextView(this); lootT.setText(ui.getString(R.string.d3_loot)); lootT.setPadding(0, 16, 0, 0); box.addView(lootT);
            int lootAt = 0; for (int i = 1; i < D3_LOOT_KEYS.length; i++) if (lootAt == 0 && cWas.contains(D3_LOOT_KEYS[i])) lootAt = i;
            android.widget.Spinner lootS = d3Spinner(box, new String[] {ui.getString(R.string.d3_off), ui.getString(R.string.d3_loot_ancient), ui.getString(R.string.d3_loot_primal),
                ui.getString(R.string.d3_loot_noprimal), ui.getString(R.string.d3_loot_noancient)}, lootAt);
            TextView moveT = new TextView(this); moveT.setText(ui.getString(R.string.d3_speed)); moveT.setPadding(0, 16, 0, 0); box.addView(moveT);
            android.widget.Spinner moveS = d3Spinner(box, multLabels(ui), java.util.Arrays.asList(D3_MULTS).indexOf(p.getString("d3_speed", "1")));
            TextView atkT = new TextView(this); atkT.setText(ui.getString(R.string.d3_atkspeed)); atkT.setPadding(0, 16, 0, 0); box.addView(atkT);
            android.widget.Spinner atkS = d3Spinner(box, multLabels(ui), java.util.Arrays.asList(D3_MULTS).indexOf(p.getString("d3_atkspeed", "1")));
            TextView dmgT = new TextView(this); dmgT.setText(when(ui, R.string.d3_dmg_mult, false)); dmgT.setPadding(0, 16, 0, 0); box.addView(dmgT);
            String[] dmgLabels = new String[D3_DMG_MULTS.length]; dmgLabels[0] = ui.getString(R.string.d3_off);
            for (int i = 1; i < dmgLabels.length; i++) dmgLabels[i] = "×" + D3_DMG_MULTS[i];
            int dmgIdx = Math.max(0, java.util.Arrays.asList(D3_DMG_MULTS).indexOf(p.getString("d3_dmg", "1")));
            android.widget.Spinner dmgS = d3Spinner(box, dmgLabels, dmgIdx);
            TextView densT = new TextView(this); densT.setText(when(ui, R.string.d3_density, true)); densT.setPadding(0, 16, 0, 0); box.addView(densT);
            String[] densLabels = {ui.getString(R.string.d3_off), ui.getString(R.string.d3_density_pc), "×2", "×3", "×5"};
            int densIdx = Math.max(0, java.util.Arrays.asList(D3_DENSITY_VALS).indexOf(p.getString("d3_density", "1")));
            android.widget.Spinner densS = d3Spinner(box, densLabels, densIdx);
            note(box, ui.getString(R.string.d3_density_note));
            heading(box, when(ui, R.string.d3_autocast_title, true));
            int acMaskWas = p.getInt("d3_autocast_mask", 0) & 0x3f;
            LinearLayout acRow = new LinearLayout(this); acRow.setOrientation(LinearLayout.HORIZONTAL);
            CheckBox[] acC = new CheckBox[D3_AC_LABELS.length];
            for (int i = 0; i < D3_AC_LABELS.length; i++) {
                acC[i] = new CheckBox(this); acC[i].setText(D3_AC_LABELS[i]); acC[i].setChecked((acMaskWas & (1 << i)) != 0);
                acC[i].setPadding(0, 0, 16, 0); acRow.addView(acC[i]);
            }
            box.addView(acRow);
            TextView acIvT = new TextView(this); acIvT.setText(ui.getString(R.string.d3_autocast_interval)); acIvT.setPadding(0, 12, 0, 0); box.addView(acIvT);
            int acMsWas = p.getInt("d3_autocast_ms", 1000);
            int acIvAt = 1; for (int i = 0; i < D3_AC_MS.length; i++) if (D3_AC_MS[i] == acMsWas) acIvAt = i;
            RadioGroup acIvG = radios(box, new String[] {"0.5 s", "1 s", "3 s", "7 s"}, 9750, acIvAt, true);
            note(box, ui.getString(R.string.d3_autocast_note));
            note(box, ui.getString(R.string.d3_cheats_note));
            android.widget.ScrollView scroll = new android.widget.ScrollView(this); scroll.addView(box);
            new AlertDialog.Builder(this).setTitle(ui.getString(R.string.d3_mods_title)).setView(scroll)
                .setPositiveButton(ui.getString(R.string.d3_save), (d, w) -> {
                    int s = seasonS.getSelectedItemPosition();
                    StringBuilder b = new StringBuilder(), c = new StringBuilder();
                    for (int i = 0; i < D3_BUFF_KEYS.length; i++) if (buffC[i].isChecked()) b.append(b.length() > 0 ? "," : "").append(D3_BUFF_KEYS[i]);
                    for (int i = 0; i < D3_CHEAT_KEYS.length; i++) if (cheatC[i].isChecked()) c.append(c.length() > 0 ? "," : "").append(D3_CHEAT_KEYS[i]);
                    String loot = D3_LOOT_KEYS[lootS.getSelectedItemPosition()];
                    if (!loot.isEmpty()) c.append(c.length() > 0 ? "," : "").append(loot);
                    int acMask = 0; for (int i = 0; i < acC.length; i++) if (acC[i].isChecked()) acMask |= (1 << i);
                    int acMs = D3_AC_MS[picked(acIvG, 9750, D3_AC_MS.length)];
                    String densVal = D3_DENSITY_VALS[densS.getSelectedItemPosition()];
                    p.edit().putInt("d3_season", s > 0 ? D3_SEASON_FIRST + s - 1 : 0).putString("d3_buffs", b.toString()).putString("d3_cheats", c.toString())
                        .putString("d3_speed", D3_MULTS[moveS.getSelectedItemPosition()]).putString("d3_atkspeed", D3_MULTS[atkS.getSelectedItemPosition()])
                        .putString("d3_dmg", D3_DMG_MULTS[dmgS.getSelectedItemPosition()])
                        .putString("d3_density", densVal)
                        .putInt("d3_autocast_mask", acMask).putInt("d3_autocast_ms", acMs)
                        .putBoolean("d3_challenge", challengeC.isChecked()).apply();
                    if (libraryLoaded && started) try { nativeSetAutoCast(acMask, acMs); nativeSetDensity(Float.parseFloat(densVal)); } catch (UnsatisfiedLinkError ignored) {}
                })
                .setNegativeButton(ui.getString(R.string.d3_cancel), null).show();
        });
    }
    // [D3] A percentage slider that saves "doom_controls" <key> and updates the pad while it moves (shown behind the dialog).
    private void d3Slider(LinearLayout box, android.content.Context ui, int label, SharedPreferences cp, String key, int min, int max, int def) {
        final int was = Math.max(min, Math.min(max, cp.getInt(key, def)));
        final TextView t = new TextView(this); t.setText(ui.getString(label, was)); t.setPadding(0, 16, 0, 0); box.addView(t);
        android.widget.SeekBar s = new android.widget.SeekBar(this); s.setMax(max - min); s.setProgress(was - min); box.addView(s);
        s.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(android.widget.SeekBar sb, int v, boolean user) {
                t.setText(ui.getString(label, v + min)); cp.edit().putInt(key, v + min).apply();
                if (d3Pad != null) d3Pad.reloadSettings();
            }
            public void onStartTrackingTouch(android.widget.SeekBar sb) {}
            public void onStopTrackingTouch(android.widget.SeekBar sb) {}
        });
    }

    // [XC2] 16:9 with black side bars = the SurfaceView itself sized 16:9 and centred (the compositor still scales the game's
    // 1280x720 buffer, gfx-present-native); stretched and widened = the whole screen. A game started widened renders W x 720 at
    // the screen's aspect, so it fills the screen whatever the saved choice until the next launch.
    void applyAspectLayout() {
        if (!(XC2 || D3) || view == null || gameFrame == null) return;   // [D3] 0 = 16:9 with bars (default), 1 = stretched, 2 = widescreen (W x 900 at the screen's aspect)
        runOnUiThread(() -> {
            int fw = gameFrame.getWidth(), fh = gameFrame.getHeight();
            int mode = XC2 && startedAspect == 2 ? 2 : doomPrefs().getInt("aspect", XC2 ? ASPECT_DEFAULT : 0);
            if (D3) mode = startedAspect >= 2 ? startedAspect : mode >= 2 ? 0 : mode;   // [D3] widescreen / 4:3 only when the game was started with it
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, -1, android.view.Gravity.CENTER);
            if (mode == 0 && fw > 0 && fh > 0 && fw * 9 > fh * 16) lp.width = fh * 16 / 9;
            else if (mode == 0 && fw > 0 && fh > 0 && fw * 9 < fh * 16) lp.height = fw * 9 / 16;
            else if (D3 && mode >= 2 && fw > 0 && fh > 0) {   // [D3] the game's own shape (4:3 picked, a screen below 4:3, width capped at 3200):
                int[] rs = d3RenderSize();                     // bars where it differs by more than 1 % (the width's rounding to 16 is below that)
                if (rs != null && (long) fw * rs[1] * 100 > (long) fh * rs[0] * 101) lp.width = (int) ((long) fh * rs[0] / rs[1]);
                else if (rs != null && (long) fh * rs[0] * 100 > (long) fw * rs[1] * 101) lp.height = (int) ((long) fw * rs[1] / rs[0]);
            }
            FrameLayout.LayoutParams cur = (FrameLayout.LayoutParams) view.getLayoutParams();
            if (cur == null || cur.width != lp.width || cur.height != lp.height || cur.gravity != lp.gravity) view.setLayoutParams(lp);
        });
    }

    void showDoomSettings() {
        if (D3) { showD3Settings(); return; }   // [D3] its own dialog (string resources, D3 options)
        runOnUiThread(() -> {
            SharedPreferences p = doomPrefs();
            LinearLayout box = new LinearLayout(this); box.setOrientation(LinearLayout.VERTICAL); box.setPadding(48, 24, 48, 0);
            CheckBox drs = new CheckBox(this);
            if (XC2) { drs.setText("Динамическое разрешение (как на Switch; выкл = всегда полное, применяется сразу)"); drs.setChecked(p.getBoolean("xc2_drs", true)); }
            else { drs.setText("Динамическое разрешение DOOM (снижает 3D при нагрузке)"); drs.setChecked(p.getBoolean("drs", false)); }
            if (!D3) box.addView(drs);   // [D3] the DOOM cvars (DRS, 3D resolution, aim assist) do not apply
            RadioGroup aspG = new RadioGroup(this);
            if (XC2) {
                TextView aspL = new TextView(this); aspL.setText("Формат картинки:"); aspL.setPadding(0, 24, 0, 0); box.addView(aspL);
                for (int i = 0; i < ASPECT_LABELS.length; i++) { RadioButton r = new RadioButton(this); r.setText(ASPECT_LABELS[i]); r.setId(8000 + i); aspG.addView(r); }
                aspG.check(8000 + p.getInt("aspect", ASPECT_DEFAULT)); box.addView(aspG);
            }
            // Vulkan driver: the system one, or any adrenotools package found under Download/<DATA_DIR>/drivers/<name>/ (one folder
            // per package, e.g. Turnip builds for different Adreno generations), labelled with the name from its meta.json.
            TextView drvL = new TextView(this); drvL.setText("Драйвер Vulkan (со следующего запуска):"); drvL.setPadding(0, 24, 0, 0); box.addView(drvL);
            RadioGroup drvG = new RadioGroup(this); drvG.setOrientation(RadioGroup.VERTICAL);
            final String[] drvNames = driverPackages();
            { RadioButton r = new RadioButton(this); r.setText("Системный (драйвер производителя)"); r.setId(7000); drvG.addView(r); }
            for (int i = 0; i < drvNames.length; i++) { RadioButton r = new RadioButton(this); r.setText(driverLabel(drvNames[i])); r.setId(7001 + i); drvG.addView(r); }
            { String cur = p.getString("driver", defaultDriver()); int di = -1; for (int i = 0; i < drvNames.length; i++) if (drvNames[i].equals(cur)) di = i; drvG.check(7000 + di + 1); }
            box.addView(drvG);
            TextView langL = new TextView(this); langL.setText(D3 ? "Язык игры (со следующего запуска; без архивов этого языка в RomFS остаётся English):" : "Язык игры (тексты и озвучка, со следующего запуска):"); langL.setPadding(0, 24, 0, 0); box.addView(langL);
            RadioGroup langG = new RadioGroup(this); langG.setOrientation(XC2 ? RadioGroup.VERTICAL : RadioGroup.HORIZONTAL);
            for (int i = 0; i < LANG_CODES.length; i++) { RadioButton r = new RadioButton(this); r.setText(LANG_LABELS[i]); r.setId(5000 + i); langG.addView(r); }
            { String cur = p.getString("lang", ""); int li = 0; for (int i = 0; i < LANG_CODES.length; i++) if (LANG_CODES[i].equals(cur)) li = i; langG.check(5000 + li); }
            box.addView(langG);
            TextView aaL = new TextView(this); aaL.setText("Помощь в прицеливании (со следующего запуска):"); aaL.setPadding(0, 24, 0, 0); if (!XC2 && !D3) box.addView(aaL);
            RadioGroup aaG = new RadioGroup(this); aaG.setOrientation(RadioGroup.HORIZONTAL);
            for (int i = 0; i < AA_STRENGTHS.length; i++) { RadioButton r = new RadioButton(this); r.setText(AA_LABELS[i]); r.setId(6000 + i); aaG.addView(r); }
            aaG.check(6000 + nearest(AA_STRENGTHS, p.getFloat("aa", 1.0f))); if (!XC2 && !D3) box.addView(aaG);
            CheckBox rumble = new CheckBox(this); rumble.setText("Вибрация (со следующего запуска)"); rumble.setChecked(p.getBoolean("rumble", false)); box.addView(rumble);
            CheckBox fps = new CheckBox(this); fps.setText("Счётчик FPS и времени кадра");
            fps.setChecked(getSharedPreferences("doom_controls", MODE_PRIVATE).getBoolean("fps", true)); box.addView(fps);
            TextView rl = new TextView(this); rl.setText("Разрешение 3D (интерфейс остаётся 720p):"); rl.setPadding(0, 24, 0, 0); if (!XC2 && !D3) box.addView(rl);
            RadioGroup res = new RadioGroup(this);
            for (int i = 0; i < RES_LABELS.length; i++) { RadioButton r = new RadioButton(this); r.setText(RES_LABELS[i]); r.setId(1000 + i); res.addView(r); }
            res.check(1000 + p.getInt("res", 0)); if (!XC2 && !D3) box.addView(res);
            TextView sl = new TextView(this); sl.setText("Резкость (FSR RCAS):"); sl.setPadding(0, 24, 0, 0); box.addView(sl);
            RadioGroup sh = new RadioGroup(this); sh.setOrientation(RadioGroup.HORIZONTAL);
            for (int i = 0; i < SHARPEN_LABELS.length; i++) { RadioButton r = new RadioButton(this); r.setText(SHARPEN_LABELS[i]); r.setId(2000 + i); sh.addView(r); }
            sh.check(2000 + p.getInt("sharpen", 0)); box.addView(sh);
            TextView note = new TextView(this); note.setText(D3 ? "Драйвер, язык, вибрация и резкость — со следующего запуска; управление и счётчик FPS — сразу." : XC2 ? "Динамическое разрешение, формат 16:9 / растянуть и управление применяются сразу; драйвер, язык и расширенный формат — со следующего запуска." : "Графика применится при следующем запуске игры, управление — сразу."); note.setPadding(0, 24, 0, 0);
            SharedPreferences cp = getSharedPreferences("doom_controls", MODE_PRIVATE);
            TextView ll = new TextView(this); ll.setText(XC2 ? "Чувствительность камеры (свайп):" : "Чувствительность обзора (свайп и кнопка огня):"); ll.setPadding(0, 24, 0, 0); if (!D3) box.addView(ll);   // [D3] no camera to turn
            RadioGroup look = new RadioGroup(this); look.setOrientation(RadioGroup.HORIZONTAL);
            for (int i = 0; i < LOOK_GAINS.length; i++) { RadioButton r = new RadioButton(this); r.setText(LOOK_LABELS[i]); r.setId(3000 + i); look.addView(r); }
            look.check(3000 + nearest(LOOK_GAINS, cp.getFloat("look", 1.0f))); if (!D3) box.addView(look);
            TextView dl = new TextView(this); dl.setText(D3 ? "Экранные стики: компенсация мёртвой зоны игры:" : "Стик движения: компенсация мёртвой зоны игры:"); dl.setPadding(0, 24, 0, 0); box.addView(dl);
            RadioGroup dz = new RadioGroup(this); dz.setOrientation(RadioGroup.HORIZONTAL);
            for (int i = 0; i < DEADZONES.length; i++) { RadioButton r = new RadioButton(this); r.setText(DEADZONE_LABELS[i]); r.setId(4000 + i); dz.addView(r); }
            dz.check(4000 + nearest(DEADZONES, cp.getFloat("move_dz", 0f))); box.addView(dz);
            box.addView(note);
            android.widget.ScrollView scroll = new android.widget.ScrollView(this); scroll.addView(box);
            new AlertDialog.Builder(this).setTitle(D3 ? "Настройки" : "Графика").setView(scroll)
                .setPositiveButton("Сохранить", (d, w) -> {
                    p.edit().putBoolean(XC2 ? "xc2_drs" : "drs", drs.isChecked()).putString("driver", drvG.getCheckedRadioButtonId() > 7000 && drvG.getCheckedRadioButtonId() - 7001 < drvNames.length ? drvNames[drvG.getCheckedRadioButtonId() - 7001] : "").putBoolean("rumble", rumble.isChecked()).putFloat("aa", AA_STRENGTHS[Math.min(Math.max(0, aaG.getCheckedRadioButtonId() - 6000), AA_STRENGTHS.length - 1)]).putString("lang", LANG_CODES[Math.min(Math.max(0, langG.getCheckedRadioButtonId() - 5000), LANG_CODES.length - 1)])
                        .putInt("res", Math.max(0, res.getCheckedRadioButtonId() - 1000)).putInt("sharpen", Math.max(0, sh.getCheckedRadioButtonId() - 2000)).apply();
                    int li = Math.max(0, look.getCheckedRadioButtonId() - 3000), di = Math.max(0, dz.getCheckedRadioButtonId() - 4000);
                    getSharedPreferences("doom_controls", MODE_PRIVATE).edit().putBoolean("fps", fps.isChecked()).putFloat("look", LOOK_GAINS[Math.min(li, LOOK_GAINS.length - 1)])
                        .putFloat("move_dz", DEADZONES[Math.min(di, DEADZONES.length - 1)]).apply();
                    if (doomPad != null) doomPad.reloadSettings();
                    if (XC2) {   // live: the game's DRS step and the 16:9 bars / stretch layout (widened needs the next launch)
                        p.edit().putInt("aspect", Math.min(Math.max(0, aspG.getCheckedRadioButtonId() - 8000), ASPECT_LABELS.length - 1)).apply();
                        if (started) nativeSetDrs(drs.isChecked());
                        applyAspectLayout();
                    }
                })
                .setNegativeButton("Отмена", null).show();
        });
    }

    private void startHost() {
        if (bootFailure != 0) { showBootFailure(); return; }
        if (started || importing || !resumed || !ensureFileAccess()) return;
        File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (!DOOM && !libraryLoaded && !ensureImported(new File(downloads, "S2X/D2R Mobile/android"))) return;
        if (gameFrame.getParent() == null) setContentView(gameFrame);
        if (D3 && ODIN && !libraryLoaded && maybePromptOdinProfileOnFirstStart()) return;
        if (!libraryLoaded) {
            // 与 jni_android.c 选运行目录同一条规则：内部目录有主程序就用内部目录，否则用外部私有目录
            // Same rule as jni_android.c's choice of runtime directory: internal storage when it has the main module, otherwise external private storage
            File ext = getExternalFilesDir(null), internal = new File(getFilesDir(), "dm");
            File runtime = new File(internal, "out/main.patched.bin").canRead() || ext == null ? internal : new File(ext, "dm");
            try { Os.setenv("DM_DERIVED", new File(runtime, "derived.tsv").getAbsolutePath(), true); } catch (ErrnoException e) { showStartError(getString(R.string.dmAndroidStorage)); return; }
            if (DOOM) { applyPendingImport(); applyDoomSettings(); }   // [front] a requested save import first
            if (DOOM) try {   // [DOOM] the app version for boot.log's first lines (jni_android.c log_header)
                android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                Os.setenv("DM_APP_VERSION", getPackageName() + " " + pi.versionName + " (" + pi.getLongVersionCode() + ")" + (BuildConfig.DEBUG ? " debug" : ""), true);
            } catch (Exception e) { /* only a log line */ }
            try { System.loadLibrary("dm"); libraryLoaded = true; }
            catch (UnsatisfiedLinkError error) { showStartError(getString(R.string.dmAndroidLibrary)); return; }
            nativeContext(getApplicationContext());
        }
        if (D3 && d3Pad == null) { d3Pad = new D3PadView(this); gameFrame.addView(d3Pad, new FrameLayout.LayoutParams(-1, -1)); updatePadVisibility(); }   // [D3] touch / gamepad layouts
        else if (DOOM && !D3 && doomPad == null) { doomPad = new DoomPadView(this); gameFrame.addView(doomPad, new FrameLayout.LayoutParams(-1, -1)); updatePadVisibility(); }   // [DOOM] on-screen controller
        if (front == null && (d3Pad != null || doomPad != null)) front = new FrontMenu(this, this, d3Pad != null ? d3Pad : doomPad, gameFrame);   // [front] the pause menu over the pad
        if (touchOverlay == null && !DOOM) {   // [DOOM] the D2R touch layout does not apply; a DOOM layout comes later
            int[] gameIds = {R.string.dmAndroidAttack, R.string.dmAndroidSkill1, R.string.dmAndroidSkill2, R.string.dmAndroidSkill3, R.string.dmAndroidSkill4,
                R.string.dmAndroidPortal, R.string.dmAndroidPotion1, R.string.dmAndroidPotion2, R.string.dmAndroidPotion3, R.string.dmAndroidPotion4,
                R.string.dmAndroidMenu, R.string.dmAndroidMap, R.string.dmAndroidMove, R.string.dmAndroidSwap, R.string.dmAndroidDifficulty};
            int[] navIds = {R.string.dmConfirm, R.string.dmAndroidBack, R.string.dmAndroidAction, R.string.dmAndroidBind, R.string.dmAndroidNext};
            String[] gameLabels = new String[gameIds.length], navLabels = new String[navIds.length];
            for (int i = 0; i < gameIds.length; i++) gameLabels[i] = getString(gameIds[i]);
            for (int i = 0; i < navIds.length; i++) navLabels[i] = getString(navIds[i]);
            touchOverlay = new TouchOverlay(this, gameLabels, navLabels);
            touchOverlay.setOnApplyWindowInsetsListener((v, insets) -> {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Insets safe = insets.getInsets(WindowInsets.Type.displayCutout());
                    touchOverlay.setSafeInsets(safe.left, safe.right, safe.bottom);
                } else {   // [DOOM] Android 10 (the minSdk 29 build)
                    android.view.DisplayCutout c = insets.getDisplayCutout();
                    if (c == null) touchOverlay.setSafeInsets(0, 0, 0); else touchOverlay.setSafeInsets(c.getSafeInsetLeft(), c.getSafeInsetRight(), c.getSafeInsetBottom());
                }
                return insets;
            });
            gameFrame.addView(touchOverlay, new FrameLayout.LayoutParams(-1, -1));
            touchOverlay.requestApplyInsets();
        }
        if (D3 && textures == null) textures = new D3Textures(this, gameFrame, new D3Textures.Game() {
            @Override public boolean running() { return started; }
            @Override public void hold(boolean on) { DmActivity.this.hold(on); }
            @Override public void log(String line) { crumb(line); } });
        // [D3] GPUs without BC: offer the ASTC texture cache before the game starts; while it is made (up front only) the game waits
        if (D3 && !started && textures.holdingStart()) return;
        if (D3 && !started && !texturesAsked) { texturesAsked = true; if (textures.askAtStart(this::startHost)) return; }
        if (D3 && !started && maybePromptHdTexOnFirstStart()) return;
        if (!view.getHolder().getSurface().isValid() || view.getWidth() <= 0 || view.getHeight() <= 0) return;
        File ext = getExternalFilesDir(null);
        if (ext == null) { showStartError(getString(R.string.dmAndroidStorage)); return; }
        nativeSurface(view.getHolder().getSurface(), view.getWidth(), view.getHeight());
        updateRefresh();
        // 资源目录缺省 Download/S2X/D2R Mobile/data；没有这个目录、而早先的 Download/data 在时沿用早先的位置，已装好的手机不必搬数据。
        // 按目录判断而不按 .build.config：它也可以由导入的覆盖层提供，资源目录里就没有。
        // The resource directory defaults to Download/S2X/D2R Mobile/data; when that directory does not exist but the earlier
        // Download/data does, the earlier one is kept, so existing installs need not move their data. The test is the directory,
        // not .build.config: the imported overlay can provide that file, and then the resource directory has none.
        File data = new File(downloads, "S2X/D2R Mobile/data"), earlier = new File(downloads, "data");
        if (!data.isDirectory() && earlier.isDirectory()) data = earlier;
        String src = DOOM ? new File(downloads, DATA_DIR).getAbsolutePath() : data.getAbsolutePath();   // [DOOM] Download/DOOM Mobile/{romfs,dm}
        if (D3 && !started && cpkVerify(src)) return;   // [D3] issue #33: the last launch crashed before its first frame: archive checksums first
        if (DOOM) CrashLog.session(this, "fg");   // [DOOM] the game runs from here: a leftover marker at the next start = it did not end cleanly
        int result = nativeStart(getFilesDir().getAbsolutePath(), ext.getAbsolutePath(), src, Locale.getDefault().toLanguageTag());
        if (DOOM) { nativeLogReady = true; gameStartedAt = android.os.SystemClock.uptimeMillis(); flushCrumbs(); crumb("nativeStart " + result); }
        if (result < 0) {
            // [D3] GitHub issue #26: archives cut short by an interrupted copy, named on the start screen
            if (D3 && result == -11) { String files = ""; try { files = nativeStartDetail(); } catch (Throwable t) { /* older native */ }
                showStartError(d3Ui().getString(R.string.d3_start_damaged_archives, files)); return; }
            int resource = switch (result) {
                // [D3] its own texts (from the DOOM 2016 port, d89997e): the shared ones name d2r's Download/S2X/D2R Mobile and d2rm_android.py
                case -2 -> D3 ? R.string.d3_start_missing_data : R.string.dmAndroidMissingData;
                case -3 -> D3 ? R.string.d3_start_missing_modules : R.string.dmAndroidMissingModules;
                case -4 -> D3 ? R.string.d3_start_missing_shaders : R.string.dmAndroidMissingShaders;
                case -5 -> R.string.dmAndroidMissingConfig;
                case -9 -> R.string.dmAndroidMissingOverlay;
                case -10 -> R.string.dmAndroidInvalidOverlay;
                default -> 0;
            };
            showStartError(resource == 0 ? getString(R.string.dmAndroidStartFailed, result) : (D3 ? d3Ui() : this).getString(resource)); return;
        }
        started = true;
        GameStateHint.install(this, resumed);   // [game-state] GameManager.setGameState from the native loading / scene state (API 33)
        PaceVote.install(this, resumed);        // [pace-vote] the window's display mode follows the frame cap (30 -> 60 Hz)
        if (touchOverlay != null) touchOverlay.setInputEnabled(true);
        // [D3] VkDrivers.gameStarted (DOOM 2016): the notice from choose(), the crash guard cleared at the first frames, the fallback dialog
        // (DRV-09), the in-process fallback after a failed Vulkan start (DRV-07); then the "a new version is out" check (once per start)
        if (D3) vkDrivers().gameStarted(view, () -> { if (updates != null) updates.start(); });
        nativeFocus(3);
    }

    // [D3] GitHub issue #33: Update/CPKs/Patch2_7_1.cpk with the right length but damaged data (a bad copy to the phone) passed the quick
    // start check, and the game crashed before its first frame on every launch. After a launch that crashed before its first frame
    // (files/cpk-crc.next, left by jni_android.c crash_report_hook) every archive's data checksum is checked once, on a background thread
    // with a progress screen, before the game starts (nativeCpkVerify, 10-60 s; a set of files that passed it is not read again). A damaged
    // archive stops the start with a screen naming it. true = the start waits for the check (it calls startHost again when done).
    private boolean cpkVerifying, cpkVerified;
    private boolean cpkVerify(String src) {
        if (cpkVerifying) return true;
        if (cpkVerified) return false;
        cpkVerified = true;
        if (!new File(getFilesDir(), "cpk-crc.next").isFile()) return false;
        cpkVerifying = true;
        final TextView tv = new TextView(this);
        tv.setTextColor(0xFFFFFFFF); tv.setTextSize(18); tv.setGravity(android.view.Gravity.CENTER); tv.setPadding(64, 64, 64, 64);
        tv.setBackgroundColor(0xF0101010); tv.setKeepScreenOn(true); tv.setClickable(true);
        tv.setText(d3Ui().getString(R.string.d3_start_checking_archives, 0));
        gameFrame.addView(tv, new FrameLayout.LayoutParams(-1, -1));
        final long[] pr = new long[2];
        tv.post(new Runnable() { @Override public void run() {
            if (!cpkVerifying) return;
            try { nativeCpkProgress(pr); } catch (Throwable t) { /* older native */ }
            tv.setText(d3Ui().getString(R.string.d3_start_checking_archives, pr[1] > 0 ? (int) Math.min(100, pr[0] * 100 / pr[1]) : 0));
            tv.bringToFront(); tv.postDelayed(this, 500);
        } });
        final String files = getFilesDir().getAbsolutePath();
        new Thread(() -> {
            String r;
            try { r = nativeCpkVerify(src, files); } catch (Throwable t) { new File(files, "cpk-crc.next").delete(); r = "\n\tarchives: full check failed: " + t; }
            final String res = r;
            runOnUiThread(() -> {
                cpkVerifying = false; gameFrame.removeView(tv);
                int cut = res.indexOf("\n\t");
                String bad = cut >= 0 ? res.substring(0, cut) : res, log = cut >= 0 ? res.substring(cut + 2) : "";
                if (!log.isEmpty()) crumb(log);
                if (!bad.isEmpty()) { showStartError(d3Ui().getString(R.string.d3_start_corrupt_archives, bad)); return; }
                startHost();
            });
        }, "dm-cpkcrc").start();
        return true;
    }

    private void showStartError(String message) {
        // [DOOM] every error screen writes a report at once and names it (CrashLog.java)
        if (DOOM) message += "\n\n" + d3Ui().getString(R.string.d3_start_report) + startErrorReport(message).getAbsolutePath();
        TextView t = new TextView(this);
        t.setText(message); t.setTextSize(20); t.setPadding(64, 64, 64, 64);
        setContentView(t);
    }

    // 原生线程只投递主线程工作，不持有 Activity，也不直接操作视图。
    // Native threads only post UI work; they neither retain the Activity nor touch views.
    private static void showNativeFailure(int code) {
        bootFailure = code;
        DmActivity activity = current.get();
        if (activity != null) activity.runOnUiThread(() -> {
            if (!activity.isDestroyed()) activity.showBootFailure();
        });
    }

    private void showBootFailure() {
        releaseTouches();
        // [D3] KB DRV-07 (DOOM 2.56, issue #33 there): Vulkan failed with a custom driver and the native side could not retry with the system
        // driver in this process (VkDrivers.graphicsFailed: the choice is already reset): a new process starts with the system driver and says why
        if (D3 && bootFailure == -6 && (driverRestart || vkDrivers().graphicsFailed())) {
            if (!driverRestart) { driverRestart = true; crumb("restart in a new process for the Vulkan driver fell back to the system driver");
                startActivity(new Intent(this, DmRestart.class).putExtra("pid", android.os.Process.myPid())); }
            return;
        }
        showStartError(getString(bootFailure == -6 ? R.string.dmAndroidGraphicsFailed : R.string.dmAndroidHostStopped));
    }

    private static void showNativeInput(long id, String title, String sub, String guide, String initial,
                                        int maxChars, int nameRule, int numericMax) {
        DmActivity activity = current.get();
        if (activity == null) { nativeTextResult(id, false, ""); return; }
        activity.runOnUiThread(() -> activity.openInput(id, title, sub, guide, initial, maxChars, nameRule != 0, numericMax));
    }

    private void openInput(long id, String title, String sub, String guide, String initial,
                           int maxChars, boolean nameRule, int numericMax) {
        if (!resumed || isFinishing() || isDestroyed() || inputDialog != null) { nativeTextResult(id, false, ""); return; }
        releaseTouches();
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setInputType(numericMax >= 0 ? InputType.TYPE_CLASS_NUMBER : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setHint(nameRule ? getString(R.string.dmNameBlankRandom) : guide);
        input.setText(TextInputRules.normalize(initial, maxChars, nameRule, numericMax));
        input.setSelection(input.length());
        String message = sub + (sub.isEmpty() || guide.isEmpty() ? "" : "\n") + guide;
        if (nameRule) message += (message.isEmpty() ? "" : "\n") + getString(R.string.dmNameRule);
        if (numericMax >= 0) message = getString(R.string.dmAndroidQuantityRange, numericMax);
        if (title.isEmpty()) title = getString(nameRule ? R.string.dmNameTitle : numericMax >= 0 ? R.string.dmQtyTitle : R.string.dmInputTitle);
        final boolean[] finished = {false};
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(title).setMessage(message).setView(input)
            .setPositiveButton(R.string.dmConfirm, null).setNegativeButton(R.string.dmCancel, (d, which) -> {})
            .create();
        inputDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (inputDialog == dialog) inputDialog = null;
            if (!finished[0]) { finished[0] = true; nativeTextResult(id, false, ""); }
            if (resumed) immersiveBars();
        });
        dialog.setOnShowListener(d -> {
            // Latin keyboards (Gboard, SwiftKey, ...) keep the word under the cursor as a composing span for as long as the cursor stays at
            // its end, even with NO_SUGGESTIONS, so "composing" used to block OK with "finish choosing characters" until the player moved the
            // cursor (TL2 issue #15, TL2 3ee6ad2). Composing no longer disables OK: the rule check runs on the visible text, and OK ends the
            // composition itself (below) before it reads the text.
            Runnable check = () -> {
                int error = nameRule ? TextInputRules.nameError(input.getText().toString()) : 0;
                input.setError(error == 1 ? getString(R.string.dmNameTooShort) : error == 2 ? getString(R.string.dmNameEdge) : null);
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(error == 0);
            };
            Runnable settle = () -> {
                Editable text = input.getText();
                if (BaseInputConnection.getComposingSpanStart(text) < 0) {
                    String normalized = TextInputRules.normalize(text.toString(), maxChars, nameRule, numericMax);
                    if (!normalized.contentEquals(text)) { input.setText(normalized); input.setSelection(input.length()); return; }
                }
                check.run();
            };
            // 输入法结束组字（点候选、按完成）时常常只去掉组字标记、文字不变：TextWatcher 收不到，「确定」一直灰、提示停在「先选完字」。
            // 组字状态一变就和文字变化一样处理（规整 + 重判）：SpanWatcher 挂在文字上，Editable.Factory 让每次 setText 换上的新文字也挂着它。
            // When the IME finishes composing (picking a candidate, Done) it often only removes the composing span and keeps the text: TextWatcher is not
            // called, so OK stays disabled with "finish choosing characters". A change of composing state is handled like a text change (normalize + check):
            // a SpanWatcher sits on the text, and an Editable.Factory attaches it to the new text after every setText.
            SpanWatcher composingWatch = new SpanWatcher() {
                boolean composing = BaseInputConnection.getComposingSpanStart(input.getText()) >= 0;
                private void changed(Spannable text) {
                    boolean now = BaseInputConnection.getComposingSpanStart(text) >= 0;
                    if (now != composing) { composing = now; input.post(settle); }
                }
                public void onSpanAdded(Spannable text, Object what, int start, int end) { changed(text); }
                public void onSpanRemoved(Spannable text, Object what, int start, int end) { changed(text); }
                public void onSpanChanged(Spannable text, Object what, int ostart, int oend, int nstart, int nend) { changed(text); }
            };
            input.setEditableFactory(new Editable.Factory() {
                @Override public Editable newEditable(CharSequence source) {
                    Editable e = super.newEditable(source);
                    e.setSpan(composingWatch, 0, e.length(), Spanned.SPAN_INCLUSIVE_INCLUSIVE);
                    return e;
                }
            });
            input.getText().setSpan(composingWatch, 0, input.length(), Spanned.SPAN_INCLUSIVE_INCLUSIVE);
            input.addTextChangedListener(new TextWatcher() {
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                public void onTextChanged(CharSequence s, int start, int before, int count) {}
                public void afterTextChanged(Editable text) { settle.run(); }
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                Editable text = input.getText();
                if (BaseInputConnection.getComposingSpanStart(text) >= 0) {   // OK ends a running composition: keep the text, drop the span
                    BaseInputConnection.removeComposingSpans(text);
                    android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                    if (imm != null) imm.restartInput(input);
                    String normalized = TextInputRules.normalize(text.toString(), maxChars, nameRule, numericMax);
                    if (!normalized.contentEquals(text)) { input.setText(normalized); input.setSelection(input.length()); }
                    if (nameRule && TextInputRules.nameError(input.getText().toString()) != 0) { check.run(); return; }
                }
                finished[0] = true;
                nativeTextResult(id, true, input.getText().toString());
                dialog.dismiss();
            });
            check.run();
            input.requestFocus();
            if (dialog.getWindow() != null) dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        });
        dialog.show();
    }

    private void releaseTouches() {
        clearZoomMod();
        if (touchOverlay != null) touchOverlay.cancelTouches();
        if (d3Pad != null) d3Pad.releaseAll();   // [D3] nothing stays held while the window is away (dialogs, pause)
        if (started) nativeTouch(0, new int[0], new float[0], new float[0]);
    }

    private void updateRefresh() {
        if (!libraryLoaded) return;
        android.view.Display d = view.getDisplay();
        nativeRefresh(d == null ? 0 : d.getRefreshRate());
        if (d != null) nativeRotation(d.getRotation());
    }

    // 游戏手柄：手柄 / 摇杆 / 十字键来源（非虚拟设备）的按键与摇杆交原生层；原生层不认的键照常交给系统。
    // Game controllers: keys and sticks from gamepad / joystick / d-pad sources of a real (not virtual) device go to the native layer; a key
    // the native layer does not map goes on to the system as usual. The phone's own Back (a virtual keyboard source) is never taken.
    private static boolean controller(InputDevice d, int source) {
        if (d == null || d.isVirtual()) return false;
        return (source & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD || (source & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
            || (source & InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD;
    }
    @Override public boolean dispatchTouchEvent(MotionEvent e) {
        if (D3 && started && inputDialog == null && (front == null || !front.isOpen())
            && (d3Pad == null || !d3Pad.editing()) && doomPrefs().getBoolean("d3_pinch_zoom", false)) {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_POINTER_DOWN && e.getPointerCount() == 2) {
                float dx = e.getX(0) - e.getX(1), dy = e.getY(0) - e.getY(1);
                pinchStartDist = (float) Math.hypot(dx, dy);
                pinchStartZoom = Math.max(70, Math.min(140, doomPrefs().getInt("d3_zoom", 100)));
                return true;
            } else if (action == MotionEvent.ACTION_MOVE && e.getPointerCount() == 2 && pinchStartDist > 40f) {
                float dx = e.getX(0) - e.getX(1), dy = e.getY(0) - e.getY(1);
                float curDist = (float) Math.hypot(dx, dy);
                if (curDist > 20f) {
                    applyLiveZoom(Math.round(pinchStartZoom * (pinchStartDist / curDist)));
                }
                return true;
            } else if (action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                pinchStartDist = 0f;
            }
        } else {
            pinchStartDist = 0f;
        }
        return super.dispatchTouchEvent(e);
    }
    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (front != null && front.key(e)) { clearZoomMod(); return true; }   // [front] the pause menu: Back / Home / Menu, its navigation; nothing reaches a held game
        if (D3 && started && inputDialog == null && (front == null || !front.isOpen())) {
            int kc = e.getKeyCode(), act = e.getAction();
            if (kc == KeyEvent.KEYCODE_BUTTON_THUMBL) {
                if (act == KeyEvent.ACTION_DOWN) zoomL3Held = true;
                else if (act == KeyEvent.ACTION_UP) { zoomL3Held = false; if (!zoomModActive()) stopZoomRepeat(); }
            } else if (kc == KeyEvent.KEYCODE_BUTTON_L2) {
                if (act == KeyEvent.ACTION_DOWN) zoomL2KeyHeld = true;
                else if (act == KeyEvent.ACTION_UP) { zoomL2KeyHeld = false; if (!zoomModActive()) stopZoomRepeat(); }
            } else if (zoomModActive()) {
                if (kc == KeyEvent.KEYCODE_DPAD_UP) {
                    if (act == KeyEvent.ACTION_DOWN) startZoomRepeat(-1);
                    else if (act == KeyEvent.ACTION_UP) stopZoomRepeat();
                    return true;
                }
                if (kc == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (act == KeyEvent.ACTION_DOWN) startZoomRepeat(1);
                    else if (act == KeyEvent.ACTION_UP) stopZoomRepeat();
                    return true;
                }
                if (kc == KeyEvent.KEYCODE_BUTTON_THUMBR) {
                    if (act == KeyEvent.ACTION_DOWN) { stopZoomRepeat(); applyLiveZoom(100); }
                    return true;
                }
            }
        } else {
            clearZoomMod();
        }
        if (DOOM && e.getAction() == KeyEvent.ACTION_DOWN) android.util.Log.i("dm", "[input] java key " + e.getKeyCode() + " source 0x" + Integer.toHexString(e.getSource()) + " device " + e.getDeviceId() + " started " + started + " dialog " + (inputDialog != null));
        if (started && inputDialog == null && (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP)
            && (controller(e.getDevice(), e.getSource())
                || (DOOM && ((e.getSource() & InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD || e.getSource() == 0) && e.getKeyCode() != KeyEvent.KEYCODE_BACK
                    && e.getKeyCode() != KeyEvent.KEYCODE_SCROLL_LOCK))   // [ETERNAL] Scroll Lock = tools/keep_awake.sh's screen keep-alive, not game input   // [DOOM] keyboard too
            && nativePadKey(e.getDeviceId(), e.getKeyCode(), e.getAction() == KeyEvent.ACTION_DOWN)) {
            if (DOOM && controller(e.getDevice(), e.getSource()) && (e.getSource() & (InputDevice.SOURCE_GAMEPAD | InputDevice.SOURCE_JOYSTICK)) != 0) padUsed(e.getDeviceId());
            return true;
        }
        return super.dispatchKeyEvent(e);
    }
    @Override public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if (front != null && front.motion(e)) { clearZoomMod(); return true; }   // [front] the menu's navigation by hat / stick; a held game gets no axes
        int src = e.getSource();
        if (started && inputDialog == null && e.getAction() == MotionEvent.ACTION_MOVE && e.getDevice() != null && !e.getDevice().isVirtual()
            && (src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
            float lt = Math.max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE));
            zoomL2AxisHeld = lt > 0.5f;
            if (!zoomModActive()) stopZoomRepeat();
            float hatY = e.getAxisValue(MotionEvent.AXIS_HAT_Y);
            if (D3 && zoomModActive() && (front == null || !front.isOpen())) {
                if (hatY < -0.5f) { startZoomRepeat(-1); hatY = 0f; }
                else if (hatY > 0.5f) { startZoomRepeat(1); hatY = 0f; }
                else stopZoomRepeat();
            }
            nativePadAxes(e.getDeviceId(), e.getAxisValue(MotionEvent.AXIS_X), e.getAxisValue(MotionEvent.AXIS_Y),
                e.getAxisValue(MotionEvent.AXIS_Z), e.getAxisValue(MotionEvent.AXIS_RZ),
                Math.max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE)),
                Math.max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS)),
                e.getAxisValue(MotionEvent.AXIS_HAT_X), hatY);
            if (DOOM && (Math.abs(e.getAxisValue(MotionEvent.AXIS_X)) > 0.5f || Math.abs(e.getAxisValue(MotionEvent.AXIS_Y)) > 0.5f
                || Math.abs(e.getAxisValue(MotionEvent.AXIS_Z)) > 0.5f || Math.abs(e.getAxisValue(MotionEvent.AXIS_RZ)) > 0.5f
                || e.getAxisValue(MotionEvent.AXIS_HAT_X) != 0 || e.getAxisValue(MotionEvent.AXIS_HAT_Y) != 0)) padUsed(e.getDeviceId());
            return true;
        }
        return super.dispatchGenericMotionEvent(e);
    }
    @Override public void onInputDeviceAdded(int id) { updatePadVisibility(); }
    @Override public void onInputDeviceChanged(int id) { updatePadVisibility(); }
    @Override public void onInputDeviceRemoved(int id) { if (libraryLoaded) nativePadRemoved(id); usedPads.remove(id); updatePadVisibility(); }

    // [DOOM] A real controller connected (external gamepad / joystick): the on-screen pad hides all but the settings button,
    // and comes back when the last one is disconnected.
    // A device counts only once it has sent controller input: emulators (LDPlayer's "joystick") and some phones register
    // always-present gamepad-class devices for key mapping, which would hide the pad with no controller in hand.
    // [D3] (from the DOOM 2016 port, its issue #5) Only a device that looks like a game controller counts, besides having sent input: an
    // external one (USB / Bluetooth) with face buttons or a stick, or a built-in one (handheld consoles) with both. HyperOS phones list
    // built-in input devices that call themselves gamepad / joystick without being one (POCO F6), and some send a key now and then.
    private final java.util.Set<Integer> usedPads = new java.util.HashSet<>();
    private void padUsed(int id) { if (usedPads.add(id)) updatePadVisibility(); }
    private static boolean looksLikeController(InputDevice d) {
        if (d == null || d.isVirtual()) return false;
        int s = d.getSources();
        if ((s & InputDevice.SOURCE_GAMEPAD) != InputDevice.SOURCE_GAMEPAD && (s & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) return false;
        boolean[] k = d.hasKeys(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y);
        boolean buttons = k[0] && k[1] && (k[2] || k[3]);
        boolean stick = d.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_JOYSTICK) != null && d.getMotionRange(MotionEvent.AXIS_Y, InputDevice.SOURCE_JOYSTICK) != null;
        return d.isExternal() ? buttons || stick : buttons && stick;
    }
    private boolean physicalController(InputDevice d) { return d != null && usedPads.contains(d.getId()) && looksLikeController(d); }
    private String lastInputDevices;
    void updatePadVisibility() {
        if (doomPad == null && d3Pad == null) return;
        boolean any = false; StringBuilder list = new StringBuilder();
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice d = InputDevice.getDevice(id); if (d == null) continue;
            boolean c = physicalController(d); any |= c;
            list.append("\n  ").append(id).append(" \"").append(d.getName()).append("\" sources 0x").append(Integer.toHexString(d.getSources()))
                .append(d.isVirtual() ? " virtual" : "").append(d.isExternal() ? " external" : " built-in").append(looksLikeController(d) ? " controller-like" : "")
                .append(usedPads.contains(id) ? " used" : "").append(c ? " -> controller" : "");
        }
        String s = list.toString();   // one log per change: which device hides the on-screen pad is visible in boot.log
        if (!s.equals(lastInputDevices)) { lastInputDevices = s; android.util.Log.i("dm", "[input] devices (on-screen pad " + (any ? "hidden: controller" : "shown") + "):" + s); }
        if (doomPad != null) doomPad.setControllerMode(any);
        if (d3Pad != null) d3Pad.setControllerMode(any && startedMpPads != 2);   // [D3] co-op mode 2: the touch pad stays for player 1
    }
    @Override public void onDisplayAdded(int id) { updateRefresh(); }
    @Override public void onDisplayRemoved(int id) { updateRefresh(); }
    @Override public void onDisplayChanged(int id) { updateRefresh(); }
    @Override protected void onResume() { super.onResume(); resumed = true; immersiveBars(); startHost(); updateRefresh(); if (d3Pad != null) d3Pad.setHostResumed(true); if (started) { nativeFocus(3); if (touchOverlay != null && bootFailure == 0) touchOverlay.setInputEnabled(true); } }
    @Override protected void onPause() { resumed = false; if (d3Pad != null) d3Pad.setHostResumed(false); if (inputDialog != null) inputDialog.dismiss(); releaseTouches(); if (touchOverlay != null) touchOverlay.setInputEnabled(false); if (started) nativeFocus(0); super.onPause(); }
    @Override protected void onStart() { super.onStart(); if (started) { nativeFocus(2); if (DOOM && bootFailure == 0) CrashLog.session(this, "fg"); } }   // [DOOM] session state for CrashLog
    @Override protected void onStop() { if (started) { nativeFocus(1); if (DOOM && bootFailure == 0) CrashLog.session(this, "bg"); }
        if (DOOM && libraryLoaded) { android.content.Context app = getApplicationContext(); new Thread(() -> CrashLog.mirrorBootLogs(app), "dm-logcopy").start(); }   // [DOOM] boot.log next to crash.txt
        com.xiaoboluo.d2r.widget.HeroWidgetProvider.requestUpdate(this); super.onStop(); }
    @Override protected void onDestroy() { if (updates != null) updates.dismiss(); if (DOOM && isFinishing()) { crumb("activity finishing"); CrashLog.sessionEnd(this); } if (displays != null) displays.unregisterDisplayListener(this); if (inputs != null) inputs.unregisterInputDeviceListener(this); if (inputDialog != null) inputDialog.dismiss(); if (current.get() == this) current.clear(); super.onDestroy(); }
    @Override public void onWindowFocusChanged(boolean f) { super.onWindowFocusChanged(f); if (f) immersiveBars(); else releaseTouches(); }

    @Override public void surfaceCreated(SurfaceHolder h) {}
    @Override public void surfaceChanged(SurfaceHolder h, int format, int w, int ht) {
        if (libraryLoaded) nativeSurface(h.getSurface(), w, ht);
        updateRefresh();
        startHost();
    }
    @Override public void surfaceDestroyed(SurfaceHolder h) { releaseTouches(); if (libraryLoaded) nativeSurface(null, 0, 0); }

}
