package com.narecord.studio;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/** Recording-first interface: every control has a label, and detailed work stays out of the capture screen. */
public final class MainActivity extends android.app.Activity {
    private static final int REQUEST_AUDIO = 70;
    private static final int INK = Color.rgb(31, 28, 44);
    private static final int MUTED = Color.rgb(105, 99, 123);
    private static final int PURPLE = Color.rgb(110, 76, 255);
    private static final int LILAC = Color.rgb(239, 235, 255);
    private static final int SURFACE = Color.WHITE;

    private FrameLayout content;
    private View recordPage, libraryPage, settingsPage;
    private Button tabRecord, tabLibrary, tabSettings;
    private TextView status, elapsed, levelHint, libraryEmpty;
    private AudioMeterView meter;
    private Button recordButton, pauseButton, stopButton;
    private Button standardQuality, studioQuality;
    private Switch voiceMode;
    private int quality = 256;
    private int recordingState = RecordingService.IDLE;
    private final ArrayList<Long> markers = new ArrayList<>();
    private LinearLayout recordings;
    private MediaPlayer player;

    private final BroadcastReceiver recordingUpdates = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!RecordingService.ACTION_STATE.equals(intent.getAction())) return;
            int next = intent.getIntExtra(RecordingService.EXTRA_STATE, RecordingService.IDLE);
            long time = intent.getLongExtra(RecordingService.EXTRA_ELAPSED, 0L);
            float level = intent.getFloatExtra(RecordingService.EXTRA_LEVEL, 0f);
            String message = intent.getStringExtra("message");
            updateRecordingState(next, time, level);
            if (message != null) toast(message);
            if (recordingState == RecordingService.IDLE) loadRecordings();
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(Color.rgb(248, 247, 252));
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        buildUi();
        updateRecordingState(RecordingService.IDLE, 0L, 0f);
        if (Build.VERSION.SDK_INT >= 33) requestPermissionsIfNeeded();
    }

    /** On Android 13+ the receiver is explicitly private to this app. Older
     *  Android versions do not expose receiver flags, hence the guarded
     *  platform call below. */
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    @Override public void onStart() {
        super.onStart();
        IntentFilter filter = new IntentFilter(RecordingService.ACTION_STATE);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(recordingUpdates, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(recordingUpdates, filter);
        loadRecordings();
    }

    @Override public void onStop() {
        try { unregisterReceiver(recordingUpdates); } catch (IllegalArgumentException ignored) { }
        super.onStop();
    }

    @Override public void onDestroy() {
        if (player != null) { player.release(); player = null; }
        super.onDestroy();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(12), dp(20), dp(14));
        root.setBackgroundColor(Color.rgb(248, 247, 252));

        content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        recordPage = buildRecordPage();
        libraryPage = buildLibraryPage();
        settingsPage = buildSettingsPage();
        content.addView(recordPage);
        content.addView(libraryPage);
        content.addView(settingsPage);
        root.addView(makeTabs(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(58)));
        setContentView(root);
        showPage(0);
    }

    private View buildRecordPage() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout page = column();
        page.setPadding(0, dp(8), 0, dp(10));
        scroll.addView(page);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        TextView title = text("Na Record Studio", 25, INK, true);
        TextView sub = text("Thu chất lượng cao · Hoạt động ngoại tuyến", 14, MUTED, false);
        header.addView(title); header.addView(sub, marginTop(4));
        page.addView(header, marginBottom(18));

        LinearLayout recorder = card();
        recorder.setGravity(Gravity.CENTER_HORIZONTAL);
        status = pill("SẴN SÀNG");
        recorder.addView(status, wrap());
        elapsed = text("00:00", 45, INK, true);
        elapsed.setGravity(Gravity.CENTER);
        recorder.addView(elapsed, marginTop(12));
        levelHint = text("Kiểm tra mức micro trước khi thu", 14, MUTED, false);
        levelHint.setGravity(Gravity.CENTER);
        recorder.addView(levelHint, marginTop(2));
        meter = new AudioMeterView(this);
        recorder.addView(meter, new LinearLayout.LayoutParams(dp(170), dp(38)) {{ topMargin = dp(12); bottomMargin = dp(18); }});
        recordButton = primaryButton("BẮT ĐẦU THU");
        recordButton.setContentDescription("Bắt đầu thu âm");
        recordButton.setOnClickListener(v -> beginRecording());
        recorder.addView(recordButton, full());
        LinearLayout runningActions = new LinearLayout(this);
        runningActions.setOrientation(LinearLayout.HORIZONTAL);
        runningActions.setGravity(Gravity.CENTER);
        pauseButton = secondaryButton("TẠM DỪNG");
        pauseButton.setOnClickListener(v -> sendCaptureAction(recordingState == RecordingService.PAUSED ? RecordingService.ACTION_RESUME : RecordingService.ACTION_PAUSE));
        stopButton = dangerButton("DỪNG & LƯU");
        stopButton.setOnClickListener(v -> confirmStop());
        runningActions.addView(pauseButton, new LinearLayout.LayoutParams(0, dp(48), 1) {{ rightMargin = dp(8); }});
        runningActions.addView(stopButton, new LinearLayout.LayoutParams(0, dp(48), 1));
        recorder.addView(runningActions, marginTop(10));
        page.addView(recorder, fullMargin(0, 0, 0, 14));

        LinearLayout qualityCard = card();
        qualityCard.addView(text("Chất lượng bản thu", 16, INK, true));
        qualityCard.addView(text("AAC 48 kHz · phù hợp cho giọng hát và podcast", 13, MUTED, false), marginTop(4));
        LinearLayout choices = new LinearLayout(this);
        choices.setOrientation(LinearLayout.HORIZONTAL);
        standardQuality = choiceButton("Tiêu chuẩn\n128 kbps");
        studioQuality = choiceButton("Studio\n256 kbps");
        standardQuality.setOnClickListener(v -> selectQuality(128));
        studioQuality.setOnClickListener(v -> selectQuality(256));
        choices.addView(standardQuality, new LinearLayout.LayoutParams(0, dp(58), 1) {{ rightMargin = dp(8); }});
        choices.addView(studioQuality, new LinearLayout.LayoutParams(0, dp(58), 1));
        selectQuality(256);
        qualityCard.addView(choices, marginTop(12));
        LinearLayout voiceRow = new LinearLayout(this);
        voiceRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout voiceWords = column();
        voiceWords.addView(text("Chế độ giọng nói rõ", 15, INK, true));
        voiceWords.addView(text("Dùng mic tối ưu cho lời nói; tắt khi thu nhạc", 13, MUTED, false));
        voiceMode = new Switch(this);
        voiceMode.setTextOn("BẬT"); voiceMode.setTextOff("TẮT");
        voiceRow.addView(voiceWords, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        voiceRow.addView(voiceMode);
        qualityCard.addView(voiceRow, marginTop(16));
        page.addView(qualityCard, fullMargin(0, 0, 0, 14));

        LinearLayout help = card();
        help.addView(text("Thu ổn định hơn", 16, INK, true));
        help.addView(text("• Cắm tai nghe khi vừa nghe vừa thu.\n• Giữ điện thoại cách miệng 15–20 cm.\n• Bản thu được lưu ngay vào Music/NaRecord Studio.", 14, MUTED, false), marginTop(7));
        page.addView(help, full());
        return scroll;
    }

    private View buildLibraryPage() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout page = column();
        page.setPadding(0, dp(8), 0, dp(10));
        scroll.addView(page);
        page.addView(text("Bản thu", 25, INK, true));
        page.addView(text("Các file đã xuất hiện trong Music/NaRecord Studio", 14, MUTED, false), marginBottom(14));
        recordings = column();
        libraryEmpty = text("Chưa có bản thu nào. Hãy vào mục Thu để bắt đầu.", 15, MUTED, false);
        recordings.addView(libraryEmpty, cardParams());
        page.addView(recordings, full());
        return scroll;
    }

    private View buildSettingsPage() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout page = column();
        page.setPadding(0, dp(8), 0, dp(10));
        scroll.addView(page);
        page.addView(text("Cài đặt", 25, INK, true));
        page.addView(text("Thiết kế tối giản: chỉ hiện tuỳ chọn khi cần", 14, MUTED, false), marginBottom(14));
        LinearLayout privacy = card();
        privacy.addView(text("Quyền riêng tư", 16, INK, true));
        privacy.addView(text("Không cần tài khoản. Không có quảng cáo, máy chủ hay theo dõi. Âm thanh được lưu trên điện thoại của bạn.", 14, MUTED, false), marginTop(6));
        page.addView(privacy, fullMargin(0, 0, 0, 12));
        LinearLayout roadmap = card();
        roadmap.addView(text("Đang chuẩn bị", 16, INK, true));
        roadmap.addView(text("Chỉnh sửa không phá huỷ, ghép nhiều track, khử ồn ngoại tuyến và xuất WAV/MP3 sẽ nằm ở Studio Editor — tách riêng khỏi màn hình thu để không rối.", 14, MUTED, false), marginTop(6));
        page.addView(roadmap, full());
        return scroll;
    }

    private View makeTabs() {
        LinearLayout tabs = new LinearLayout(this);
        tabs.setGravity(Gravity.CENTER);
        tabs.setPadding(0, dp(6), 0, 0);
        tabRecord = tab("Thu", v -> showPage(0));
        tabLibrary = tab("Bản thu", v -> showPage(1));
        tabSettings = tab("Cài đặt", v -> showPage(2));
        tabs.addView(tabRecord, new LinearLayout.LayoutParams(0, dp(46), 1) {{ rightMargin = dp(6); }});
        tabs.addView(tabLibrary, new LinearLayout.LayoutParams(0, dp(46), 1) {{ rightMargin = dp(6); }});
        tabs.addView(tabSettings, new LinearLayout.LayoutParams(0, dp(46), 1));
        return tabs;
    }

    private void showPage(int index) {
        recordPage.setVisibility(index == 0 ? View.VISIBLE : View.GONE);
        libraryPage.setVisibility(index == 1 ? View.VISIBLE : View.GONE);
        settingsPage.setVisibility(index == 2 ? View.VISIBLE : View.GONE);
        selectTab(tabRecord, index == 0); selectTab(tabLibrary, index == 1); selectTab(tabSettings, index == 2);
        if (index == 1) loadRecordings();
    }

    private void beginRecording() {
        if (!hasAudioPermission()) { requestPermissionsIfNeeded(); return; }
        markers.clear();
        Intent start = new Intent(this, RecordingService.class).setAction(RecordingService.ACTION_START)
                .putExtra(RecordingService.EXTRA_QUALITY, quality).putExtra(RecordingService.EXTRA_VOICE, voiceMode.isChecked());
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(start); else startService(start);
    }

    private void selectQuality(int value) {
        quality = value;
        boolean standard = value == 128;
        standardQuality.setTextColor(standard ? Color.WHITE : PURPLE);
        standardQuality.setBackground(round(standard ? PURPLE : LILAC, dp(13)));
        studioQuality.setTextColor(standard ? PURPLE : Color.WHITE);
        studioQuality.setBackground(round(standard ? LILAC : PURPLE, dp(13)));
    }

    private void sendCaptureAction(String action) { startService(new Intent(this, RecordingService.class).setAction(action)); }
    private void confirmStop() {
        new AlertDialog.Builder(this).setTitle("Kết thúc bản thu?")
                .setMessage("File sẽ được lưu vào thư viện của bạn.")
                .setNegativeButton("Tiếp tục thu", null)
                .setPositiveButton("Dừng & lưu", (d, w) -> sendCaptureAction(RecordingService.ACTION_STOP)).show();
    }

    private void updateRecordingState(int nextState, long millis, float level) {
        recordingState = nextState;
        boolean active = nextState != RecordingService.IDLE;
        recordButton.setVisibility(active ? View.GONE : View.VISIBLE);
        pauseButton.setVisibility(active ? View.VISIBLE : View.GONE);
        stopButton.setVisibility(active ? View.VISIBLE : View.GONE);
        if (active) {
            boolean paused = nextState == RecordingService.PAUSED;
            status.setText(paused ? "TẠM DỪNG" : "ĐANG THU");
            status.setTextColor(paused ? Color.rgb(154, 104, 0) : Color.rgb(161, 36, 59));
            status.setBackground(round(paused ? Color.rgb(255, 244, 209) : Color.rgb(255, 231, 235), dp(16)));
            pauseButton.setText(paused ? "TIẾP TỤC" : "TẠM DỪNG");
            levelHint.setText(paused ? "Bản thu đang được giữ nguyên" : "Âm thanh đang được lưu trực tiếp vào thiết bị");
        } else {
            status.setText("SẴN SÀNG"); status.setTextColor(PURPLE); status.setBackground(round(LILAC, dp(16)));
            levelHint.setText("Kiểm tra mức micro trước khi thu"); meter.setLevel(0);
        }
        elapsed.setText(formatDuration(millis));
        meter.setLevel(level);
    }

    private void loadRecordings() {
        if (recordings == null) return;
        recordings.removeAllViews();
        ArrayList<Entry> entries = queryRecordings();
        if (entries.isEmpty()) { recordings.addView(libraryEmpty, cardParams()); return; }
        for (Entry entry : entries) recordings.addView(recordingRow(entry), fullMargin(0, 0, 0, 10));
    }

    private ArrayList<Entry> queryRecordings() {
        ArrayList<Entry> result = new ArrayList<>();
        String[] projection = {MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.DATE_ADDED,
                MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.SIZE};
        String selection = Build.VERSION.SDK_INT >= 29 ? MediaStore.Audio.Media.RELATIVE_PATH + "=?" : null;
        String[] args = Build.VERSION.SDK_INT >= 29 ? new String[]{"Music/NaRecord Studio/"} : null;
        try (android.database.Cursor cursor = getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, projection, selection, args,
                MediaStore.Audio.Media.DATE_ADDED + " DESC")) {
            if (cursor == null) return result;
            while (cursor.moveToNext()) {
                long id = cursor.getLong(0); String name = cursor.getString(1); long date = cursor.getLong(2) * 1000L;
                result.add(new Entry(Uri.withAppendedPath(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, String.valueOf(id)), name, date, cursor.getLong(3), cursor.getLong(4)));
            }
        } catch (SecurityException ignored) { }
        return result;
    }

    private View recordingRow(Entry entry) {
        LinearLayout card = card();
        card.setOrientation(LinearLayout.VERTICAL);
        TextView name = text(entry.name, 16, INK, true); name.setSingleLine(true); card.addView(name);
        String info = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, Locale.getDefault()).format(new Date(entry.date))
                + " · " + formatDuration(entry.duration) + " · " + formatBytes(entry.size);
        card.addView(text(info, 13, MUTED, false), marginTop(4));
        LinearLayout actions = new LinearLayout(this); actions.setOrientation(LinearLayout.HORIZONTAL);
        Button listen = secondaryButton("NGHE"); listen.setOnClickListener(v -> play(entry));
        Button share = secondaryButton("CHIA SẺ"); share.setOnClickListener(v -> share(entry));
        actions.addView(listen, new LinearLayout.LayoutParams(0, dp(42), 1) {{ rightMargin = dp(8); }});
        actions.addView(share, new LinearLayout.LayoutParams(0, dp(42), 1)); card.addView(actions, marginTop(12));
        return card;
    }

    private void play(Entry entry) {
        try {
            if (player != null) { player.release(); player = null; }
            player = new MediaPlayer(); player.setDataSource(this, entry.uri); player.setOnCompletionListener(p -> toast("Đã phát xong")); player.prepare(); player.start();
            toast("Đang phát: " + entry.name);
        } catch (Exception e) { toast("Không thể phát bản thu này"); }
    }
    private void share(Entry entry) {
        Intent share = new Intent(Intent.ACTION_SEND).setType("audio/mp4").putExtra(Intent.EXTRA_STREAM, entry.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(share, "Chia sẻ bản thu"));
    }

    private boolean hasAudioPermission() { return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED; }
    private void requestPermissionsIfNeeded() {
        ArrayList<String> needs = new ArrayList<>();
        if (!hasAudioPermission()) needs.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) needs.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!needs.isEmpty()) requestPermissions(needs.toArray(new String[0]), REQUEST_AUDIO);
    }
    @Override public void onRequestPermissionsResult(int requestCode, String[] p, int[] grants) { super.onRequestPermissionsResult(requestCode, p, grants); if (requestCode == REQUEST_AUDIO && !hasAudioPermission()) toast("Cần quyền Micro để bắt đầu thu âm"); }

    private LinearLayout column() { LinearLayout view = new LinearLayout(this); view.setOrientation(LinearLayout.VERTICAL); return view; }
    private LinearLayout card() { LinearLayout view = column(); view.setPadding(dp(16), dp(16), dp(16), dp(16)); view.setBackground(round(SURFACE, dp(20))); return view; }
    private TextView text(String value, int size, int color, boolean bold) { TextView view = new TextView(this); view.setText(value); view.setTextSize(size); view.setTextColor(color); view.setLineSpacing(0, 1.15f); if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD); return view; }
    private TextView pill(String value) { TextView view = text(value, 12, PURPLE, true); view.setGravity(Gravity.CENTER); view.setPadding(dp(12), dp(6), dp(12), dp(6)); view.setBackground(round(LILAC, dp(16))); return view; }
    private Button primaryButton(String value) { Button view = new Button(this); view.setText(value); view.setTextSize(14); view.setTextColor(Color.WHITE); view.setTypeface(Typeface.DEFAULT, Typeface.BOLD); view.setAllCaps(false); view.setBackground(round(PURPLE, dp(14))); return view; }
    private Button secondaryButton(String value) { Button view = new Button(this); view.setText(value); view.setTextSize(13); view.setTextColor(PURPLE); view.setTypeface(Typeface.DEFAULT, Typeface.BOLD); view.setAllCaps(false); view.setBackground(round(LILAC, dp(13))); return view; }
    private Button dangerButton(String value) { Button view = new Button(this); view.setText(value); view.setTextSize(13); view.setTextColor(Color.rgb(177, 35, 59)); view.setTypeface(Typeface.DEFAULT, Typeface.BOLD); view.setAllCaps(false); view.setBackground(round(Color.rgb(255, 233, 235), dp(13))); return view; }
    private Button choiceButton(String value) { Button view = secondaryButton(value); view.setTextSize(13); view.setGravity(Gravity.CENTER); view.setOnFocusChangeListener((v, has) -> {}); return view; }
    private Button tab(String value, View.OnClickListener listener) { Button view = new Button(this); view.setText(value); view.setTextSize(13); view.setAllCaps(false); view.setOnClickListener(listener); return view; }
    private void selectTab(Button tab, boolean selected) { tab.setTextColor(selected ? PURPLE : MUTED); tab.setTypeface(Typeface.DEFAULT, selected ? Typeface.BOLD : Typeface.NORMAL); tab.setBackground(round(selected ? LILAC : Color.TRANSPARENT, dp(14))); }
    private GradientDrawable round(int color, int radius) { GradientDrawable g = new GradientDrawable(); g.setColor(color); g.setCornerRadius(radius); return g; }
    private LinearLayout.LayoutParams full() { return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT); }
    private LinearLayout.LayoutParams wrap() { return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT); }
    private LinearLayout.LayoutParams marginTop(int value) { LinearLayout.LayoutParams p = full(); p.topMargin = dp(value); return p; }
    private LinearLayout.LayoutParams marginBottom(int value) { LinearLayout.LayoutParams p = full(); p.bottomMargin = dp(value); return p; }
    private LinearLayout.LayoutParams fullMargin(int l, int t, int r, int b) { LinearLayout.LayoutParams p = full(); p.setMargins(dp(l), dp(t), dp(r), dp(b)); return p; }
    private LinearLayout.LayoutParams cardParams() { LinearLayout.LayoutParams p = full(); p.topMargin = dp(8); return p; }
    private int dp(int value) { return (int) (value * getResources().getDisplayMetrics().density + 0.5f); }
    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show(); }
    private static String formatDuration(long ms) { long s = Math.max(0, ms / 1000); return String.format(Locale.US, "%02d:%02d", s / 60, s % 60); }
    private static String formatBytes(long bytes) { return bytes < 1_000_000 ? Math.max(1, bytes / 1024) + " KB" : String.format(Locale.US, "%.1f MB", bytes / 1_000_000d); }
    private static final class Entry { final Uri uri; final String name; final long date, duration, size; Entry(Uri u, String n, long d, long du, long s) { uri=u; name=n; date=d; duration=du; size=s; } }
}
