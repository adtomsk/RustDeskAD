package com.carriez.flutter_hbb;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.app.UiModeManager;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLContext;

/**
 * RustDeskAD (#106): "air mouse" and real keys on Android TV through AdHelper (shell/root rights).
 *
 * Start order (in the background, at the first remote mouse/media input of a session):
 *   1. root: if a su binary exists (TOX3 with Magisk) — the first time Magisk asks on the screen;
 *   2. ADB to self: if USB/network debugging is on and adbd listens on TCP (service.adb.tcp.port, 5555) —
 *      the first time Android asks "Allow debugging?" on the screen ("Always allow");
 *   3. wireless debugging (Android 11+, Wi-Fi only): TLS port from service.adb.tls.port, from the
 *      Settings screen or mDNS (_adb-tls-connect._tcp). Pairing is automatic: when Settings shows
 *      "Pair device with pairing code", the code and ip:port are read from the screen (the accessibility
 *      service is already ours) and AdPair pairs the app's key. The code is never stored or logged.
 * If neither works, nothing is shown and nothing changes: input keeps the accessibility path as before.
 * A failed start is retried at most once a minute. The helper ends with the connection (EOF on its stdin).
 */
public final class AdInput {
    private static final String TAG = "RustDeskAD-input";
    private static final long RETRY_MS = 60_000;
    // the client's "Recents" button = middle button held 500 ms; Home = tap (down+up at once)
    private static final long RECENTS_HOLD_MS = 250;
    private static final long DOUBLE_HOME_GAP_MS = 80;
    private static final String[] SU_PATHS = {"/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
            "/debug_ramdisk/su", "/system/sbin/su"};

    private static volatile boolean starting, ready, mouseOk, keysOk;
    private static volatile String via = "";
    private static volatile long lastFail;
    private static Process suProcess;
    private static AdAdb adb;
    private static AdAdb.Stream adbStream;
    private static OutputStream suOut;
    private static final LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();
    private static Boolean tv;
    private static String homePackage;

    // mouse state (input thread)
    private static int lastX = -1, lastY = -1;
    private static volatile boolean sizeSent;
    // Ctrl+Alt+M on the remote keyboard: virtual mouse off (upstream touch path) / on again (#106)
    private static volatile boolean mouseOff;
    // #106 (hall 11.12): Android accelerates the mouse (500..3000 px/s, x3), absolute targets drift; the
    // client's relative mode (type 5, its own cursor hidden) leaves only the box cursor — no mismatch
    private static boolean relative;
    // #106 (owner 11.12, build 27): the plain (absolute) mouse is off by default on TV — the client's
    // relative mode or a phone touchpad drives the box; the "plain mouse" icon (x 105/104) turns it on
    private static volatile boolean absOn;
    private static final int MAX_REL = 10000;  // kMaxRelativeMouseDelta of the client
    private static boolean leftAsOk;
    private static long middleDownAt;

    private AdInput() {
    }

    /** "su" / "adb" when the helper runs, "" otherwise (for the UI). */
    public static String via() {
        return ready ? via : "";
    }

    public static boolean isTv(Context c) {
        if (tv == null) {
            try {
                UiModeManager ui = (UiModeManager) c.getSystemService(Context.UI_MODE_SERVICE);
                tv = c.getPackageManager().hasSystemFeature(PackageManager.FEATURE_LEANBACK)
                        || (ui != null && ui.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION);
            } catch (Throwable t) {
                tv = false;
            }
        }
        return tv;
    }

    /** Real key press through the helper (media keys, HOME). false = not available, caller falls back. */
    public static boolean key(Context c, int code) {
        if (!isTv(c)) return false;
        if (!ready && c instanceof AccessibilityService) watchScreen((AccessibilityService) c);
        ensure(c);
        if (!ready || !keysOk) return false;
        return queue.offer("k " + code);
    }

    /**
     * Keyboard key from the remote (#106): real key events through the helper — arrows/OK work in WebView
     * (Lampa) on Android 11 too, letters and Backspace type into fields. code = Android key code (0 = none),
     * meta = KeyEvent meta state, text = characters to type (seq / legacy chr) or null. Key down/press →
     * one full press; key up is swallowed. false = not available (A11Y mode, no helper, volume/power,
     * non-ASCII text) — the caller keeps the upstream path.
     */
    public static boolean keyEvent(Context c, int code, int meta, boolean down, boolean press, String text) {
        if (!isTv(c)) return false;
        boolean typed = text != null && !text.isEmpty();
        // own keyboard (AdIme) is current and a text field is focused: any text, Cyrillic too
        if (typed && AdIme.connected()) return (!down && !press) || AdIme.commit(text);
        if (mode(c) == MODE_A11Y) return imeKey(code, meta, down || press);
        if (code == 41 && (meta & 0x1000) != 0 && (meta & 0x02) != 0) {  // Ctrl+Alt+M: mouse off / on
            if (down || press) setMouse(mouseOff);
            return true;
        }
        if (code == 24 || code == 25 || code == 164 || code == 26) return false;  // volume, mute, power: upstream
        boolean hasText = text != null && !text.isEmpty();
        if (hasText && !ascii(text)) return false;
        if (!hasText && code <= 0) return false;
        if (!ready && c instanceof AccessibilityService) watchScreen((AccessibilityService) c);
        ensure(c);
        if (!ready || !keysOk) return !hasText && imeKey(code, meta, down || press);
        if (!down && !press) return true;  // up: the press was already sent whole
        if (hasText) return queue.offer("t " + hexOf(text));
        if (isModifier(code)) return true;  // Shift/Ctrl/Alt/Meta alone: carried as meta of the next key
        return queue.offer("k " + code + " " + meta);
    }

    /** Key into the focused field through the own keyboard when there is no helper. false = not ours. */
    private static boolean imeKey(int code, int meta, boolean pressed) {
        if (code <= 0 || isModifier(code) || code == 24 || code == 25 || code == 164 || code == 26) return false;
        if (!AdIme.connected()) return false;
        return !pressed || AdIme.key(code, meta);
    }

    /** Virtual mouse on/off (remote's "Мышь" toggle or Ctrl+Alt+M). Off = upstream touch path. */
    static void setMouse(boolean on) {
        if (on == !mouseOff) return;
        mouseOff = !on;
        if (mouseOff) {
            queue.offer("b 0");
        } else {
            queue.offer("h");  // re-park: the position is unknown after the touch path
            lastX = lastY = -1;
        }
        Log.d(TAG, "virtual mouse " + (mouseOff ? "off" : "on"));
    }

    static boolean ascii(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < 0x20 || ch > 0x7e) return false;
        }
        return true;
    }

    static boolean isModifier(int code) {
        return (code >= 57 && code <= 60) || (code >= 113 && code <= 118);  // ALT_*, SHIFT_*, CTRL_*, META_*
    }

    static String hexOf(String s) {
        StringBuilder b = new StringBuilder();
        for (byte v : s.getBytes(java.nio.charset.StandardCharsets.UTF_8)) b.append(String.format("%02x", v & 0xff));
        return b.toString();
    }

    /**
     * Remote mouse event (mask/x/y as in InputService.onMouseInput). true = handled by the virtual mouse;
     * false = not available or not ours — the caller keeps the upstream path.
     */
    public static boolean onMouse(AccessibilityService s, int mask, int x, int y, int scale) {
        if (!isTv(s)) return false;
        if ((mask & 7) == 2 && (mask >> 3) == 16) {  // #106: "forward" button up = command from the remote:
            if (x == MOUSE_OFF || x == MOUSE_ON) {     // x 100/101 = "Мышь" toggle, x 0..3 = input method
                setMouse(x == MOUSE_ON);
            } else if (x == ABS_OFF || x == ABS_ON) {  // x 104/105 = "plain mouse" icon
                absOn = x == ABS_ON;
                if (absOn) {
                    queue.offer("h");  // the tracked position is unknown: re-park
                    lastX = lastY = -1;
                } else {
                    queue.offer("b 0");
                }
            } else if (x == KBD_OFF || x == KBD_ON) {  // x 102/103 = "Клавиатура" toggle
                setKeyboard(s, x == KBD_ON);
            } else {
                setMode(s, x);
            }
            return true;
        }
        if (mode(s) == MODE_A11Y || mouseOff) return false;
        if (!ready) watchScreen(s);
        ensure(s);
        if (!ready || !mouseOk) return false;
        int type = mask & 7;
        int buttons = mask >> 3;
        switch (type) {
            case 5: {  // client's "Relative mouse mode": its cursor is hidden, deltas move ours like a real mouse
                relative = true;
                int dx = Math.max(-MAX_REL, Math.min(MAX_REL, x)), dy = Math.max(-MAX_REL, Math.min(MAX_REL, y));
                if (dx != 0 || dy != 0) queue.offer("m " + dx + " " + dy);
                return true;
            }
            case 0: {  // move (with or without buttons held): absolute target, the helper tracks the cursor
                if (relative) {  // back from the relative mode: the tracked position is unknown
                    relative = false;
                    if (absOn) queue.offer("h");
                    lastX = lastY = -1;
                }
                if (!absOn) return true;  // plain mouse off: own cursor of the client does not drive the box
                int px = Math.max(0, x) * scale, py = Math.max(0, y) * scale;
                if (!sizeSent) {
                    android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
                    ((android.view.WindowManager) s.getSystemService(Context.WINDOW_SERVICE))
                            .getDefaultDisplay().getRealMetrics(dm);
                    queue.offer("s " + dm.widthPixels + " " + dm.heightPixels);
                    sizeSent = true;
                }
                if (px != lastX || py != lastY) queue.offer("a " + px + " " + py);
                lastX = px;
                lastY = py;
                return true;
            }
            case 1:  // button down
                // plain mouse off: the left click of the client's own cursor is not ours (right = Back and
                // middle = Home/Recents of the remote stay)
                if (!relative && !absOn && buttons == 1) return true;
                if (buttons == 1) {
                    // Google TV launcher and similar ignore mouse clicks but follow the hover focus: click = OK
                    leftAsOk = isLauncher(s);
                    if (!leftAsOk) queue.offer("b 1");
                    return true;
                }
                if (buttons == 2) return true;  // right: acts on release
                if (buttons == 4) {
                    middleDownAt = SystemClock.uptimeMillis();
                    return true;
                }
                return false;
            case 2:  // button up
                if (!relative && !absOn && buttons == 1) {  // release a press that may have started before
                    if (leftAsOk) leftAsOk = false; else queue.offer("b 0");
                    return true;
                }
                if (buttons == 1) {
                    queue.offer(leftAsOk ? "k 23" : "b 0");
                    leftAsOk = false;
                    return true;
                }
                if (buttons == 2) {
                    queue.offer("k 4");  // right click = Back, like an air mouse
                    return true;
                }
                if (buttons == 4) {  // remote: Home (tap) / Recents (hold) — Google TV: recents = double HOME
                    if (SystemClock.uptimeMillis() - middleDownAt >= RECENTS_HOLD_MS) {
                        queue.offer("r");
                    } else if (!home(s)) {
                        queue.offer("k 3");
                    }
                    return true;
                }
                return false;
            case 3:  // wheel: y < 0 = down
                if (y != 0) queue.offer("w " + (y < 0 ? -1 : 1));
                return true;
            default:
                return false;
        }
    }

    private static final String TV_HOME_PKG = "ru.adtomsk.tvhome";  // our "Android TV Home" (opens tvlauncher)
    private static final String TV_LAUNCHER_PKG = "com.google.android.tvlauncher";
    private static final String DUNE_SHELL_PKG = "com.dunehd.app";

    /**
     * #104 "Home" on TV: 1) our Android TV Home app if installed (the same target as Button Remapper in the
     * bedroom); 2) if the system default home is the Dune shell (the Dune firmware keeps it default even
     * when Android TV is chosen) — Android TV launcher; 3) otherwise false: the caller keeps the HOME key /
     * GLOBAL_ACTION_HOME (other boxes unchanged).
     */
    public static boolean home(Context c) {
        if (!isTv(c)) return false;
        try {
            PackageManager pm = c.getPackageManager();
            Intent i = pm.getLeanbackLaunchIntentForPackage(TV_HOME_PKG);
            if (i == null) {
                ResolveInfo ri = pm.resolveActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                        PackageManager.MATCH_DEFAULT_ONLY);
                String def = ri != null && ri.activityInfo != null ? ri.activityInfo.packageName : "";
                if (!DUNE_SHELL_PKG.equals(def)) return false;
                i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(TV_LAUNCHER_PKG);
                if (pm.resolveActivity(i, 0) == null) return false;
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            c.startActivity(i);
            return true;
        } catch (Throwable t) {
            Log.d(TAG, "home: " + t);
            return false;
        }
    }

    /**
     * "Recents" without the helper (upstream: GLOBAL_ACTION_RECENTS, which Google TV ignores). On TV:
     * double HOME — accessibility GLOBAL_ACTION_HOME is a real HOME key press, and Google TV opens its
     * recents screen on HOME pressed twice. Caution: focus there may land on "Close all".
     * false = not a TV, the caller keeps the upstream action.
     */
    public static boolean recents(AccessibilityService s) {
        if (!isTv(s)) return false;
        if (ready && keysOk && queue.offer("r")) return true;
        s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME);
        SystemClock.sleep(DOUBLE_HOME_GAP_MS);
        s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME);
        return true;
    }

    /** Called when the session ends (no peers): the helper and the virtual mouse go away. */
    // ---- input method (#106): chosen in the remote's list, kept in the app's preferences ----

    public static final int MODE_AUTO = 0, MODE_SU = 1, MODE_ADB = 2, MODE_A11Y = 3;
    static final int MOUSE_OFF = 100, MOUSE_ON = 101, KBD_OFF = 102, KBD_ON = 103, ABS_OFF = 104, ABS_ON = 105;
    private static final String PREFS = "rustdeskad_input", PREF_MODE = "mode";
    private static volatile int mode = -1;

    static int mode(Context c) {
        if (mode < 0) {
            try {
                mode = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(PREF_MODE, MODE_AUTO);
            } catch (Throwable t) {
                mode = MODE_AUTO;
            }
        }
        return mode;
    }

    static void setMode(Context c, int m) {
        if (m < MODE_AUTO || m > MODE_A11Y || m == mode(c)) return;
        mode = m;
        try {
            c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(PREF_MODE, m).apply();
        } catch (Throwable ignored) {
        }
        Log.d(TAG, "input method: " + m);
        stopHelper();  // the next input starts the helper the new way (or not at all for accessibility)
        lastFail = 0;
    }

    private static boolean hasSu() {
        for (String p : SU_PATHS) {
            if (new File(p).exists()) return true;
        }
        return false;
    }

    /**
     * For the remote's list (Rust puts it into platform_additions "rdad_input" at connect): available methods,
     * the recommended one, the chosen one, how the helper runs now. "" on non-TV devices (no list).
     */
    public static String describe(Context c) {
        try {
            if (!isTv(c)) return "";
            boolean su = hasSu();
            boolean adb = Settings.Global.getInt(c.getContentResolver(), Settings.Global.ADB_ENABLED, 0) == 1
                    || canToggleAdb(c);  // off between sessions, turned on for the session
            StringBuilder avail = new StringBuilder("0");
            if (su) avail.append(",1");
            if (adb) avail.append(",2");
            avail.append(",3");
            int rec = su ? MODE_SU : adb ? MODE_ADB : MODE_A11Y;
            return "{\"v\":1,\"avail\":[" + avail + "],\"rec\":" + rec + ",\"mode\":" + mode(c)
                    + ",\"via\":\"" + via() + "\",\"mouse\":" + (mouseOff ? 0 : 1)
                    + ",\"kbd\":" + (imeIsDefault(c) ? 1 : 0) + ",\"kbdOk\":" + (canToggleAdb(c) || su ? 1 : 0)
                    + ",\"t\":" + SystemClock.uptimeMillis() + "}";  // per connection: the remote's toggles reset
        } catch (Throwable t) {
            return "";
        }
    }

    /** Session over: helper, virtual mouse, debugging and the own keyboard go back. */
    public static void stop() {
        kbdWanted = false;
        absOn = false;
        relative = false;
        final Context c = appCtx;
        if (c != null) {
            Thread t = new Thread(() -> restoreIme(c), "RustDeskAD-ime-restore");
            t.setDaemon(true);
            t.start();
        }
        stopHelper();  // the helper also puts the previous keyboard back when it ends
    }

    private static void stopHelper() {
        synchronized (AdInput.class) {
            ready = false;
            queue.clear();
            queue.offer("q");
            closeQuietly();
            lastX = lastY = -1;
        }
        final Context c = appCtx;
        if (c != null) {
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep(300);  // let the helper read "q" and clean up its virtual mouse
                } catch (InterruptedException ignored) {
                }
                restoreAdb(c);
            }, "RustDeskAD-adb-off");
            t.setDaemon(true);
            t.start();
        }
    }

    // ---- start ----

    private static void ensure(Context c) {
        if (mode(c) == MODE_A11Y) return;
        if (ready || starting) return;
        if (lastFail != 0 && SystemClock.uptimeMillis() - lastFail < RETRY_MS) return;
        synchronized (AdInput.class) {
            if (ready || starting) return;
            starting = true;
        }
        final Context app = c.getApplicationContext();
        appCtx = app;
        Thread t = new Thread(() -> {
            boolean ok = false;
            try {
                int m = mode(app);
                ok = (m != MODE_ADB && startSu(app)) || (m != MODE_SU && startAdb(app));
            } catch (Throwable e) {
                Log.d(TAG, "helper start failed: " + e);
            }
            if (!ok) {
                lastFail = SystemClock.uptimeMillis();
                closeQuietly();
            }
            starting = false;
        }, "RustDeskAD-helper-start");
        t.setDaemon(true);
        t.start();
    }

    private static String helperCommand(Context c) {
        return "CLASSPATH=" + c.getApplicationInfo().sourceDir
                + " exec app_process /system/bin com.carriez.flutter_hbb.AdHelper";
    }

    private static boolean startSu(Context c) throws IOException {
        String su = null;
        for (String p : SU_PATHS) {
            if (new File(p).exists()) {
                su = p;
                break;
            }
        }
        if (su == null) return false;
        Process p = new ProcessBuilder(su).redirectErrorStream(true).start();
        OutputStream out = p.getOutputStream();
        out.write((helperCommand(c) + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        // Magisk may ask on the screen the first time — wait up to a minute for the answer
        String hello = firstLine(p.getInputStream(), 60_000);
        if (!accept(hello, "su")) {
            p.destroy();
            return false;
        }
        suProcess = p;
        suOut = out;
        startWriter();
        return true;
    }

    // ---- debugging on demand (#106, owner 11.12: "adb off" between sessions) ----
    // With WRITE_SECURE_SETTINGS (granted once by box_provision.py, kept across reboots) the app turns
    // debugging on for the session only and back off in stop(). A helper started through adbd cannot
    // outlive it: init kills adbd's whole process group when debugging is turned off (checked 11.12).
    private static final String PREF_RESTORE = "adb_restore";  // bit 1: adb_enabled, bit 2: adb_wifi_enabled
    private static volatile Context appCtx;

    static boolean canToggleAdb(Context c) {
        return c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED;
    }

    private static void markRestore(Context c, int bit) {
        android.content.SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        p.edit().putInt(PREF_RESTORE, p.getInt(PREF_RESTORE, 0) | bit).commit();
    }

    /** Turn off what this app turned on (end of session, or left over after a crash). */
    static void restoreAdb(Context c) {
        try {
            android.content.SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            int r = p.getInt(PREF_RESTORE, 0);
            if (r == 0 || !canToggleAdb(c)) return;
            if ((r & 2) != 0) Settings.Global.putInt(c.getContentResolver(), "adb_wifi_enabled", 0);
            if ((r & 1) != 0) Settings.Global.putInt(c.getContentResolver(), Settings.Global.ADB_ENABLED, 0);
            p.edit().remove(PREF_RESTORE).commit();
            Log.d(TAG, "debugging turned back off: " + r);
        } catch (Throwable t) {
            Log.d(TAG, "restore adb: " + t);
        }
    }

    // ---- own keyboard (#106, owner 11.12: "клавиатуру сразу"): the remote's "Клавиатура" toggle makes AdIme
    // the current keyboard for the session; the previous one is kept in prefs and comes back at the end of
    // the session or at the next app start (AdCrash). Needs WRITE_SECURE_SETTINGS or su ("ime set").
    private static final String PREF_IME_PREV = "ime_prev";
    private static final Pattern IME_ID = Pattern.compile("[A-Za-z0-9._]+/[A-Za-z0-9._$]+");

    static String imeId(Context c) {
        return new android.content.ComponentName(c, AdIme.class).flattenToShortString();
    }

    static boolean imeIsDefault(Context c) {
        try {
            return imeId(c).equals(Settings.Secure.getString(c.getContentResolver(),
                    Settings.Secure.DEFAULT_INPUT_METHOD));
        } catch (Throwable t) {
            return false;
        }
    }

    static void setKeyboard(Context c, final boolean on) {
        final Context app = c.getApplicationContext();
        appCtx = app;
        Thread t = new Thread(() -> {
            if (on) {
                imeOn(app);
            } else {
                restoreIme(app);
            }
        }, "RustDeskAD-ime");
        t.setDaemon(true);
        t.start();
    }

    /** The remote's toggle is on for this session (AdIme gives the keyboard back when it is not). */
    static volatile boolean kbdWanted;

    static String imePrev(Context c) {
        try {
            String prev = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_IME_PREV, null);
            return prev != null && IME_ID.matcher(prev).matches() ? prev : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Own keyboard on. Android 14 (targetSdk 34+) forbids apps to read enabled_input_methods even with
     * WRITE_SECURE_SETTINGS (hall 11.12: SecurityException), so the helper (shell/root) runs "ime enable/set"
     * and puts the previous keyboard back itself when it ends; su and the settings are fallbacks.
     */
    private static void imeOn(Context c) {
        try {
            String id = imeId(c);
            String cur = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
            android.content.SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            if (cur != null && !cur.isEmpty() && !cur.equals(id) && !p.contains(PREF_IME_PREV)) {
                p.edit().putString(PREF_IME_PREV, cur).commit();
            }
            String prev = imePrev(c);
            kbdWanted = true;
            if (mode(c) != MODE_A11Y) {
                ensure(c);
                for (int i = 0; i < 40 && !ready; i++) Thread.sleep(250);
            }
            if (ready && keysOk) {
                queue.offer("i " + id + (prev != null ? " " + prev : ""));
            } else if (!suIme(id, true) && canToggleAdb(c)) {
                String en = Settings.Secure.getString(c.getContentResolver(), Settings.Secure.ENABLED_INPUT_METHODS);
                if (!imeListed(en, id)) {
                    Settings.Secure.putString(c.getContentResolver(), Settings.Secure.ENABLED_INPUT_METHODS,
                            en == null || en.isEmpty() ? id : en + ":" + id);
                }
                Settings.Secure.putString(c.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD, id);
            }
            Log.d(TAG, "keyboard on via " + (ready ? via : "settings/su"));
        } catch (Throwable t) {
            Log.d(TAG, "keyboard on: " + t);
        }
    }

    static boolean imeListed(String enabled, String id) {
        if (enabled == null) return false;
        for (String e : enabled.split(":")) {
            int semi = e.indexOf(';');
            if ((semi < 0 ? e : e.substring(0, semi)).equals(id)) return true;
        }
        return false;
    }

    /** The keyboard that was current before ours comes back (end of session, toggle off, app start). */
    static void restoreIme(Context c) {
        kbdWanted = false;
        try {
            android.content.SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String prev = imePrev(c);
            if (prev == null) {
                p.edit().remove(PREF_IME_PREV).commit();
                return;
            }
            if (imeIsDefault(c)) {
                boolean done = AdIme.switchBack(prev);  // the current IME may switch itself, no rights needed
                if (!done && ready && keysOk) done = queue.offer("i " + prev);
                if (!done) done = suIme(prev, false);
                if (!done && canToggleAdb(c)) {
                    Settings.Secure.putString(c.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD, prev);
                    done = true;
                }
                if (!done) return;  // keep the mark: AdIme gives the keyboard back at its next input
            }
            p.edit().remove(PREF_IME_PREV).commit();
            Log.d(TAG, "keyboard restored: " + prev);
        } catch (Throwable t) {
            Log.d(TAG, "keyboard restore: " + t);
        }
    }

    /** "ime enable/set" as root (boxes without WRITE_SECURE_SETTINGS). Ids are checked, no shell input. */
    private static boolean suIme(String id, boolean enable) throws IOException, InterruptedException {
        if (!IME_ID.matcher(id).matches()) return false;
        String su = null;
        for (String p : SU_PATHS) {
            if (new File(p).exists()) {
                su = p;
                break;
            }
        }
        if (su == null) return false;
        String cmd = (enable ? "ime enable " + id + " && " : "") + "ime set " + id;
        Process pr = new ProcessBuilder(su, "-c", cmd).redirectErrorStream(true).start();
        if (!pr.waitFor(20, TimeUnit.SECONDS)) {
            pr.destroy();
            return false;
        }
        return pr.exitValue() == 0;
    }

    /** Wireless debugging on (Android 11+, Wi-Fi; first time on a network the TV asks to allow it). */
    private static boolean enableWireless(Context c) throws InterruptedException {
        if (Build.VERSION.SDK_INT < 30 || !canToggleAdb(c)) return false;
        if (!wirelessOn(c)) {
            markRestore(c, 2);
            Settings.Global.putInt(c.getContentResolver(), "adb_wifi_enabled", 1);
        }
        // the setting reads 0 for a few seconds until adbd starts the TLS server (140.200: ~5 s)
        for (int i = 0; i < 30 && !wirelessOn(c); i++) Thread.sleep(500);
        return wirelessOn(c);
    }

    private static boolean startAdb(Context c) throws IOException {
        appCtx = c;
        if (Settings.Global.getInt(c.getContentResolver(), Settings.Global.ADB_ENABLED, 0) != 1) {
            if (!canToggleAdb(c)) return false;
            markRestore(c, 1);
            Settings.Global.putInt(c.getContentResolver(), Settings.Global.ADB_ENABLED, 1);
            try {
                Thread.sleep(1500);  // adbd starting
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
        }
        KeyPair key = adbKey(c);
        String name = adbName();
        AdAdb a = null;
        IOException err = null;
        try {
            // "Allow debugging?" is shown on the TV the first time — wait up to a minute for the answer
            a = AdAdb.connect("127.0.0.1", adbPort(), key, name, 1500, 60_000);
        } catch (IOException e) {
            err = e;
        }
        boolean wireless;
        try {
            wireless = a == null && (wirelessOn(c) || enableWireless(c));
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
        if (wireless) {
            SSLContext tls = AdTls.context(key);
            for (int port : tlsPorts(c)) {
                try {
                    a = AdAdb.connect("127.0.0.1", port, key, name, 1500, 5_000, tls);
                    break;
                } catch (IOException e) {
                    err = e;  // not paired yet (TLS refused) or a stale port
                }
            }
        }
        if (a == null) throw err != null ? err : new IOException("no adb port");
        AdAdb.Stream st;
        try {
            st = a.open("exec:" + helperCommand(c));
        } catch (IOException e) {
            a.close();
            throw e;
        }
        String hello = firstLine(st.input(), 15_000);
        if (!accept(hello, "adb")) {
            st.close();
            return false;
        }
        adb = a;
        adbStream = st;
        startWriter();
        return true;
    }

    private static boolean accept(String hello, String how) {
        if (hello == null || !hello.startsWith("RDAD-HELPER 1")) {
            Log.d(TAG, "helper via " + how + " did not start: " + hello);
            return false;
        }
        mouseOk = hello.contains("uhid=1");
        keysOk = hello.contains("keys=1");
        via = how;
        lastX = lastY = -1;
        sizeSent = false;
        ready = true;
        Log.d(TAG, "helper via " + how + ": " + hello);
        return true;
    }

    private static int adbPort() {
        for (String name : new String[]{"service.adb.tcp.port", "persist.adb.tcp.port"}) {
            int p = prop(name);
            if (p > 0) return p;
        }
        return 5555;
    }

    private static String adbName() {
        return "RustDeskAD@" + Build.MODEL.replace(' ', '_');
    }

    // ---- wireless debugging (Android 11+) ----

    private static final Pattern CODE = Pattern.compile("\\d{6}");
    private static final Pattern HOST_PORT = Pattern.compile("(\\d{1,3}(?:\\.\\d{1,3}){3}|\\[[0-9a-fA-F:]+\\]):(\\d{2,5})");
    private static final long WATCH_MS = 20_000;
    private static volatile long watchUntil;
    private static volatile boolean watching, pairing;
    private static volatile int seenTlsPort;
    private static volatile int triedCodeHash;

    private static boolean wirelessOn(Context c) {
        return Build.VERSION.SDK_INT >= 30
                && Settings.Global.getInt(c.getContentResolver(), "adb_wifi_enabled", 0) == 1;
    }

    /**
     * While the helper is not running and the remote user is acting, look at the screen once a second
     * (for WATCH_MS after the last input) for the wireless debugging screens of Settings.
     */
    private static void watchScreen(final AccessibilityService s) {
        if (Build.VERSION.SDK_INT < 30) return;
        watchUntil = SystemClock.uptimeMillis() + WATCH_MS;
        if (watching) return;
        synchronized (AdInput.class) {
            if (watching) return;
            watching = true;
        }
        Thread t = new Thread(() -> {
            try {
                while (!ready && SystemClock.uptimeMillis() < watchUntil) {
                    scanScreen(s);
                    Thread.sleep(1000);
                }
            } catch (Throwable e) {
                Log.d(TAG, "screen watch: " + e);
            }
            watching = false;
        }, "RustDeskAD-adb-watch");
        t.setDaemon(true);
        t.start();
    }

    private static void scanScreen(AccessibilityService s) {
        if (!wirelessOn(s)) return;
        AccessibilityNodeInfo root = s.getRootInActiveWindow();
        if (root == null) return;
        CharSequence pkg = root.getPackageName();
        if (pkg == null || !pkg.toString().toLowerCase(Locale.ROOT).contains("settings")) return;
        List<String> texts = new ArrayList<>();
        collect(root, texts, 0);
        String code = null, host = null;
        int port = 0;
        for (String t : texts) {
            if (code == null && CODE.matcher(t).matches()) code = t;
            Matcher m = HOST_PORT.matcher(t);
            if (host == null && m.find()) {
                host = m.group(1).replace("[", "").replace("]", "");
                port = Integer.parseInt(m.group(2));
            }
        }
        if (host == null || port <= 0 || port > 65535) return;
        if (code == null) {  // the "Wireless debugging" screen: "IP address & Port" = the TLS port
            if (port != seenTlsPort) {
                seenTlsPort = port;
                lastFail = 0;
                ensure(s);
            }
            return;
        }
        if (pairing || code.hashCode() == triedCodeHash) return;
        triedCodeHash = code.hashCode();
        pairing = true;
        final String fCode = code, fHost = host;
        final int fPort = port;
        final Context app = s.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                KeyPair key = adbKey(app);
                try {
                    AdPair.pair("127.0.0.1", fPort, fCode, key, adbName(), 10_000);
                } catch (java.net.ConnectException e) {
                    AdPair.pair(fHost, fPort, fCode, key, adbName(), 10_000);
                }
                Log.d(TAG, "wireless debugging: paired");
                lastFail = 0;
                watchUntil = SystemClock.uptimeMillis() + WATCH_MS;  // next: the TLS port on the screen
            } catch (Throwable e) {
                Log.d(TAG, "wireless debugging: pairing failed: " + e);
            }
            pairing = false;
        }, "RustDeskAD-adb-pair");
        t.setDaemon(true);
        t.start();
    }

    private static void collect(AccessibilityNodeInfo n, List<String> out, int depth) {
        if (n == null || depth > 40 || out.size() > 400) return;
        CharSequence t = n.getText();
        if (t != null && t.length() > 0 && t.length() < 200) out.add(t.toString().trim());
        for (int i = 0; i < n.getChildCount(); i++) collect(n.getChild(i), out, depth + 1);
    }

    /** Candidate TLS ports: system property, the port seen on the screen, then mDNS for this device. */
    private static List<Integer> tlsPorts(Context c) {
        LinkedHashSet<Integer> ports = new LinkedHashSet<>();
        int p = prop("service.adb.tls.port");
        if (p > 0) ports.add(p);
        if (seenTlsPort > 0) ports.add(seenTlsPort);
        ports.addAll(mdnsPorts(c, 3_000));
        return new ArrayList<>(ports);
    }

    private static List<Integer> mdnsPorts(Context c, long waitMs) {
        final List<Integer> res = new ArrayList<>();
        final NsdManager nsd = (NsdManager) c.getSystemService(Context.NSD_SERVICE);
        if (nsd == null) return res;
        final LinkedBlockingQueue<NsdServiceInfo> found = new LinkedBlockingQueue<>();
        NsdManager.DiscoveryListener l = new NsdManager.DiscoveryListener() {
            @Override
            public void onStartDiscoveryFailed(String t, int e) {
            }

            @Override
            public void onStopDiscoveryFailed(String t, int e) {
            }

            @Override
            public void onDiscoveryStarted(String t) {
            }

            @Override
            public void onDiscoveryStopped(String t) {
            }

            @Override
            public void onServiceFound(NsdServiceInfo i) {
                found.offer(i);
            }

            @Override
            public void onServiceLost(NsdServiceInfo i) {
            }
        };
        try {
            nsd.discoverServices("_adb-tls-connect._tcp", NsdManager.PROTOCOL_DNS_SD, l);
            long end = SystemClock.uptimeMillis() + waitMs;
            List<NsdServiceInfo> infos = new ArrayList<>();
            NsdServiceInfo i;
            while ((i = found.poll(Math.max(1, end - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS)) != null) {
                infos.add(i);
            }
            for (NsdServiceInfo info : infos) {
                final LinkedBlockingQueue<NsdServiceInfo> resolved = new LinkedBlockingQueue<>();
                nsd.resolveService(info, new NsdManager.ResolveListener() {
                    @Override
                    public void onResolveFailed(NsdServiceInfo x, int e) {
                        resolved.offer(x);
                    }

                    @Override
                    public void onServiceResolved(NsdServiceInfo x) {
                        resolved.offer(x);
                    }
                });
                NsdServiceInfo r = resolved.poll(2, TimeUnit.SECONDS);
                if (r != null && r.getPort() > 0 && isLocal(r.getHost())) res.add(r.getPort());
            }
        } catch (Throwable e) {
            Log.d(TAG, "mdns: " + e);
        } finally {
            try {
                nsd.stopServiceDiscovery(l);
            } catch (Throwable ignored) {
            }
        }
        return res;
    }

    private static boolean isLocal(InetAddress a) {
        if (a == null) return false;
        try {
            return a.isLoopbackAddress() || NetworkInterface.getByInetAddress(a) != null;
        } catch (Throwable e) {
            return false;
        }
    }

    private static int prop(String name) {
        try {
            String v = (String) Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class).invoke(null, name);
            int p = Integer.parseInt(v.trim());
            return p > 0 && p < 65536 ? p : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** The app's own adb key (RSA 2048), kept in its private files. */
    private static KeyPair adbKey(Context c) throws IOException {
        File priv = new File(c.getFilesDir(), "ad_adb_key"), pub = new File(c.getFilesDir(), "ad_adb_key.pub");
        try {
            KeyFactory kf = KeyFactory.getInstance("RSA");
            if (priv.isFile() && pub.isFile()) {
                return new KeyPair(kf.generatePublic(new X509EncodedKeySpec(readAll(pub))),
                        kf.generatePrivate(new PKCS8EncodedKeySpec(readAll(priv))));
            }
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            KeyPair kp = g.generateKeyPair();
            writeAll(priv, kp.getPrivate().getEncoded());
            writeAll(pub, kp.getPublic().getEncoded());
            return kp;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    // ---- writer ----

    private static void startWriter() {
        Thread t = new Thread(() -> {
            try {
                while (ready) {
                    String cmd = queue.poll(1, TimeUnit.SECONDS);
                    if (cmd == null) {
                        if (adbStream != null && adbStream.isClosed()) break;
                        if (suProcess != null && !isAlive(suProcess)) break;
                        continue;
                    }
                    byte[] line = (cmd + "\n").getBytes(StandardCharsets.UTF_8);
                    if (adbStream != null) {
                        adbStream.write(line);
                    } else if (suOut != null) {
                        suOut.write(line);
                        suOut.flush();
                    }
                    if ("q".equals(cmd)) break;
                }
            } catch (Throwable e) {
                Log.d(TAG, "helper connection lost: " + e);
            }
            ready = false;
            closeQuietly();
        }, "RustDeskAD-helper-writer");
        t.setDaemon(true);
        t.start();
    }

    private static boolean isAlive(Process p) {
        try {
            p.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    private static synchronized void closeQuietly() {
        try {
            if (adbStream != null) adbStream.close();
        } catch (Throwable ignored) {
        }
        try {
            if (adb != null) adb.close();
        } catch (Throwable ignored) {
        }
        try {
            if (suOut != null) suOut.close();
        } catch (Throwable ignored) {
        }
        try {
            if (suProcess != null) suProcess.destroy();
        } catch (Throwable ignored) {
        }
        adbStream = null;
        adb = null;
        suOut = null;
        suProcess = null;
    }

    // ---- helpers ----

    private static boolean isLauncher(AccessibilityService s) {
        try {
            if (homePackage == null) {
                Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
                ResolveInfo ri = s.getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
                homePackage = ri != null && ri.activityInfo != null ? ri.activityInfo.packageName : "";
            }
            AccessibilityNodeInfo root = s.getRootInActiveWindow();
            CharSequence pkg = root != null ? root.getPackageName() : null;
            return pkg != null && (pkg.toString().equals(homePackage) || pkg.toString().contains("launcher"));
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Waits for the helper's hello line; null on timeout/EOF. The reader keeps draining the helper's output
     * afterwards (error lines go to logcat), so a full pipe can never block the helper.
     */
    private static String firstLine(InputStream in, long timeoutMs) {
        final String[] res = new String[1];
        final java.util.concurrent.CountDownLatch got = new java.util.concurrent.CountDownLatch(1);
        Thread t = new Thread(() -> {
            try {
                BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                String line;
                while ((line = r.readLine()) != null) {
                    if (res[0] == null && line.startsWith("RDAD-HELPER")) {
                        res[0] = line;
                        got.countDown();
                    } else {
                        Log.d(TAG, "helper: " + line);
                    }
                }
            } catch (IOException ignored) {
            }
            got.countDown();
        }, "RustDeskAD-helper-output");
        t.setDaemon(true);
        t.start();
        try {
            got.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
        }
        return res[0];
    }

    private static byte[] readAll(File f) throws IOException {
        try (InputStream in = new java.io.FileInputStream(f)) {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        }
    }

    private static void writeAll(File f, byte[] d) throws IOException {
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(d);
        }
    }
}
