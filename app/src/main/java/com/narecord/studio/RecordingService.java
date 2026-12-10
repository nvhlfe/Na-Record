package com.narecord.studio;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Owns recording, so capture continues when the Activity is backgrounded or the screen turns off. */
public final class RecordingService extends Service {
    public static final String ACTION_START = "com.narecord.studio.START";
    public static final String ACTION_PAUSE = "com.narecord.studio.PAUSE";
    public static final String ACTION_RESUME = "com.narecord.studio.RESUME";
    public static final String ACTION_STOP = "com.narecord.studio.STOP";
    public static final String ACTION_STATE = "com.narecord.studio.STATE";
    public static final String EXTRA_STATE = "state";
    public static final String EXTRA_ELAPSED = "elapsed";
    public static final String EXTRA_LEVEL = "level";
    public static final String EXTRA_URI = "uri";
    public static final String EXTRA_QUALITY = "quality";
    public static final String EXTRA_VOICE = "voice";

    public static final int IDLE = 0;
    public static final int RECORDING = 1;
    public static final int PAUSED = 2;
    private static final String CHANNEL_ID = "recording";
    private static final int NOTIFICATION_ID = 42;

    private MediaRecorder recorder;
    private ParcelFileDescriptor outputFd;
    private Uri outputUri;
    private File legacyFile;
    private int state = IDLE;
    private long startedAt;
    private long pausedAt;
    private long pausedTotal;
    private final Handler handler = new Handler();
    private final Runnable reporter = new Runnable() {
        @Override public void run() {
            if (state != IDLE) {
                int amplitude = 0;
                try { if (state == RECORDING && recorder != null) amplitude = recorder.getMaxAmplitude(); }
                catch (RuntimeException ignored) { }
                sendState(amplitude / 32767f, false, null);
                handler.postDelayed(this, 180);
            }
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_START.equals(action)) {
            if (state == IDLE) start(intent.getIntExtra(EXTRA_QUALITY, 256), intent.getBooleanExtra(EXTRA_VOICE, false));
        } else if (ACTION_PAUSE.equals(action) && state == RECORDING) {
            pause();
        } else if (ACTION_RESUME.equals(action) && state == PAUSED) {
            resume();
        } else if (ACTION_STOP.equals(action)) {
            stopCapture();
        }
        return START_NOT_STICKY;
    }

    private void start(int qualityKbps, boolean voiceMode) {
        startForegroundCompat(notification(false));
        try {
            createOutput();
            recorder = new MediaRecorder();
            recorder.setAudioSource(voiceMode ? MediaRecorder.AudioSource.VOICE_RECOGNITION : MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioSamplingRate(48_000);
            recorder.setAudioEncodingBitRate(Math.max(96, Math.min(256, qualityKbps)) * 1000);
            if (Build.VERSION.SDK_INT >= 29) recorder.setOutputFile(outputFd.getFileDescriptor());
            else recorder.setOutputFile(legacyFile.getAbsolutePath());
            recorder.prepare();
            recorder.start();
            startedAt = System.currentTimeMillis();
            pausedTotal = 0;
            state = RECORDING;
            saveState();
            handler.post(reporter);
            sendState(0f, true, null);
        } catch (Exception error) {
            abandonOutput();
            releaseRecorder();
            state = IDLE;
            sendState(0f, true, "Không thể khởi động micro: " + error.getMessage());
            stopSelf();
        }
    }

    private void pause() {
        try {
            recorder.pause();
            pausedAt = System.currentTimeMillis();
            state = PAUSED;
            saveState();
            updateNotification(true);
            sendState(0f, true, null);
        } catch (RuntimeException e) { sendState(0f, true, "Không thể tạm dừng bản thu"); }
    }

    private void resume() {
        try {
            recorder.resume();
            pausedTotal += System.currentTimeMillis() - pausedAt;
            state = RECORDING;
            saveState();
            updateNotification(false);
            sendState(0f, true, null);
        } catch (RuntimeException e) { sendState(0f, true, "Không thể tiếp tục bản thu"); }
    }

    private void stopCapture() {
        handler.removeCallbacks(reporter);
        Uri saved = outputUri;
        try { if (recorder != null && state != IDLE) recorder.stop(); }
        catch (RuntimeException error) { abandonOutput(); saved = null; }
        releaseRecorder();
        publishOutput();
        state = IDLE;
        clearState();
        sendState(0f, true, saved == null ? "Bản thu quá ngắn nên không được lưu" : null);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void createOutput() throws IOException {
        String name = "NaRecord_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".m4a";
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Audio.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4");
            values.put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/NaRecord Studio");
            values.put(MediaStore.Audio.Media.IS_PENDING, 1);
            outputUri = getContentResolver().insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values);
            if (outputUri == null) throw new IOException("Không tạo được file đầu ra");
            outputFd = getContentResolver().openFileDescriptor(outputUri, "w");
            if (outputFd == null) throw new IOException("Không mở được file đầu ra");
        } else {
            File dir = new File(getExternalFilesDir(null), "recordings");
            if (!dir.exists() && !dir.mkdirs()) throw new IOException("Không tạo được thư mục lưu");
            legacyFile = new File(dir, name);
            outputUri = Uri.fromFile(legacyFile);
        }
    }

    private void publishOutput() {
        try { if (outputFd != null) outputFd.close(); } catch (IOException ignored) { }
        outputFd = null;
        if (Build.VERSION.SDK_INT >= 29 && outputUri != null) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Audio.Media.IS_PENDING, 0);
            getContentResolver().update(outputUri, values, null, null);
        }
    }

    private void abandonOutput() {
        try { if (outputFd != null) outputFd.close(); } catch (IOException ignored) { }
        outputFd = null;
        if (outputUri != null && Build.VERSION.SDK_INT >= 29) getContentResolver().delete(outputUri, null, null);
        outputUri = null;
    }

    private void releaseRecorder() {
        if (recorder != null) {
            try { recorder.reset(); } catch (RuntimeException ignored) { }
            try { recorder.release(); } catch (RuntimeException ignored) { }
        }
        recorder = null;
    }

    private long elapsed() {
        if (state == IDLE) return 0;
        long now = state == PAUSED ? pausedAt : System.currentTimeMillis();
        return Math.max(0, now - startedAt - pausedTotal);
    }

    private void sendState(float level, boolean important, String message) {
        Intent update = new Intent(ACTION_STATE).setPackage(getPackageName());
        update.putExtra(EXTRA_STATE, state);
        update.putExtra(EXTRA_ELAPSED, elapsed());
        update.putExtra(EXTRA_LEVEL, level);
        if (outputUri != null) update.putExtra(EXTRA_URI, outputUri.toString());
        if (message != null) update.putExtra("message", message);
        update.putExtra("important", important);
        sendBroadcast(update);
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "Đang thu âm", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Điều khiển bản thu Na Record Studio");
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
    }

    private Notification notification(boolean paused) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent content = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent primary = serviceIntent(paused ? ACTION_RESUME : ACTION_PAUSE, 2);
        PendingIntent stop = serviceIntent(ACTION_STOP, 3);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle(paused ? "Na Record Studio đang tạm dừng" : "Na Record Studio đang thu âm")
                .setContentText(paused ? "Chạm để tiếp tục hoặc kết thúc bản thu" : "Âm thanh đang được lưu an toàn")
                .setContentIntent(content).setOngoing(true)
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_media_pause, paused ? "Tiếp tục" : "Tạm dừng", primary).build())
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_menu_save, "Dừng & lưu", stop).build()).build();
    }

    private PendingIntent serviceIntent(String action, int requestCode) {
        Intent intent = new Intent(this, RecordingService.class).setAction(action);
        return PendingIntent.getService(this, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void startForegroundCompat(Notification notification) {
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        else startForeground(NOTIFICATION_ID, notification);
    }
    private void updateNotification(boolean paused) {
        getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(paused));
    }
    private SharedPreferences preferences() { return getSharedPreferences("recording", Context.MODE_PRIVATE); }
    private void saveState() { preferences().edit().putInt("state", state).putLong("started", startedAt).putLong("paused", pausedAt).putLong("paused_total", pausedTotal).apply(); }
    private void clearState() { preferences().edit().clear().apply(); }
    @Override public void onDestroy() { if (state != IDLE) stopCapture(); super.onDestroy(); }
    @Override public IBinder onBind(Intent intent) { return null; }
}
