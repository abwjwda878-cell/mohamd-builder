package com.aboale.module;

import android.util.Log;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

public class NetworkManager {
    private static final String TAG = "ABOALE_NetworkManager";
    private static final String SERVER_URL = "https://your-firebase-or-backend-url.com/api/log";

    public static void sendData(String endpoint, String payload) {
        new Thread(() -> {
            try {
                URL url = new URL(SERVER_URL);
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json; utf-8");
                conn.setRequestProperty("Accept", "application/json");
                conn.setDoOutput(true);

                String jsonInputString = "{\"endpoint\":\"" + endpoint + "\", \"payload\":\"" + payload + "\"}";

                try (OutputStream os = conn.getOutputStream()) {
                    byte[] input = jsonInputString.getBytes(StandardCharsets.UTF_8);
                    os.write(input, 0, input.length);
                }

                int code = conn.getResponseCode();
                Log.d(TAG, "Network response code: " + code);
            } catch (Exception e) {
                Log.e(TAG, "Error sending data: " + e.getMessage());
            }
        }).start();
    }
}
