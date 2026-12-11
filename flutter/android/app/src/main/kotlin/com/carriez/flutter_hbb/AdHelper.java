package com.carriez.flutter_hbb;

import java.io.BufferedReader;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * RustDeskAD (#106): input helper that runs with shell (adb) or root (su) rights:
 *
 *   CLASSPATH=&lt;apk&gt; app_process /system/bin com.carriez.flutter_hbb.AdHelper
 *
 * It is started by the app (AdInput) and lives exactly as long as its stdin: the app keeps the adb/su
 * stream open for the session; EOF (session ended, app killed, adb closed) removes the virtual mouse
 * and ends the process. Commands, one per line:
 *   a X Y     move the virtual (UHID) mouse cursor to screen pixel X,Y (tracked position, paced, no drift)
 *   s W H     screen size in pixels (for the tracked position)
 *   h         re-park the cursor before the next "a" (position unknown)
 *   m DX DY   relative move of the virtual (UHID) mouse
 *   b MASK    mouse buttons held: 1 left, 2 right, 4 middle
 *   w V       wheel, V = +1 up / -1 down
 *   k CODE    key press (down + up) of an Android key code, e.g. 3 HOME, 4 BACK, 23 DPAD_CENTER, 85 PLAY_PAUSE
 *   r         recents (double HOME: Google TV opens recents on it, KEYCODE_APP_SWITCH does nothing)
 *   i ID [P]  keyboard: "ime enable/set ID"; P (previous keyboard) is set back when the helper ends
 *   q         quit
 * The first output line reports the capabilities: "RDAD-HELPER 1 uhid=1 keys=1".
 * Never throws to the caller: a failing capability is reported as 0 and its commands are ignored.
 */
public final class AdHelper {
    // linux/uhid.h
    private static final int UHID_DESTROY = 1;
    private static final int UHID_CREATE2 = 11;
    private static final int UHID_INPUT2 = 12;
    private static final int BUS_USB = 3;
    // HID boot-protocol mouse: 3 buttons, relative X/Y/wheel (8 bit each)
    private static final byte[] MOUSE_DESCRIPTOR = hex(
            "05010902A1010901A1000509190129031500250195037501810295017505810305010930093109381581257F750895038106C0C0");

    private static FileOutputStream uhid;
    private static int buttons;

    private static Object inputManager;
    private static Method injectInputEvent;
    private static Constructor<?> keyEventCtor;
    private static Method uptimeMillis;

    public static void main(String[] args) {
        boolean keys = initKeys();
        boolean mouse = initUhid();
        System.out.println("RDAD-HELPER 1 uhid=" + (mouse ? 1 : 0) + " keys=" + (keys ? 1 : 0));
        System.out.flush();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            destroyUhid();
            imeBack();
        }));
        try {
            BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            String line, next = null;
            while ((line = next != null ? next : in.readLine()) != null) {
                next = null;
                String[] p = line.trim().split("\\s+");
                if (p.length == 0 || p[0].isEmpty()) continue;
                try {
                    if (p[0].equals("a")) {
                        // coalesce a burst of absolute moves (1000 Hz mice): only the latest target matters
                        while (in.ready() && (next = in.readLine()) != null && next.startsWith("a ")) {
                            p = next.trim().split("\\s+");
                            next = null;
                        }
                    }
                    switch (p[0]) {
                        case "a": moveTo(Integer.parseInt(p[1]), Integer.parseInt(p[2])); break;
                        case "s": scrW = Integer.parseInt(p[1]); scrH = Integer.parseInt(p[2]); break;
                        case "h": cx = cy = -1; break;
                        case "m": move(Integer.parseInt(p[1]), Integer.parseInt(p[2])); break;
                        case "b": buttons = Integer.parseInt(p[1]) & 7; report(0, 0, 0); break;
                        case "w": report(0, 0, Integer.signum(Integer.parseInt(p[1]))); break;
                        case "k": key(Integer.parseInt(p[1]), p.length > 2 ? Integer.parseInt(p[2]) : 0); break;
                        case "t": text(new String(hex(p[1]), StandardCharsets.UTF_8)); break;
                        case "r": key(3); Thread.sleep(80); key(3); break;
                        case "i": ime(p[1], p.length > 2 ? p[2] : null); break;
                        case "q": return;
                        default: break;
                    }
                } catch (Throwable t) {
                    System.out.println("E " + p[0] + " " + t);
                    System.out.flush();
                }
            }
        } catch (IOException e) {
            // stdin closed: the app's session is over
        } finally {
            destroyUhid();
            imeBack();
        }
    }

    // ---- keyboard (#106): "i ID [PREV]" — enable and select the IME ID; PREV comes back when the helper ends.
    // "i PREV" alone selects PREV (toggle off). Ids are checked and passed as arguments, no shell parsing.
    private static final java.util.regex.Pattern IME_ID = java.util.regex.Pattern.compile("[A-Za-z0-9._]+/[A-Za-z0-9._$]+");
    private static volatile String imeBackTo;

    private static void ime(String id, String prev) throws Exception {
        if (!IME_ID.matcher(id).matches() || (prev != null && !IME_ID.matcher(prev).matches())) return;
        run("ime", "enable", id);
        run("ime", "set", id);
        imeBackTo = prev;
        System.out.println("I " + id);
        System.out.flush();
    }

    private static void imeBack() {
        String prev = imeBackTo;
        imeBackTo = null;
        if (prev == null) return;
        try {
            run("ime", "set", prev);
        } catch (Throwable ignored) {
        }
    }

    private static void run(String... cmd) throws Exception {
        Process pr = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        byte[] sink = new byte[512];
        java.io.InputStream out = pr.getInputStream();
        while (out.read(sink) >= 0) {
            // drain (InputStream.readAllBytes is API 33+, the bedroom box is Android 11)
        }
        if (!pr.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)) pr.destroy();
    }

    // ---- virtual mouse (UHID) ----

    private static boolean initUhid() {
        try {
            uhid = new FileOutputStream("/dev/uhid");
            ByteBuffer b = ByteBuffer.allocate(4 + 128 + 64 + 64 + 2 + 2 + 4 * 4 + MOUSE_DESCRIPTOR.length)
                    .order(ByteOrder.LITTLE_ENDIAN);
            b.putInt(UHID_CREATE2);
            putFixed(b, "RustDeskAD virtual mouse", 128);
            putFixed(b, "", 64);
            putFixed(b, "", 64);
            b.putShort((short) MOUSE_DESCRIPTOR.length);
            b.putShort((short) BUS_USB);
            b.putInt(0x1209);  // vendor (pid.codes test range)
            b.putInt(0x0001);  // product
            b.putInt(1);       // version
            b.putInt(0);       // country
            b.put(MOUSE_DESCRIPTOR);
            uhid.write(b.array());
            return true;
        } catch (Throwable t) {
            uhid = null;
            return false;
        }
    }

    // ---- absolute positioning on a relative mouse (#106, bedroom 11.12: cursors drifted apart) ----
    // Android accelerates a mouse (PointerVelocityControlParameters 500..3000 counts/s, x3) only while reports
    // follow each other closely (VelocityControl resets after STOP_TIME, 3 ms): moves paced PACE_MS apart go
    // 1:1. The helper tracks the cursor itself (clamped to the screen like the system does) and parks it in
    // the top-left corner once, so the position is known exactly.
    private static final long PACE_MS = 5;
    private static int scrW = 1920, scrH = 1080, cx = -1, cy = -1;
    private static long lastMove;

    private static void paced(int dx, int dy) throws Exception {
        long wait = lastMove + PACE_MS - System.currentTimeMillis();
        if (wait > 0) Thread.sleep(wait);
        report(dx, dy, 0);
        lastMove = System.currentTimeMillis();
    }

    private static void moveTo(int tx, int ty) throws Exception {
        if (uhid == null) return;
        tx = Math.max(0, Math.min(scrW - 1, tx));
        ty = Math.max(0, Math.min(scrH - 1, ty));
        if (cx < 0) {  // park: far past the corner, the system clamps at 0,0
            for (int i = Math.max(scrW, scrH) / 127 + 2; i > 0; i--) paced(-127, -127);
            cx = cy = 0;
        }
        while (cx != tx || cy != ty) {
            int sx = Math.max(-127, Math.min(127, tx - cx));
            int sy = Math.max(-127, Math.min(127, ty - cy));
            paced(sx, sy);
            cx += sx;
            cy += sy;
        }
    }

    private static void move(int dx, int dy) throws IOException {
        while (dx != 0 || dy != 0) {
            int sx = Math.max(-127, Math.min(127, dx));
            int sy = Math.max(-127, Math.min(127, dy));
            report(sx, sy, 0);
            dx -= sx;
            dy -= sy;
        }
    }

    private static void report(int dx, int dy, int wheel) throws IOException {
        if (uhid == null) return;
        ByteBuffer b = ByteBuffer.allocate(4 + 2 + 4).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(UHID_INPUT2);
        b.putShort((short) 4);
        b.put((byte) buttons).put((byte) dx).put((byte) dy).put((byte) wheel);
        uhid.write(b.array());
    }

    private static synchronized void destroyUhid() {
        if (uhid == null) return;
        try {
            buttons = 0;
            report(0, 0, 0);
            ByteBuffer b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
            b.putInt(UHID_DESTROY);
            uhid.write(b.array());
            uhid.close();
        } catch (Throwable ignored) {
        }
        uhid = null;
    }

    // ---- key injection (InputManager, needs INJECT_EVENTS: shell/root) ----

    private static boolean initKeys() {
        try {
            Class<?> g;
            try {
                g = Class.forName("android.hardware.input.InputManagerGlobal");  // API 34+
            } catch (ClassNotFoundException e) {
                g = Class.forName("android.hardware.input.InputManager");
            }
            inputManager = g.getMethod("getInstance").invoke(null);
            injectInputEvent = inputManager.getClass()
                    .getMethod("injectInputEvent", Class.forName("android.view.InputEvent"), int.class);
            keyEventCtor = Class.forName("android.view.KeyEvent").getConstructor(long.class, long.class,
                    int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class);
            uptimeMillis = Class.forName("android.os.SystemClock").getMethod("uptimeMillis");
            return true;
        } catch (Throwable t) {
            inputManager = null;
            return false;
        }
    }

    private static void key(int code) throws Exception {
        key(code, 0);
    }

    /** Full press (down + up) — never a lone down: a lost up would make the system auto-repeat the key. */
    private static void key(int code, int meta) throws Exception {
        if (inputManager == null) return;
        long down = (Long) uptimeMillis.invoke(null);
        for (int action = 0; action <= 1; action++) {  // ACTION_DOWN, ACTION_UP
            Object ev = keyEventCtor.newInstance(down, (Long) uptimeMillis.invoke(null), action, code, 0, meta,
                    -1 /* KeyCharacterMap.VIRTUAL_KEYBOARD */, 0, 0, 0x101 /* SOURCE_KEYBOARD */);
            injectInputEvent.invoke(inputManager, ev, 0 /* INJECT_INPUT_EVENT_MODE_ASYNC */);
        }
    }

    /** Text as real key events of the virtual keyboard map (ASCII; other characters have no keys). */
    private static void text(String s) throws Exception {
        if (inputManager == null) return;
        android.view.KeyEvent[] events = android.view.KeyCharacterMap
                .load(-1 /* VIRTUAL_KEYBOARD */).getEvents(s.toCharArray());
        if (events == null) {
            System.out.println("E t nomap");
            System.out.flush();
            return;
        }
        for (android.view.KeyEvent ev : events) {
            injectInputEvent.invoke(inputManager, ev, 0 /* INJECT_INPUT_EVENT_MODE_ASYNC */);
        }
    }

    // ---- helpers ----

    private static void putFixed(ByteBuffer b, String s, int size) {
        byte[] v = s.getBytes(StandardCharsets.UTF_8);
        int n = Math.min(v.length, size - 1);
        b.put(v, 0, n);
        for (int i = n; i < size; i++) b.put((byte) 0);
    }

    private static byte[] hex(String s) {
        byte[] r = new byte[s.length() / 2];
        for (int i = 0; i < r.length; i++) r[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return r;
    }

    private AdHelper() {
    }
}
