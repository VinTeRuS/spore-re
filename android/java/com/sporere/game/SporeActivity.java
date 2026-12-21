package com.sporere.game;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.system.ErrnoException;
import android.system.Os;
import android.view.ViewGroup;
import android.view.Gravity;
import android.util.TypedValue;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.view.WindowManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

import org.libsdl.app.SDLActivity;
import org.libsdl.app.SDLSurface;

/** SDL's activity running the native port (libmain.so: the recompiled engine and its platform layer). */
public class SporeActivity extends SDLActivity {
    @Override
    protected String[] getLibraries() {
        return new String[] {"SDL2", dxvkLibrary(), modernCpu() ? "main" : "main_v80"};
    }

    /**
     * DXVK 2.x needs Vulkan 1.3. Where the system driver has less (older Mali, PowerVR, Adreno without Turnip) the
     * APK's libdxvk_d3d9_110.so (DXVK 1.10.3) or libdxvk_d3d9_19.so (DXVK 1.9.2) is loaded instead; both are Vulkan
     * 1.1 builds with the soname libdxvk_d3d9.so, so libmain links to whichever is loaded. 1.10 comes first, 1.9 after
     * a 1.10 run that crashed before frame 300 (dxvk110_failed, vulkan_driver.cpp). Adreno 8xx always gets 1.9.2
     * (DXVK 2.x drew stripes there: #15, #26, #27). ⚙ → Renderer (dxvk_version) overrides the choice.
     */
    private String dxvkLibrary() {
        File libs = new File(getApplicationInfo().nativeLibraryDir);
        boolean has110 = new File(libs, "libdxvk_d3d9_110.so").exists();
        boolean has19 = new File(libs, "libdxvk_d3d9_19.so").exists();
        if (!has110 && !has19) return "dxvk_d3d9";
        String forced = iniValue("dxvk_version");
        if (forced.equals("2")) return "dxvk_d3d9";
        boolean f110 = forced.equals("110") || forced.equals("1.10");
        boolean f19 = forced.equals("19") || forced.equals("1.9") || (forced.isEmpty() || forced.equals("auto")) && adreno8xx();
        File ext = getExternalFilesDir(null);
        boolean custom = Os.getenv("SPORERE_CUSTOM_DRIVER") != null;
        // vulkan_driver.cpp leaves dxvk19_auto where ARM's driver is r38 or older (DXVK 2.x draws garbage there)
        boolean oldArm = ext != null && new File(ext, "dxvk19_auto").exists();
        if (!f110 && !f19 && !(oldArm && !custom)) {
            // Adreno: Turnip brings Vulkan 1.3, unless it failed here or the phone's driver is chosen
            boolean turnipFailed = ext != null && new File(ext, "turnip_failed").exists();
            boolean systemDriver = iniValue("vulkan_driver").equals("system");
            if ((new File("/dev/kgsl-3d0").exists() && !turnipFailed && !systemDriver) || custom) return "dxvk_d3d9";
            android.content.pm.PackageManager pm = getPackageManager();
            // 0x403000 = Vulkan 1.3; a phone without the feature at all has no Vulkan the game could use anyway
            if (!pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, 0x401000)
                    || pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, 0x403000)) {
                return "dxvk_d3d9";
            }
        }
        // Vulkan 1.1-only drivers (Mali r2x, e.g. Kirin 820E): DXVK 1.10 crashed in vkCreateGraphicsPipelines, so 1.9 first
        boolean vk11only = !getPackageManager().hasSystemFeature(
                android.content.pm.PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, 0x402000);
        boolean failed110 = (ext != null && new File(ext, "dxvk110_failed").exists()) || (vk11only && !f110);
        boolean use110 = has110 && !f19 && (f110 || !failed110 || !has19);
        if (!use110 && !has19) return "dxvk_d3d9";
        try {
            Os.setenv(use110 ? "SPORERE_DXVK110" : "SPORERE_DXVK19", "1", true);
        } catch (ErrnoException e) {
            return "dxvk_d3d9";
        }
        return use110 ? "dxvk_d3d9_110" : "dxvk_d3d9_19";
    }

    /** A value from sporere.ini (the game folder's wins over the app's, as in the game), "" when unset. */
    private String iniValue(String key) {
        String v = "";
        String game = Os.getenv("SPORERE_GAME");
        File[] files = {new File(getExternalFilesDir(null), "sporere.ini"),
                new File(game != null ? game : getExternalFilesDir(null) + "/game", "sporere.ini")};
        for (File f : files) {
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                for (String line; (line = r.readLine()) != null;) {
                    String[] kv = line.split("=", 2);
                    if (kv.length == 2 && kv[0].trim().equalsIgnoreCase(key)) v = kv[1].trim().toLowerCase(java.util.Locale.ROOT);
                }
            } catch (IOException e) {
                // no ini: defaults
            }
        }
        return v;
    }

    /** Adreno 8xx (KGSL gpu_model "Adreno8..."): DXVK 2.x drew horizontal stripes there. */
    private boolean adreno8xx() {
        try (BufferedReader r = new BufferedReader(new FileReader("/sys/class/kgsl/kgsl-3d0/gpu_model"))) {
            String model = r.readLine();
            return model != null && model.startsWith("Adreno8");
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * libmain.so is built for ARMv8.2 with RCpc (LDAPR keeps the emulated x86 memory ordering cheap) and LSE atomics;
     * older cores (Cortex-A53/A73, e.g. Snapdragon 6xx) get libmain_v80.so, built for ARMv8.0. Every core must have
     * both features: big.LITTLE phones list each core's features separately.
     */
    private static boolean modernCpu() {
        int cores = 0;
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/cpuinfo"))) {
            for (String line; (line = r.readLine()) != null;) {
                if (!line.startsWith("Features")) continue;
                List<String> features = Arrays.asList(line.substring(line.indexOf(':') + 1).trim().split("\\s+"));
                if (!features.contains("atomics") || !features.contains("lrcpc")) return false;
                ++cores;
            }
        } catch (IOException e) {
            return false;
        }
        return cores > 0;
    }

    @Override
    protected SDLSurface createSDLSurface(Context context) {
        return new SporeSurface(context);
    }

    /**
     * The engine runs once per process: a new start of the game gets a fresh process. SDL's onDestroy waits on the UI
     * thread for the game thread to return, which the engine's shutdown can make long enough for an ANR, so a
     * finishing activity ends the process before that.
     */
    @Override
    protected void onDestroy() {
        if (isFinishing() && !redirected) android.os.Process.killProcess(android.os.Process.myPid());
        super.onDestroy();
    }

    /**
     * Asks for the display mode with the highest refresh rate at the current resolution. Some phones (HyperOS,
     * ColorOS) run apps that don't ask at 30 Hz to save power, and the game's frames are tied to the refresh rate
     * (vsync): it was stuck at 30 fps there whatever the FPS limit said.
     */
    private void preferFastDisplayMode() {
        try {
            android.view.Display display = getWindowManager().getDefaultDisplay();
            android.view.Display.Mode current = display.getMode(), best = current;
            for (android.view.Display.Mode m : display.getSupportedModes()) {
                if (m.getPhysicalWidth() == current.getPhysicalWidth()
                        && m.getPhysicalHeight() == current.getPhysicalHeight()
                        && m.getRefreshRate() > best.getRefreshRate()) {
                    best = m;
                }
            }
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.preferredDisplayModeId = best.getModeId();
            lp.preferredRefreshRate = best.getRefreshRate();
            getWindow().setAttributes(lp);
            android.util.Log.i("sporere", "display mode " + best.getRefreshRate() + " Hz (was "
                    + current.getRefreshRate() + " Hz)");
        } catch (RuntimeException e) {
            android.util.Log.w("sporere", "display mode: " + e);
        }
    }

    /**
     * The system bars hidden the Android 11+ way as well: SDL's old SYSTEM_UI_FLAG_* immersive flags left the
     * navigation bar area black on a Redmi Note 14 (HyperOS), with the bottom of the game's picture under it (#32).
     */
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus || redirected || android.os.Build.VERSION.SDK_INT < 30) return;
        getWindow().setDecorFitsSystemWindows(false);
        android.view.WindowInsetsController c = getWindow().getInsetsController();
        if (c == null) return;
        c.hide(android.view.WindowInsets.Type.systemBars());
        c.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
    }

    // Set when this process was started without SetupActivity (recreated from recents after the system killed it).
    private boolean redirected;

    /** Skips loading the native libraries when redirecting: SDL then takes its "broken libraries" path and runs no native code. */
    @Override
    public void loadLibraries() {
        if (redirected) throw new UnsatisfiedLinkError("redirected to setup");
        super.loadLibraries();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // The game folder and driver env come from SetupActivity; a process that lacks them goes through it first
        // (without them the game looked in the empty files/game: "Cannot read .../SporeApp.exe", #41).
        redirected = Os.getenv("SPORERE_SETUP") == null;
        if (redirected) {
            super.onCreate(savedInstanceState);  // required by Activity; loadLibraries is skipped above
            startActivity(new Intent(this, SetupActivity.class));
            finish();
            return;
        }
        // The native side loads the bundled Vulkan driver (Turnip, on Adreno) from the extracted libraries.
        try {
            Os.setenv("SPORERE_NATIVE_LIB_DIR", getApplicationInfo().nativeLibraryDir, true);
            Os.setenv("SPORERE_CREDIT", SetupActivity.CREDIT, true);
            // the game's language follows the phone's unless one is chosen in the settings (advapi32.cpp)
            Os.setenv("SPORERE_SYSTEM_LOCALE", java.util.Locale.getDefault().toLanguageTag(), true);
        } catch (ErrnoException ignored) {
            // the system Vulkan driver is used
        }
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);  // no dimming while playing
        preferFastDisplayMode();
        // Spore is played with the mouse: SporeControls turns touches into mouse input (tap, drag, long press,
        // two-finger camera, pinch zoom) and adds Esc, keyboard, FPS and settings buttons.
        SporeControls controls = new SporeControls(this);
        addContentView(controls, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // the WASD stick above the controls: it takes only touches on itself, the rest falls through
        SporeStick stick = new SporeStick(this);
        addContentView(stick, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        controls.setStick(stick);
        // The author's credit: on start, and small in a corner for the whole game (it lets touches through).
        Toast.makeText(this, SetupActivity.CREDIT, Toast.LENGTH_LONG).show();
        TextView mark = new TextView(this);
        mark.setText(SetupActivity.CREDIT);
        mark.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        mark.setTextColor(0x99ffffff);
        mark.setShadowLayer(3, 1, 1, 0xcc000000);
        mark.setClickable(false);
        mark.setFocusable(false);
        int pad = (int) (6 * getResources().getDisplayMetrics().density);
        mark.setPadding(pad, pad, pad, pad);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        addContentView(mark, lp);
    }

    /** SDL's game surface (the Screen setting sizes it). */
    android.view.View surface() {
        return mSurface;
    }

    @Override
    public void onBackPressed() {
        SporeControls.onBack(this);  // the game's own menu / back, instead of leaving the app
    }
}
