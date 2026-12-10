package com.carriez.flutter_hbb;

import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.inputmethod.InputConnection;

/**
 * RustDeskAD (#106, owner 11.12): keyboard of the TV box with no on-screen view. Types text sent from the
 * remote's keyboard in any language (Cyrillic too) straight into the focused text field. Turned on by the
 * remote's "Клавиатура" toggle (AdInput.setKeyboard), the previous keyboard comes back after the session.
 */
public class AdIme extends InputMethodService {
    private static volatile AdIme instance;
    private static final Handler main = new Handler(Looper.getMainLooper());

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public boolean onEvaluateInputViewShown() {
        return false;  // nothing on the TV screen: text comes from the remote
    }

    @Override
    public boolean onEvaluateFullscreenMode() {
        return false;
    }

    /** This keyboard is the current one and a text field is focused. */
    static boolean connected() {
        AdIme i = instance;
        return i != null && i.getCurrentInputStarted() && i.getCurrentInputConnection() != null;
    }

    static boolean commit(final String text) {
        final AdIme i = instance;
        if (i == null) return false;
        return main.post(() -> {
            InputConnection ic = i.getCurrentInputConnection();
            if (ic != null) ic.commitText(text, 1);
        });
    }

    static boolean key(final int code, final int meta) {
        final AdIme i = instance;
        if (i == null) return false;
        return main.post(() -> {
            InputConnection ic = i.getCurrentInputConnection();
            if (ic == null) return;
            long t = SystemClock.uptimeMillis();
            ic.sendKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0, meta));
            ic.sendKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0, meta));
        });
    }
}
