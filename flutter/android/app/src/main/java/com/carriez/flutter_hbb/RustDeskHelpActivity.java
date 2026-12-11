package com.carriez.flutter_hbb;

import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.AtomicFile;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.json.JSONException;

public final class RustDeskHelpActivity extends Activity {
    private static final long COOLDOWN_MS = 60_000L;
    private static final String ZABBIX_ADDRESS = "192.168.133.15";
    private static final int ZABBIX_PORT = 10051;
    private static long nextAttempt;
    private static boolean sending;
    private TextView status;
    private Button sendButton;

    private static boolean isTv(Context context) {
        return context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_LEANBACK);
    }

    private static AtomicFile localId(Context context) {
        return new AtomicFile(new File(context.getNoBackupFilesDir(), "rustdesk-help-id"));
    }

    public static void rememberId(Context context, String id) {
        if (!isTv(context) || !RustDeskHelpSender.validId(id)) return;
        AtomicFile file = localId(context);
        FileOutputStream output = null;
        try {
            output = file.startWrite();
            output.write(id.getBytes(StandardCharsets.UTF_8));
            file.finishWrite(output);
        } catch (IOException ignored) {
            if (output != null) file.failWrite(output);
        }
    }

    private String readId() {
        try {
            return new String(localId(this).readFully(), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            return null;
        }
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (!isTv(this)) { finish(); return; }
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        int padding = Math.round(32 * getResources().getDisplayMetrics().density);
        layout.setPadding(padding, padding, padding, padding);
        status = new TextView(this);
        status.setTextSize(20);
        status.setText("Отправить запрос помощи?");
        sendButton = new Button(this);
        sendButton.setText("Отправить запрос");
        sendButton.setOnClickListener(view -> sendRequest());
        layout.addView(status);
        layout.addView(sendButton);
        setContentView(layout);
        sendButton.requestFocus();
    }

    private void sendRequest() {
        // Both entry points re-use this UI-thread guard; opening the Activity never sends.
        if (sending || SystemClock.elapsedRealtime() < nextAttempt) {
            status.setText("Повторить можно через минуту после предыдущей попытки");
            return;
        }
        String id = readId();
        if (!RustDeskHelpSender.validId(id)) {
            status.setText("ID пока неизвестен. Откройте RustDeskAD и дождитесь появления ID");
            return;
        }
        sending = true;
        nextAttempt = SystemClock.elapsedRealtime() + COOLDOWN_MS;
        sendButton.setEnabled(false);
        status.setText("Отправка…");
        String model = Build.MODEL == null ? "Android TV" : Build.MODEL.trim();
        String name = model.isEmpty() ? "Android TV" : model.substring(0, Math.min(80, model.length()));
        new Thread(() -> {
            String result;
            try {
                boolean accepted = RustDeskHelpSender.send(new InetSocketAddress(ZABBIX_ADDRESS, ZABBIX_PORT), id, name);
                result = accepted ? "Запрос отправлен" : "Сервер не подтвердил приём запроса";
            } catch (IOException | JSONException ignored) {
                result = "Нет подтверждения от сервера. Не отправляйте запрос повторно сразу";
            }
            String message = result;
            runOnUiThread(() -> {
                sending = false;
                if (!isFinishing() && !isDestroyed()) {
                    status.setText(message);
                    sendButton.setEnabled(true);
                }
            });
        }, "rustdesk-help").start();
    }
}
