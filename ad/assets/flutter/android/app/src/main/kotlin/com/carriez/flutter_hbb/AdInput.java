package com.carriez.flutter_hbb;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.app.UiModeManager;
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
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * RustDeskAD (#106): "air mouse" and real keys on Android TV through AdHelper (shell/root rights).
 *
 * Start order (in the background, at the first remote mouse/media input of a session):
 *   1. root: if a su binary exists (TOX3 with Magisk) — the first time Magisk asks on the screen;
 *   2. ADB to self: if USB/network debugging is on and adbd listens on TCP (service.adb.tcp.port, 5555) —
 *      the first time Android asks "Allow debugging?" on the screen ("Always allow").
 * If neither works, nothing is shown and nothing changes: input keeps the accessibility path as before.
 * A failed start is retried at most once a minute. The helper ends with the connection (EOF on its stdin).
 */
public final class AdInput {
    private static final String TAG = "RustDeskAD-input";
    private static final long RETRY_MS = 60_000;
    private static final long RECENTS_HOLD_MS = 400;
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
        ensure(c);
        if (!ready || !keysOk) return false;
        return queue.offer("k " + code);
    }

    /**
     * Remote mouse event (mask/x/y as in InputService.onMouseInput). true = handled by the virtual mouse;
     * false = not available or not ours — the caller keeps the upstream path.
     */
    public static boolean onMouse(AccessibilityService s, int mask, int x, int y, int scale) {
        if (!isTv(s)) return false;
        ensure(s);
        if (!ready || !mouseOk) return false;
        int type = mask & 7;
        int buttons = mask >> 3;
        switch (type) {
            case 0: {  // move (with or without buttons held)
                int px = Math.max(0, x) * scale, py = Math.max(0, y) * scale;
                if (lastX >= 0 && (px != lastX || py != lastY)) {
                    queue.offer("m " + (px - lastX) + " " + (py - lastY));
                }
                lastX = px;
                lastY = py;
                return true;
            }
            case 1:  // button down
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
                    queue.offer(SystemClock.uptimeMillis() - middleDownAt >= RECENTS_HOLD_MS ? "r" : "k 3");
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

    /** Called when the session ends (no peers): the helper and the virtual mouse go away. */
    public static void stop() {
        synchronized (AdInput.class) {
            ready = false;
            queue.clear();
            queue.offer("q");
            closeQuietly();
            lastX = lastY = -1;
        }
    }

    // ---- start ----

    private static void ensure(Context c) {
        if (ready || starting) return;
        if (lastFail != 0 && SystemClock.uptimeMillis() - lastFail < RETRY_MS) return;
        synchronized (AdInput.class) {
            if (ready || starting) return;
            starting = true;
        }
        final Context app = c.getApplicationContext();
        Thread t = new Thread(() -> {
            boolean ok = false;
            try {
                ok = startSu(app) || startAdb(app);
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

    private static boolean startAdb(Context c) throws IOException {
        if (Settings.Global.getInt(c.getContentResolver(), Settings.Global.ADB_ENABLED, 0) != 1) return false;
        int port = adbPort();
        KeyPair key = adbKey(c);
        // "Allow debugging?" is shown on the TV the first time — wait up to a minute for the answer
        AdAdb a = AdAdb.connect("127.0.0.1", port, key, "RustDeskAD@" + Build.MODEL, 1500, 60_000);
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
        ready = true;
        Log.d(TAG, "helper via " + how + ": " + hello);
        return true;
    }

    private static int adbPort() {
        for (String prop : new String[]{"service.adb.tcp.port", "persist.adb.tcp.port"}) {
            try {
                String v = (String) Class.forName("android.os.SystemProperties")
                        .getMethod("get", String.class).invoke(null, prop);
                int p = Integer.parseInt(v.trim());
                if (p > 0 && p < 65536) return p;
            } catch (Throwable ignored) {
            }
        }
        return 5555;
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
