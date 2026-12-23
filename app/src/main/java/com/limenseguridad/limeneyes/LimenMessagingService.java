package com.limenseguridad.limeneyes;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

public class LimenMessagingService extends FirebaseMessagingService {

    private static final String TAG = "LimenEyesFCM";
    public static final String CHANNEL_ID = "limen_alertas";
    private static final String BASE_URL = "https://eyes.limenseguridad.com";
    private static final String PREFS_NAME = "LimenEyesPrefs";

    @Override
    public void onNewToken(@NonNull String fcmToken) {
        super.onNewToken(fcmToken);
        Log.d(TAG, "Nuevo token FCM recibido");
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit().putString("fcm_token", fcmToken).apply();

        String jwt = prefs.getString("token", "");
        if (jwt != null && !jwt.isEmpty()) {
            sendTokenToServer(jwt, fcmToken);
        }
    }

    @Override
    public void onMessageReceived(@NonNull RemoteMessage remoteMessage) {
        super.onMessageReceived(remoteMessage);
        try {
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            boolean alertsEnabled = prefs.getBoolean("cam_alerts_enabled", true);

            Map<String, String> data = remoteMessage.getData();
            String eventCode = data.get("eventCode") != null ? data.get("eventCode") : "";
            String eventType = data.get("eventType") != null ? data.get("eventType") : "";
            boolean isAlarm = "alarm".equalsIgnoreCase(eventCode) || "panico".equalsIgnoreCase(eventCode)
                    || eventType.toLowerCase().contains("alarma") || eventType.toLowerCase().contains("pánico");

            // Respetar preferencia local de silenciar alertas de cámara (nunca silencia alarmas)
            if (!alertsEnabled && !isAlarm) {
                Log.d(TAG, "Alerta de cámara silenciada por preferencia del usuario");
                return;
            }

            String title = remoteMessage.getNotification() != null && remoteMessage.getNotification().getTitle() != null
                    ? remoteMessage.getNotification().getTitle()
                    : (data.get("title") != null ? data.get("title") : "Detección en cámara");

            String body = remoteMessage.getNotification() != null && remoteMessage.getNotification().getBody() != null
                    ? remoteMessage.getNotification().getBody()
                    : (data.get("body") != null ? data.get("body") : "Tocá para ver la cámara en vivo");

            String imageUrl = data.get("image");
            if ((imageUrl == null || imageUrl.isEmpty()) && remoteMessage.getNotification() != null && remoteMessage.getNotification().getImageUrl() != null) {
                imageUrl = remoteMessage.getNotification().getImageUrl().toString();
            }

            int camId = -1;
            try {
                String cStr = data.get("camId");
                if (cStr != null && !cStr.isEmpty()) camId = Integer.parseInt(cStr);
            } catch (Exception ignored) {}

            Bitmap snapBitmap = downloadBitmap(imageUrl);
            showDetectionNotification(title, body, snapBitmap, camId);
        } catch (Throwable t) {
            Log.e(TAG, "Error procesando mensaje FCM", t);
        }
    }

    private void showDetectionNotification(String title, String body, Bitmap snap, int camId) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "Alertas de Detección LimenEyes",
                    NotificationManager.IMPORTANCE_HIGH
            );
            ch.setDescription("Notificaciones de detección de humanos, vehículos y movimiento con captura");
            ch.enableVibration(true);
            ch.setVibrationPattern(new long[]{0, 220, 120, 220});
            nm.createNotificationChannel(ch);
        }

        Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (camId > 0) {
            intent.putExtra("extra_open_cam_id", camId);
        }

        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(this, (int) (System.currentTimeMillis() % 100000), intent, flags);

        Uri soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(body)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setSound(soundUri)
                .setVibrate(new long[]{0, 220, 120, 220})
                .setContentIntent(pi);

        if (snap != null) {
            builder.setLargeIcon(snap);
            builder.setStyle(new NotificationCompat.BigPictureStyle()
                    .bigPicture(snap)
                    .bigLargeIcon((Bitmap) null)
                    .setSummaryText(body));
        }

        nm.notify((int) (System.currentTimeMillis() % 100000), builder.build());
    }

    private Bitmap downloadBitmap(String imageUrl) {
        if (imageUrl == null || imageUrl.trim().isEmpty()) return null;
        HttpURLConnection conn = null;
        try {
            URL url = new URL(imageUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(4500);
            conn.setDoInput(true);
            conn.connect();
            if (conn.getResponseCode() == 200) {
                try (InputStream is = conn.getInputStream()) {
                    return BitmapFactory.decodeStream(is);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "No se pudo descargar captura FCM: " + e.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    public static void sendTokenToServer(String jwtToken, String fcmToken) {
        try {
            URL url = new URL(BASE_URL + "/api/push/fcm-register");
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + jwtToken);
            conn.setDoOutput(true);
            JSONObject body = new JSONObject();
            body.put("token", fcmToken);
            body.put("platform", "android-eyes");
            byte[] out = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(out);
            }
            int code = conn.getResponseCode();
            Log.d(TAG, "Registro FCM en servidor -> HTTP " + code);
            conn.disconnect();
        } catch (Exception e) {
            Log.w(TAG, "Error enviando token FCM: " + e.getMessage());
        }
    }
}
