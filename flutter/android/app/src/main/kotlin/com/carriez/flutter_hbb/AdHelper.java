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
 *   m DX DY   relative move of the virtual (UHID) mouse
 *   b MASK    mouse buttons held: 1 left, 2 right, 4 middle
 *   w V       wheel, V = +1 up / -1 down
 *   k CODE    key press (down + up) of an Android key code, e.g. 3 HOME, 4 BACK, 23 DPAD_CENTER, 85 PLAY_PAUSE
 *   r         recents (double HOME: Google TV opens recents on it, KEYCODE_APP_SWITCH does nothing)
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
        Runtime.getRuntime().addShutdownHook(new Thread(AdHelper::destroyUhid));
        try {
            BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            String line;
            while ((line = in.readLine()) != null) {
                String[] p = line.trim().split("\\s+");
                if (p.length == 0 || p[0].isEmpty()) continue;
                try {
                    switch (p[0]) {
                        case "m": move(Integer.parseInt(p[1]), Integer.parseInt(p[2])); break;
                        case "b": buttons = Integer.parseInt(p[1]) & 7; report(0, 0, 0); break;
                        case "w": report(0, 0, Integer.signum(Integer.parseInt(p[1]))); break;
                        case "k": key(Integer.parseInt(p[1]), p.length > 2 ? Integer.parseInt(p[2]) : 0); break;
                        case "t": text(new String(hex(p[1]), StandardCharsets.UTF_8)); break;
                        case "r": key(3); Thread.sleep(80); key(3); break;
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
        }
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
