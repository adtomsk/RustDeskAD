package com.carriez.flutter_hbb;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class RustDeskHelpSender {
    private static final byte[] MAGIC = {'Z', 'B', 'X', 'D', 1};
    private static final int TIMEOUT_MS = 2500;

    private RustDeskHelpSender() {}

    static boolean validId(String id) {
        return id != null && id.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    }

    static boolean send(InetSocketAddress destination, String id, String deviceName)
            throws IOException, JSONException {
        if (!validId(id) || deviceName == null || deviceName.length() > 80) return false;
        JSONObject value = new JSONObject().put("id", id).put("device", deviceName);
        JSONObject item = new JSONObject().put("host", "rustdesk-boxes")
                .put("key", "help.request").put("value", value.toString());
        byte[] payload = new JSONObject().put("request", "sender data")
                .put("data", new JSONArray().put(item)).toString().getBytes(StandardCharsets.UTF_8);
        ByteBuffer frame = ByteBuffer.allocate(13 + payload.length).order(ByteOrder.LITTLE_ENDIAN);
        frame.put(MAGIC).putInt(payload.length).putInt(0).put(payload);
        try (Socket socket = new Socket()) {
            socket.connect(destination, TIMEOUT_MS);
            socket.getOutputStream().write(frame.array());
            DataInputStream input = new DataInputStream(socket.getInputStream());
            byte[] head = new byte[13];
            long deadline = System.nanoTime() + TIMEOUT_MS * 1_000_000L;
            readFully(socket, input, head, deadline);
            if (!Arrays.equals(MAGIC, Arrays.copyOf(head, 5))) return false;
            ByteBuffer lengths = ByteBuffer.wrap(head, 5, 8).order(ByteOrder.LITTLE_ENDIAN);
            int size = lengths.getInt();
            if (size <= 0 || size > 4096 || lengths.getInt() != 0) return false;
            byte[] answer = new byte[size];
            readFully(socket, input, answer, deadline);
            JSONObject response = new JSONObject(new String(answer, StandardCharsets.UTF_8));
            return "success".equals(response.optString("response")) && response.optString("info")
                    .matches("processed: 1; failed: 0; total: 1;(?: seconds spent: [0-9.]+)?\\s*");
        }
    }

    private static void readFully(Socket socket, DataInputStream input, byte[] bytes, long deadline)
            throws IOException {
        for (int offset = 0; offset < bytes.length;) {
            long left = deadline - System.nanoTime();
            if (left <= 0) throw new java.net.SocketTimeoutException();
            socket.setSoTimeout((int) Math.max(1, left / 1_000_000L));
            int count = input.read(bytes, offset, bytes.length - offset);
            if (count < 0) throw new java.io.EOFException();
            offset += count;
        }
    }
}
