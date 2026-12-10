package com.carriez.flutter_hbb;

import android.content.Context;
import android.os.Build;
import android.os.Process;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * RustDeskAD (#104): Java/Kotlin crashes are appended to a file of the app, nothing is sent anywhere.
 * File: Android/data/<package>/files/crash.log (readable by adb shell without root:
 * adb shell cat /sdcard/Android/data/ru.adtomsk.rustdeskad/files/crash.log); at 256 KB it moves to
 * crash.log.1. Native (Rust) crashes are not caught here — they stay in logcat.
 * The previous handler still runs, so Android behaves as before.
 */
public final class AdCrash {
    private static final long MAX_BYTES = 256 * 1024;

    private AdCrash() {
    }

    public static void install(Context c) {
        final Context app = c.getApplicationContext();
        // #106: debugging / own keyboard left on by a session that ended in a crash — back at app start
        Thread r = new Thread(() -> {
            AdInput.restoreAdb(app);
            AdInput.restoreIme(app);
        }, "RustDeskAD-adb-restore");
        r.setDaemon(true);
        r.start();
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        if (prev instanceof Handler) return;
        Thread.setDefaultUncaughtExceptionHandler(new Handler(app, prev));
    }

    private static final class Handler implements Thread.UncaughtExceptionHandler {
        private final Context app;
        private final Thread.UncaughtExceptionHandler prev;

        Handler(Context app, Thread.UncaughtExceptionHandler prev) {
            this.app = app;
            this.prev = prev;
        }

        @Override
        public void uncaughtException(Thread t, Throwable e) {
            try {
                write(app, t, e);
            } catch (Throwable ignored) {
            }
            if (prev != null) {
                prev.uncaughtException(t, e);
            } else {
                Process.killProcess(Process.myPid());
                System.exit(10);
            }
        }
    }

    private static void write(Context app, Thread t, Throwable e) throws Exception {
        File dir = app.getExternalFilesDir(null);
        if (dir == null) dir = app.getFilesDir();
        File f = new File(dir, "crash.log");
        if (f.length() > MAX_BYTES) {
            File old = new File(dir, "crash.log.1");
            if (old.exists() && !old.delete()) return;
            if (!f.renameTo(old)) return;
        }
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        String version = "?";
        try {
            version = app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
        }
        pw.println("=== " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.ROOT).format(new Date())
                + " | " + app.getPackageName() + " " + version + " | Android " + Build.VERSION.RELEASE
                + " (API " + Build.VERSION.SDK_INT + ") " + Build.MANUFACTURER + " " + Build.MODEL
                + " | thread " + t.getName());
        e.printStackTrace(pw);
        pw.flush();
        try (FileOutputStream o = new FileOutputStream(f, true)) {
            o.write(sw.toString().getBytes(StandardCharsets.UTF_8));
        }
    }
}
