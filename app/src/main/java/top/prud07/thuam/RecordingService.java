package top.prud07.thuam;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/** Foreground service that keeps recording alive when the screen turns off.
 *  Holds a PARTIAL_WAKE_LOCK and shows a persistent notification while the
 *  WebView page is recording (signalled via the AndroidRecord JS bridge). */
public class RecordingService extends Service {

    private static final String CHANNEL_ID = "narecord_recording";
    private static final int NOTIF_ID = 2001;
    private static final long WAKELOCK_TIMEOUT_MS = 4L * 60L * 60L * 1000L; // 4 hours safety cap

    private PowerManager.WakeLock wakeLock;

    @Override
    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "Thu âm", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("Thông báo hiển thị trong lúc Na Record đang thu âm");
                nm.createNotificationChannel(ch);
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String label = null;
        try {
            if (intent != null) label = intent.getStringExtra("label");
        } catch (Exception ignored) { }
        Notification n = buildNotification(label);
        boolean fgStarted = false;
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIF_ID, n);
            }
            fgStarted = true;
        } catch (Exception e) {
            try {
                startForeground(NOTIF_ID, n);
                fgStarted = true;
            } catch (Exception ignored) { }
        }
        acquireWakeLock();
        if (!fgStarted) {
            // Could not go foreground: no point pretending; stop ourselves.
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    private Notification buildNotification(String label) {
        Intent openApp = new Intent(this, MainActivity.class);
        openApp.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) piFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, openApp, piFlags);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        if (label != null && label.trim().length() > 0) {
            // Busy mode (e.g. exporting a long file): keep-alive without recording.
            b.setContentTitle("Na Record — " + label.trim())
                    .setContentText("Đang xử lý — chạm để mở lại ứng dụng");
        } else {
            b.setContentTitle("Na Record đang thu âm…")
                    .setContentText("Đang thu âm — chạm để mở lại ứng dụng");
        }
        b.setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(pi)
                .setOngoing(true);
        return b.build();
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) return;
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return;
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NaRecord:recording");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(WAKELOCK_TIMEOUT_MS);
        } catch (Exception ignored) { }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) { }
        wakeLock = null;
    }

    @Override
    public void onDestroy() {
        releaseWakeLock();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
