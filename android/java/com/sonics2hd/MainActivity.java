package com.sonicorca.s2hd;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.pm.ActivityInfo;
import android.content.res.AssetManager;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.RelativeLayout;
import android.widget.ImageView;
import android.widget.Toast;

import org.libsdl.app.SDLActivity;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Sonic 2 HD Android entry point.
 *
 * Extends SDLActivity (fullscreen landscape GL surface, SDL audio/input).
 * Before the SDL thread starts it:
 *  1. copies the managed assemblies bundled in assets/managed/ into the
 *     internal files directory (<files>/managed), where the native Mono host
 *     (libmain.so) loads S2HD.dll from, and
 *  2. creates the game-files skeleton in the external files directory
 *     (<external>/S2HD/{data,mods,shaders}) where the user places a copy of
 *     the original S2HD release (data/*.dat resource files + shaders/*.shader).
 *
 * A touch-control overlay (large D-pad + jump + pause/start, drawn from
 * android/touch_controls.png) is added on top of the SDL surface.
 */
public class MainActivity extends SDLActivity {

    private static final String TAG = "S2HD";
    private static final String MANAGED_VERSION = "net10-android-arm64-v2";

    /**
     * Marker for the copied managed assemblies. It includes the APK update
     * time so installing a new build refreshes filesDir/managed instead of
     * running stale DLLs against the new native libraries.
     */
    private String managedVersion() {
        try {
            return MANAGED_VERSION + "-" + getPackageManager()
                    .getPackageInfo(getPackageName(), 0).lastUpdateTime;
        } catch (Exception e) {
            return MANAGED_VERSION;
        }
    }

    @Override
    protected String[] getLibraries() {
        return new String[]{"SDL2", "main"};
    }

    @Override
    protected String getMainFunction() {
        return "SDL_main";
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Hard landscape lock: the game is never playable in portrait, even
        // when the system rotation lock / auto-rotate setting says otherwise.
        lockLandscape();
        applyFullscreenImmersive();
        try {
            prepareManagedAssemblies();
        } catch (Exception e) {
            Log.e(TAG, "Failed to prepare managed assemblies", e);
        }
        try {
            prepareGameFilesSkeleton();
        } catch (Exception e) {
            Log.e(TAG, "Failed to prepare game files skeleton", e);
        }
        try {
            prepareBundledGameFiles();
        } catch (Exception e) {
            Log.e(TAG, "Failed to copy bundled game files", e);
        }
        attachTouchOverlay();
        showLogoSplash();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyFullscreenImmersive();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Re-assert the lock: returning from the background or a system UI
        // that changed the requested orientation must not leave the game in
        // portrait.
        lockLandscape();
        applyFullscreenImmersive();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (newConfig.orientation != Configuration.ORIENTATION_LANDSCAPE) {
            lockLandscape();
        }
        applyFullscreenImmersive();
    }

    private void lockLandscape() {
        try {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
        } catch (Throwable t) {
            Log.w(TAG, "Could not lock landscape orientation", t);
        }
    }

    /**
     * The Android Back button is forwarded to the game as Escape: menus use
     * it to leave the current (sub)menu, the pause menu closes on it, and a
     * level turns it into the pause menu. Finishing the activity on Back made
     * it impossible to leave a menu without killing the game.
     */
    @Override
    public void onBackPressed() {
        try {
            SDLActivity.onNativeKeyDown(KeyEvent.KEYCODE_ESCAPE);
            SDLActivity.onNativeKeyUp(KeyEvent.KEYCODE_ESCAPE);
        } catch (Throwable t) {
            Log.w(TAG, "Could not forward Back to the game", t);
            super.onBackPressed();
        }
    }

    /**
     * Edge-to-edge immersive landscape: hide the status and navigation bars,
     * draw under the display cutout and keep the bars transient (sticky
     * immersive) so a swipe from an edge still reveals them. Without this the
     * SDL surface is inset or covered by the system bars, which is what
     * produced the black bands and the clipped top HUD.
     */
    private void applyFullscreenImmersive() {
        Window window = getWindow();
        if (window == null) return;
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            window.setAttributes(lp);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            window.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    /**
     * Show an unrecoverable error to the user instead of silently closing.
     * Called from the native host (libmain.so) and from managed code via
     * s2hd_show_fatal_message(); the caller blocks until the dialog is
     * dismissed (Exit terminates the process).
     */
    public void showFatalError(final String title, final String message) {
        Log.e(TAG, (title != null ? title : "Sonic 2 HD") + ": " + message);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle(title != null ? title : "Sonic 2 HD")
                            .setMessage(message)
                            .setCancelable(false)
                            .setPositiveButton("Exit", new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface dialog, int which) {
                                    finishAffinity();
                                    System.exit(0);
                                }
                            })
                            .show();
                } catch (Throwable t) {
                    Log.e(TAG, "Could not show error dialog", t);
                    try {
                        Toast.makeText(MainActivity.this, (title != null ? title + ": " : "") + message,
                                Toast.LENGTH_LONG).show();
                    } catch (Throwable ignored) {
                    }
                    finish();
                }
            }
        });
    }

    /**
     * Brief logo splash on top of the SDL surface. It is a plain overlay view
     * removed after a moment, so it cannot affect the fullscreen flags, the
     * GL render loop or the save system.
     */
    private void showLogoSplash() {
        try {
            if (mLayout == null) return;
            int logoId = getResources().getIdentifier("s2hd_logo", "drawable", getPackageName());
            if (logoId == 0) return;
            final ImageView splash = new ImageView(this);
            splash.setImageResource(logoId);
            splash.setBackgroundColor(0xFF000000);
            splash.setScaleType(ImageView.ScaleType.FIT_CENTER);
            splash.setLayoutParams(new RelativeLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            mLayout.addView(splash);
            splash.bringToFront();
            splash.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        ((ViewGroup) splash.getParent()).removeView(splash);
                    } catch (Throwable ignored) {
                    }
                }
            }, 1200);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to show logo splash", t);
        }
    }

    private void attachTouchOverlay() {        try {
            if (mLayout != null) {
                TouchOverlayView overlay = new TouchOverlayView(this);
                RelativeLayout.LayoutParams params = new RelativeLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                overlay.setLayoutParams(params);
                mLayout.addView(overlay);
                overlay.bringToFront();
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to attach touch overlay", e);
        }
    }

    /** Copy assets/managed/*.dll into filesDir/managed (idempotent, versioned). */
    private void prepareManagedAssemblies() throws IOException {
        File managedDir = new File(getFilesDir(), "managed");
        File marker = new File(managedDir, ".version");
        String version = managedVersion();
        boolean upToDate = false;
        try {
            if (marker.isFile()) {
                String v = new String(readAllBytes(marker), StandardCharsets.UTF_8);
                upToDate = version.equals(v.trim());
            }
        } catch (Exception ignored) {
        }
        if (upToDate) return;

        if (!managedDir.exists()) managedDir.mkdirs();
        AssetManager assets = getAssets();
        String[] files = assets.list("managed");
        if (files == null) {
            Log.e(TAG, "No managed assets found in APK");
            return;
        }
        int copied = 0;
        for (String name : files) {
            if (!name.endsWith(".dll")) continue;
            File out = new File(managedDir, name);
            try (InputStream in = assets.open("managed/" + name);
                 OutputStream os = new FileOutputStream(out)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                copied++;
            }
        }
        if (copied == 0) {
            Log.e(TAG, "No managed assemblies were copied from the APK; not writing the version marker");
            return;
        }
        writeBytes(marker, version.getBytes(StandardCharsets.UTF_8));
        Log.i(TAG, "Copied " + copied + " managed assemblies to " + managedDir.getAbsolutePath());
    }

    /**
     * Create <externalFiles>/S2HD/{data,mods,shaders} plus a README on first
     * run. Existing user files are never touched.
     */
    private void prepareGameFilesSkeleton() throws IOException {
        File ext = getExternalFilesDir(null);
        File root = ext != null ? new File(ext, "S2HD")
                : new File(getFilesDir(), "S2HD");
        String[] subdirs = {"data", "mods", "shaders"};
        for (String sub : subdirs) {
            File d = new File(root, sub);
            if (!d.exists()) d.mkdirs();
        }
        File readme = new File(root, "README.txt");
        if (!readme.exists()) {
            String text = "Sonic 2 HD (Android)\n\n"
                    + "Place a copy of the original Sonic 2 HD release files here:\n"
                    + "  data/     - *.dat resource files (SORF archives)\n"
                    + "  mods/     - optional mod *.dat files\n"
                    + "  shaders/  - *.shader files from the original release\n\n"
                    + "Files bundled into the APK (android/import-game-files.sh) are\n"
                    + "copied here automatically on first launch; existing files are\n"
                    + "never overwritten.\n\n"
                    + "Then restart the game.\n";
            writeBytes(readme, text.getBytes(StandardCharsets.UTF_8));
        }
        Log.i(TAG, "Game files root: " + root.getAbsolutePath());
    }

    /**
     * Copy original game files staged into the APK (assets/game/{data,shaders,
     * mods}) by android/import-game-files.sh into the app files folder.
     * Existing user files are never overwritten.
     */
    private void prepareBundledGameFiles() throws IOException {
        File ext = getExternalFilesDir(null);
        File root = ext != null ? new File(ext, "S2HD")
                : new File(getFilesDir(), "S2HD");
        AssetManager assets = getAssets();
        // Shaders shipped in an older APK may be invalid for current GLSL ES
        // drivers; refresh them whenever the APK changes. The huge data/*.dat
        // and user mods are never overwritten.
        File marker = new File(root, ".bundled-assets-version");
        String version = managedVersion();
        boolean refreshShaders = true;
        try {
            if (marker.isFile()) {
                String v = new String(readAllBytes(marker), StandardCharsets.UTF_8);
                refreshShaders = !version.equals(v.trim());
            }
        } catch (Exception ignored) {
        }
        int copied = 0;
        copied += copyAssetTree(assets, "game/data", new File(root, "data"), false);
        copied += copyAssetTree(assets, "game/shaders", new File(root, "shaders"), refreshShaders);
        copied += copyAssetTree(assets, "game/mods", new File(root, "mods"), false);
        if (copied > 0) {
            Log.i(TAG, "Copied " + copied + " bundled game file(s) to " + root.getAbsolutePath());
        }
        if (refreshShaders) {
            writeBytes(marker, version.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static int copyAssetTree(AssetManager assets, String assetPath, File dest,
                                     boolean overwrite) throws IOException {
        String[] children = assets.list(assetPath);
        if (children == null || children.length == 0) return 0;
        if (!dest.exists() && !dest.mkdirs()) return 0;
        int copied = 0;
        for (String child : children) {
            String childAsset = assetPath + "/" + child;
            File childDest = new File(dest, child);
            String[] grand = assets.list(childAsset);
            if (grand != null && grand.length > 0) {
                copied += copyAssetTree(assets, childAsset, childDest, overwrite);
            } else {
                if (childDest.exists() && !overwrite) continue;
                try (InputStream in = assets.open(childAsset);
                     OutputStream os = new FileOutputStream(childDest)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                    copied++;
                } catch (IOException e) {
                    // Empty directory entry in assets, nothing to copy.
                }
            }
        }
        return copied;
    }

    // java.nio.file is API 26+, the app supports API 24 (Android 7.0).
    private static byte[] readAllBytes(File file) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static void writeBytes(File file, byte[] data) throws IOException {
        try (OutputStream os = new FileOutputStream(file)) {
            os.write(data);
        }
    }
}
