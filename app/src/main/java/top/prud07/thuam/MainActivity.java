package top.prud07.thuam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.PowerManager;
import android.view.WindowManager;
import android.view.View;
import android.view.WindowInsets;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

public class MainActivity extends Activity {

    private static final int REQ_FILE_CHOOSER = 1001;
    private static final int REQ_PERMS = 1002;
    private static final int REQ_CREATE_DOC = 1003;

    private byte[] pendingPickerBytes;
    private String pendingPickerName;

    private WebView webView;
    private FrameLayout rootView;
    private ValueCallback<Uri[]> fileCallback;
    private PermissionRequest pendingPermRequest;
    private PowerManager.WakeLock activityWakeLock;
    private boolean recordingActive = false;
    private boolean busyActive = false;

    // Chunked file-transfer session (AndroidSave.beginFile/appendChunk/endFile).
    // Large exports are streamed to a temp file in cacheDir in small pieces,
    // so the whole file is never held in RAM (the old single-base64 saveFile
    // path could OOM/crash the WebView on long exports).
    private final Object chunkLock = new Object();
    private File chunkTempFile;
    private FileOutputStream chunkOut;
    private String chunkName;
    private String chunkMime;
    private String chunkRelDir;
    private long chunkBytesWritten;

    // Location-based file access (AndroidFiles bridge, web core v5): the URIs
    // + display names of the most recent file-chooser pick, and a chunked
    // reader stream so project-referenced audio is re-read from its original
    // location instead of being embedded in the project file.
    private final java.util.ArrayList<String[]> lastPicked = new java.util.ArrayList<String[]>();
    private final Object readLock = new Object();
    private InputStream readStream;
    private boolean readEof = false;

    // An interrupted WebView recording used to be lost because its chunks
    // lived only in JavaScript RAM. This journal is appended every chunk and
    // deliberately survives process death until the page confirms recovery.
    private final Object recoveryLock = new Object();
    private FileOutputStream recoveryOut;
    private ServerSocket serverSocket;
    private byte[] indexBytes;
    private volatile boolean serverRunning = false;

    // ---------------- Local HTTP server (localhost = secure context) ----------------
    private void startServer() throws Exception {
        InputStream is = getAssets().open("index.html");
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
        is.close();
        indexBytes = baos.toByteArray();

        serverSocket = openLoopbackServer();
        serverRunning = true;
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (serverRunning) {
                    try {
                        final Socket sock = serverSocket.accept();
                        Thread h = new Thread(new Runnable() {
                            @Override public void run() { handle(sock); }
                        });
                        h.setDaemon(true);
                        h.start();
                    } catch (Exception e) {
                        if (!serverRunning) break;
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private void handle(Socket sock) {
        try {
            sock.setSoTimeout(10000);
            BufferedReader rd = new BufferedReader(new InputStreamReader(sock.getInputStream()));
            String line = rd.readLine();
            String path = "";
            if (line != null) {
                String[] parts = line.split(" ");
                if (parts.length >= 2) path = parts[1];
            }
            while ((line = rd.readLine()) != null && line.length() > 0) { /* drain headers */ }
            OutputStream out = sock.getOutputStream();
            if (path.equals("/") || path.startsWith("/index.html")) {
                String head = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n"
                        + "Content-Length: " + indexBytes.length + "\r\nCache-Control: no-store\r\n\r\n";
                out.write(head.getBytes("UTF-8"));
                out.write(indexBytes);
            } else {
                String body = "Not found";
                String head = "HTTP/1.1 404 Not Found\r\nContent-Type: text/plain\r\n"
                        + "Content-Length: " + body.length() + "\r\n\r\n";
                out.write(head.getBytes("UTF-8"));
                out.write(body.getBytes("UTF-8"));
            }
            out.flush();
            sock.close();
        } catch (Exception ignored) { }
    }

    private String sanitizeName(String name, String fallback) {
        String n = (name == null ? fallback : name);
        n = n.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        if (n.length() == 0) n = fallback;
        return n;
    }

    // ---------------- Download bridge: save exported files ----------------
    /**
     * Cổng cố định: địa chỉ trang web (http://127.0.0.1:cổng) giữ nguyên giữa các lần mở app, nên
     * IndexedDB/localStorage (bản tự lưu, chế độ sáng/tối) còn nguyên. Cổng ngẫu nhiên trước đây khiến
     * mỗi lần mở app là một "trang mới" và bản tự lưu không bao giờ tìm lại được.
     */
    private static final int FIXED_PORT = 47831;

    private ServerSocket openLoopbackServer() throws Exception {
        InetAddress lo = InetAddress.getByName("127.0.0.1");
        try {
            ServerSocket s = new ServerSocket();
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(lo, FIXED_PORT), 50);
            return s;
        } catch (Exception busy) {
            return new ServerSocket(0, 50, lo);
        }
    }

    // ---------- Giao diện sáng/tối: đồng bộ thanh trạng thái + thanh điều hướng ----------
    private void applySystemBars(boolean dark) {
        try {
            int bg = dark ? 0xFF141219 : 0xFFFFF9FA;
            getWindow().getDecorView().setBackgroundColor(bg);
            if (webView != null) webView.setBackgroundColor(bg);
            if (rootView != null) rootView.setBackgroundColor(bg);
            getWindow().setStatusBarColor(bg);
            getWindow().setNavigationBarColor(bg);
            if (Build.VERSION.SDK_INT >= 30) {
                android.view.WindowInsetsController c = getWindow().getInsetsController();
                if (c != null) {
                    int mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    c.setSystemBarsAppearance(dark ? 0 : mask, mask);
                }
            } else if (Build.VERSION.SDK_INT >= 23) {
                View d = getWindow().getDecorView();
                int f = d.getSystemUiVisibility();
                int m = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                        | (Build.VERSION.SDK_INT >= 26 ? View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0);
                d.setSystemUiVisibility(dark ? (f & ~m) : (f | m));
            }
        } catch (Exception ignored) { }
    }

    public class UiBridge {
        @JavascriptInterface
        public void setDark(final boolean dark) {
            runOnUiThread(new Runnable() {
                @Override public void run() { applySystemBars(dark); }
            });
        }
    }

    /** Chọn thư mục đã có file (ưu tiên thứ tự đầu danh sách). */
    private String pickExistingDir(String[] candidates) {
        if (Build.VERSION.SDK_INT >= 29) {
            for (String d : candidates) {
                Cursor c = null;
                try {
                    c = getContentResolver().query(
                            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                            new String[]{MediaStore.MediaColumns._ID},
                            MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?",
                            new String[]{d + "/%"}, null);
                    if (c != null && c.moveToFirst()) return d;
                } catch (Exception ignored) {
                } finally {
                    if (c != null) c.close();
                }
            }
        }
        return candidates[0];
    }

    /** Mở thư mục trong ứng dụng Tệp; không được thì mở bộ chọn thư mục ngay tại đó. */
    private void openFolderUi(String dir) {
        Uri doc = android.provider.DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents", "primary:" + dir);
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(doc, android.provider.DocumentsContract.Document.MIME_TYPE_DIR);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(i);
            return;
        } catch (Exception first) {
            // thử cách 2
        }
        try {
            Intent t = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            t.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, doc);
            t.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(t);
        } catch (Exception second) {
            Toast.makeText(this, "Thư mục: " + dir, Toast.LENGTH_LONG).show();
        }
    }

    public class SaveBridge {
        /** kind = "mp3" (file xuất) hoặc "project" (dự án). Trả "OK:<thư mục>". */
        @JavascriptInterface
        public String openFolder(String kind) {
            final String dir = pickExistingDir("project".equals(kind)
                    ? new String[]{"Documents/duan", "Download/duan", "Download/thuam", "Documents/thuam"}
                    : new String[]{"Music/Filethuam", "Download/Filethuam", "Music/thuam", "Download/thuam"});
            runOnUiThread(new Runnable() {
                @Override public void run() { openFolderUi(dir); }
            });
            return "OK:" + dir;
        }

        // ----- Chunked transfer: the page streams a big file in pieces -----
        @JavascriptInterface
        public String beginFile(String fileName, String mimeType) {
            return beginFileInternal(fileName, mimeType, null);
        }

        /** Like beginFile, but endFileAt() will place the file under the
         *  given relative directory (e.g. "Music/thuam/NaRecord-Data/<id>")
         *  and return the resulting content URI. */
        @JavascriptInterface
        public String beginFileAt(String fileName, String mimeType, String relDir) {
            return beginFileInternal(fileName, mimeType, relDir);
        }

        private String beginFileInternal(String fileName, String mimeType, String relDir) {
            synchronized (chunkLock) {
                try {
                    closeChunkLocked();
                    chunkName = sanitizeName(fileName, "file.mp3");
                    chunkMime = (mimeType != null && mimeType.trim().length() > 0)
                            ? mimeType.trim() : null;
                    chunkRelDir = (relDir != null && relDir.trim().length() > 0)
                            ? sanitizeRelDir(relDir) : null;
                    // A unique temp file avoids colliding with a stale partial export
                    // after Android has killed the app in the middle of a render.
                    chunkTempFile = File.createTempFile("narecord-export-", ".part", getCacheDir());
                    chunkOut = new FileOutputStream(chunkTempFile, false);
                    chunkBytesWritten = 0L;
                    return "OK";
                } catch (Exception e) {
                    closeChunkLocked();
                    return "ERROR: " + shortMsg(e);
                }
            }
        }

        @JavascriptInterface
        public String appendChunk(String base64Chunk) {
            synchronized (chunkLock) {
                try {
                    if (chunkOut == null || chunkTempFile == null) {
                        return "ERROR: Chưa mở phiên ghi (beginFile)";
                    }
                    String s = (base64Chunk == null ? "" : base64Chunk);
                    if (s.startsWith("data:")) {
                        int comma = s.indexOf(',');
                        if (comma >= 0) s = s.substring(comma + 1);
                    }
                    byte[] data = Base64.decode(s, Base64.DEFAULT);
                    if (data != null && data.length > 0) {
                        chunkOut.write(data);
                        chunkBytesWritten += data.length;
                    }
                    return "OK";
                } catch (Exception e) {
                    return "ERROR: " + shortMsg(e);
                }
            }
        }

        @JavascriptInterface
        public String endFile() {
            synchronized (chunkLock) {
                if (chunkTempFile == null) return "ERROR: Chưa mở phiên ghi (beginFile)";
                try {
                    File tmp = finishChunkLocked();
                    String name = chunkName;
                    String mime = chunkMime;
                    String path = saveStreamToFinal(name, mime, tmp);
                    return "OK:" + path;
                } catch (Exception e) {
                    return "ERROR: " + shortMsg(e);
                } finally {
                    closeChunkLocked();
                }
            }
        }

        /** Finishes a beginFileAt() session: writes the streamed temp file
         *  under the remembered relative directory, verifies it by reading
         *  it back, and returns "OK:<actual relative path>:<content uri>". */
        @JavascriptInterface
        public String endFileAt() {
            synchronized (chunkLock) {
                if (chunkTempFile == null) return "ERROR: Chưa mở phiên ghi (beginFileAt)";
                try {
                    File tmp = finishChunkLocked();
                    String name = chunkName;
                    String mime = chunkMime;
                    String relDir = (chunkRelDir != null) ? chunkRelDir
                            : (name != null && name.toLowerCase().endsWith(".thuam") ? "Documents/duan" : "Music/Filethuam");
                    String[] res = saveStreamToFinalAt(name, mime, tmp, relDir);
                    return "OK:" + res[0] + ":" + res[1];
                } catch (Exception e) {
                    return "ERROR: " + shortMsg(e);
                } finally {
                    closeChunkLocked();
                }
            }
        }

        @JavascriptInterface
        public String abortFile() {
            synchronized (chunkLock) {
                closeChunkLocked();
                return "OK";
            }
        }

        @JavascriptInterface
        public void setBusy(final boolean busy) {
            runOnUiThread(new Runnable() {
                @Override public void run() { onBusyChanged(busy); }
            });
        }

        @JavascriptInterface
        public void saveFile(String name, String dataUrl) {
            final String safe;
            final String shownPath;
            try {
                String n = (name == null ? "file.wav" : name);
                n = n.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
                if (n.length() == 0) n = "file.wav";
                safe = n;
                String b64 = dataUrl;
                int comma = b64.indexOf(',');
                if (comma >= 0) b64 = b64.substring(comma + 1);
                byte[] data = Base64.decode(b64, Base64.DEFAULT);
                shownPath = saveAudio(safe, data);
            } catch (final Exception e) {
                showSaveDialog(false, null,
                        "Lưu bản xuất thất bại: " + shortMsg(e));
                return;
            }
            showSaveDialog(true, shownPath, null);
        }

        /** Lets the user pick where to save (ACTION_CREATE_DOCUMENT).
         *  Page passes raw base64 (no data: prefix); decode off the UI thread. */
        @JavascriptInterface
        public void saveFileWithPicker(String fileName, String base64, final String mimeType) {
            String n = (fileName == null ? "file.mp3" : fileName);
            n = n.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
            if (n.length() == 0) n = "file.mp3";
            final String safeName = n;
            final String b64 = (base64 == null ? "" : base64);
            new Thread(new Runnable() {
                @Override public void run() {
                    final byte[] data;
                    try {
                        String s = b64;
                        int comma = s.indexOf(',');
                        if (s.startsWith("data:") && comma >= 0) s = s.substring(comma + 1);
                        data = Base64.decode(s, Base64.DEFAULT);
                        if (data == null || data.length == 0) throw new Exception("Dữ liệu rỗng");
                    } catch (final Exception e) {
                        showInfoDialog("Lưu file thất bại",
                                "Giải mã dữ liệu thất bại: " + shortMsg(e));
                        return;
                    }
                    pendingPickerBytes = data;
                    pendingPickerName = safeName;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            try {
                                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                                intent.addCategory(Intent.CATEGORY_OPENABLE);
                                String type = (mimeType == null || mimeType.trim().length() == 0)
                                        ? "application/octet-stream" : mimeType.trim();
                                intent.setType(type);
                                intent.putExtra(Intent.EXTRA_TITLE, safeName);
                                startActivityForResult(intent, REQ_CREATE_DOC);
                            } catch (Exception e) {
                                pendingPickerBytes = null;
                                pendingPickerName = null;
                                showInfoDialog("Lưu file thất bại",
                                        "Không mở được hộp thoại lưu: " + shortMsg(e));
                            }
                        }
                    });
                }
            }).start();
        }
    }

    // ---------------- Recording keep-alive bridge (screen-off fix) ----------------
    public class RecordBridge {
        @JavascriptInterface
        public void setRecording(final boolean recording) {
            runOnUiThread(new Runnable() {
                @Override public void run() { onRecordingChanged(recording); }
            });
        }

        @JavascriptInterface
        public void setBusy(final boolean busy) {
            runOnUiThread(new Runnable() {
                @Override public void run() { onBusyChanged(busy); }
            });
        }
    }

    // ---------------- Interrupted-recording journal ----------------
    public class RecoveryBridge {
        private File recoveryDir() {
            File d = new File(getFilesDir(), "recording-recovery");
            if (!d.exists()) d.mkdirs();
            return d;
        }
        private File audioFile() { return new File(recoveryDir(), "pending.webm"); }
        private File metaFile() { return new File(recoveryDir(), "pending.json"); }
        private void closeRecoveryLocked() {
            if (recoveryOut != null) {
                try { recoveryOut.getFD().sync(); } catch (Exception ignored) { }
                try { recoveryOut.close(); } catch (Exception ignored) { }
            }
            recoveryOut = null;
        }

        @JavascriptInterface
        public String begin(String projectId, String layerName, double startSeconds, String mime) {
            synchronized (recoveryLock) {
                try {
                    closeRecoveryLocked();
                    File audio = audioFile();
                    if (audio.exists()) audio.delete();
                    String meta = "{\"projectId\":" + jsonString(projectId)
                            + ",\"layerName\":" + jsonString(layerName)
                            + ",\"startSeconds\":" + startSeconds
                            + ",\"mime\":" + jsonString(mime) + "}";
                    FileOutputStream mos = new FileOutputStream(metaFile(), false);
                    try { mos.write(meta.getBytes("UTF-8")); mos.getFD().sync(); }
                    finally { mos.close(); }
                    recoveryOut = new FileOutputStream(audio, false);
                    return "OK";
                } catch (Exception e) {
                    closeRecoveryLocked();
                    return "ERROR: " + shortMsg(e);
                }
            }
        }

        /** Appends one MediaRecorder timeslice and synchronizes it to disk. */
        @JavascriptInterface
        public String append(String base64) {
            synchronized (recoveryLock) {
                try {
                    if (recoveryOut == null) return "ERROR: No active recovery journal";
                    byte[] data = Base64.decode(base64, Base64.NO_WRAP);
                    if (data.length > 0) recoveryOut.write(data);
                    recoveryOut.flush();
                    recoveryOut.getFD().sync();
                    return "OK";
                } catch (Exception e) {
                    return "ERROR: " + shortMsg(e);
                }
            }
        }

        /** Metadata + private file URI, or an empty string when no recovery exists. */
        @JavascriptInterface
        public String pending() {
            synchronized (recoveryLock) {
                try {
                    closeRecoveryLocked();
                    File audio = audioFile(), meta = metaFile();
                    if (!audio.exists() || audio.length() == 0 || !meta.exists()) return "";
                    InputStream is = new FileInputStream(meta);
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[1024]; int n;
                    while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
                    is.close();
                    String raw = new String(out.toByteArray(), "UTF-8").trim();
                    if (!raw.endsWith("}")) return "";
                    return raw.substring(0, raw.length() - 1)
                            + ",\"uri\":" + jsonString(Uri.fromFile(audio).toString())
                            + ",\"bytes\":" + audio.length() + "}";
                } catch (Exception e) { return ""; }
            }
        }

        @JavascriptInterface
        public String clear() {
            synchronized (recoveryLock) {
                closeRecoveryLocked();
                try { audioFile().delete(); } catch (Exception ignored) { }
                try { metaFile().delete(); } catch (Exception ignored) { }
                return "OK";
            }
        }
    }

    // ---------------- Location-based file bridge (web core v5) ----------------
    // Project files reference audio by location: music the user already has
    // on the device is stored as a content:// URI (from the file chooser),
    // and audio recorded inside the app is written out through
    // beginFileAt/endFileAt and referenced by its returned content URI.
    // This bridge lets the page learn the picked URIs and stream file
    // contents back in ~192KB chunks when a project is loaded.
    public class FilesBridge {
        /** JSON array of the most recent file-chooser pick:
         *  [{"uri":"content://...","name":"beat.mp3"}, ...]; "[]" if none. */
        @JavascriptInterface
        public String getLastPicked() {
            synchronized (lastPicked) {
                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < lastPicked.size(); i++) {
                    String[] p = lastPicked.get(i);
                    if (i > 0) sb.append(",");
                    sb.append("{\"uri\":").append(jsonString(p[0]))
                      .append(",\"name\":").append(jsonString(p[1]))
                      .append("}");
                }
                sb.append("]");
                return sb.toString();
            }
        }

        /** Copies the most recently picked file (or the pick whose display
         *  name matches) into app-managed storage —
         *  Music/thuam/NaRecord-Data/imports in the Audio collection — so a
         *  project can reference a copy the app can always re-read, instead
         *  of the original document URI (whose grant may not survive).
         *  Returns "OK:Music/thuam/NaRecord-Data/imports:<content uri>",
         *  or "ERROR: ..." on failure. */
        @JavascriptInterface
        public String copyPickedToData(String name) {
            return copyPickedToDirectory(name, "Documents/duan/imports");
        }

        /** Keeps imported audio with its project instead of a shared cache. */
        @JavascriptInterface
        public String copyPickedToProject(String name, String projectId) {
            return copyPickedToDirectory(name, projectAudioDir(projectId));
        }

        private String copyPickedToDirectory(String name, String relDir) {
            try {
                String safe = null;
                if (name != null && name.trim().length() > 0) {
                    safe = sanitizeName(name, null);
                }
                Uri srcUri;
                String srcName;
                synchronized (lastPicked) {
                    if (lastPicked.isEmpty()) {
                        return "ERROR: Chưa có file nào được chọn";
                    }
                    String[] pick = lastPicked.get(lastPicked.size() - 1);
                    if (safe != null) {
                        for (String[] p : lastPicked) {
                            if (safe.equals(p[1])) { pick = p; break; }
                        }
                    }
                    srcUri = Uri.parse(pick[0]);
                    srcName = pick[1];
                }
                String displayName = (safe != null && safe.length() > 0) ? safe : srcName;
                if (displayName == null || displayName.length() == 0) {
                    return "ERROR: Không rõ tên file nguồn";
                }
                Uri result = copyUriToManagedDir(srcUri, displayName, relDir);
                return "OK:" + relDir + ":" + result.toString();
            } catch (Exception e) {
                return "ERROR: " + shortMsg(e);
            }
        }

        /** Looks up the current content URI of a file by its relative
         *  path + display name (MediaStore URIs can change after a
         *  rescan). Searches the Audio collection first, then Downloads.
         *  Returns "" when not found. */
        @JavascriptInterface
        public String findByRelPath(String relPath, String name) {
            try {
                if (relPath == null || name == null) return "";
                String dir = sanitizeRelDir(relPath);
                String nm = name.trim();
                if (nm.length() == 0) return "";
                if (Build.VERSION.SDK_INT >= 29) {
                    Uri u = queryUriByRelPath(
                            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                            dir, nm);
                    if (u != null) return u.toString();
                    u = queryUriByRelPath(
                            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                            dir, nm);
                    if (u != null) return u.toString();
                    u = queryUriByRelPath(
                            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                            dir, nm);
                    if (u != null) return u.toString();
                    Uri[] known = new Uri[]{
                            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    };
                    for (Uri collection : known) {
                        u = queryUriByKnownName(collection, nm);
                        if (u != null) return u.toString();
                    }
                }
                return "";
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public String beginRead(String uri) {
            synchronized (readLock) {
                closeReadLocked();
                try {
                    if (uri == null || uri.trim().length() == 0) {
                        return "ERROR: URI rỗng";
                    }
                    Uri parsed = Uri.parse(uri.trim());
                    readStream = "file".equalsIgnoreCase(parsed.getScheme())
                            ? new FileInputStream(new File(parsed.getPath()))
                            : getContentResolver().openInputStream(parsed);
                    if (readStream == null) {
                        return "ERROR: Không mở được file: " + uri;
                    }
                    readEof = false;
                    return "OK";
                } catch (Exception e) {
                    closeReadLocked();
                    return "ERROR: " + shortMsg(e);
                }
            }
        }

        /** Returns base64 of the next ~192KB, or "" at end of file. */
        @JavascriptInterface
        public String readChunk() {
            synchronized (readLock) {
                if (readStream == null) {
                    return "ERROR: Chưa mở file đọc (beginRead)";
                }
                if (readEof) {
                    closeReadLocked();
                    return "";
                }
                try {
                    byte[] buf = new byte[192 * 1024];
                    int total = 0;
                    while (total < buf.length) {
                        int n = readStream.read(buf, total, buf.length - total);
                        if (n < 0) { readEof = true; break; }
                        if (n == 0) break;
                        total += n;
                    }
                    if (total == 0) {
                        closeReadLocked();
                        return "";
                    }
                    return Base64.encodeToString(buf, 0, total, Base64.NO_WRAP);
                } catch (Exception e) {
                    closeReadLocked();
                    return "ERROR: " + shortMsg(e);
                }
            }
        }

        @JavascriptInterface
        public String endRead() {
            synchronized (readLock) {
                closeReadLocked();
                return "OK";
            }
        }
    }

    private void closeReadLocked() {
        try { if (readStream != null) readStream.close(); } catch (Exception ignored) { }
        readStream = null;
        readEof = false;
    }

    private static String jsonString(String s) {
        if (s == null) s = "";
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        sb.append("\"");
        return sb.toString();
    }

    private static void copyStream(InputStream is, OutputStream os) throws Exception {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
        os.flush();
    }

    /** Size of a document as reported by its provider; -1 when unknown. */
    private long queryOpenableSize(Uri uri) {
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.SIZE);
                if (idx >= 0 && !c.isNull(idx)) return c.getLong(idx);
            }
        } catch (Exception ignored) { }
        finally { if (c != null) c.close(); }
        return -1;
    }

    private long queryMediaSize(Uri uri) {
        Cursor c = null;
        try {
            c = getContentResolver().query(uri,
                    new String[]{MediaStore.MediaColumns.SIZE}, null, null, null);
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Exception ignored) { }
        finally { if (c != null) c.close(); }
        return -1;
    }

    /** Finds a MediaStore entry by RELATIVE_PATH + DISPLAY_NAME. The
     *  stored RELATIVE_PATH carries a trailing slash, so both spellings
     *  are tried. Returns null when there is no match. */
    private Uri queryUriByRelPath(Uri collection, String relPath, String name) {
        ContentResolver cr = getContentResolver();
        String[] variants = new String[]{relPath, relPath + "/"};
        for (String rp : variants) {
            Cursor c = null;
            try {
                c = cr.query(collection,
                        new String[]{MediaStore.MediaColumns._ID},
                        MediaStore.MediaColumns.RELATIVE_PATH + "=? AND "
                                + MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                        new String[]{rp, name}, null);
                if (c != null && c.moveToFirst()) {
                    return ContentUris.withAppendedId(collection, c.getLong(0));
                }
            } catch (Exception ignored) { }
            finally { if (c != null) c.close(); }
        }
        return null;
    }

    /** Recovery scan is deliberately limited to NaRecord's known folders. */
    private Uri queryUriByKnownName(Uri collection, String name) {
        Cursor c = null;
        try {
            String selection = MediaStore.MediaColumns.DISPLAY_NAME + "=? AND ("
                    + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? OR "
                    + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? OR "
                    + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? OR "
                    + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? OR "
                    + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? OR "
                    + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? )";
            c = getContentResolver().query(collection,
                    new String[]{MediaStore.MediaColumns._ID}, selection,
                    new String[]{name, "Music/Filethuam/%", "Download/duan/%", "Documents/duan/%", "Music/thuam/%", "Download/thuam/%", "Documents/NaRecord/%"},
                    MediaStore.MediaColumns.DATE_MODIFIED + " DESC");
            if (c != null && c.moveToFirst()) {
                return ContentUris.withAppendedId(collection, c.getLong(0));
            }
        } catch (Exception ignored) { }
        finally { if (c != null) c.close(); }
        return null;
    }

    /** Throws unless the just-written file can be read back in full through
     *  its own URI. Checking the exact byte count prevents a MediaStore entry
     *  that exists but contains only the first buffered block of an export. */
    private void verifyReadable(Uri uri, long expectedSize) throws Exception {
        InputStream vis = null;
        try {
            vis = getContentResolver().openInputStream(uri);
            if (vis == null) {
                throw new Exception("Kiểm chứng thất bại: không đọc lại được file vừa ghi");
            }
            long actual = 0L;
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = vis.read(buf)) > 0) actual += n;
            if (expectedSize >= 0L && actual != expectedSize) {
                throw new Exception("Kiểm chứng thất bại: kích thước file không khớp ("
                        + actual + "/" + expectedSize + " byte)");
            }
            if (expectedSize > 0L && actual == 0L) {
                throw new Exception("Kiểm chứng thất bại: file vừa ghi rỗng");
            }
        } finally {
            if (vis != null) { try { vis.close(); } catch (Exception ignored) { } }
        }
    }

    /** Stream-copies a picked document into the app-managed imports
     *  folder (Audio collection, Music/thuam/NaRecord-Data/imports). An
     *  identical existing copy (same name + same size) is reused instead
     *  of duplicating. The result is verified by reading it back. */
    private Uri copyUriToImports(Uri srcUri, String displayName) throws Exception {
        return copyUriToManagedDir(srcUri, displayName, "Documents/duan/imports");
    }

    /** Copies a picked document into the supplied stable project folder. */
    private Uri copyUriToManagedDir(Uri srcUri, String displayName, String requestedDir) throws Exception {
        ContentResolver cr = getContentResolver();
        long srcSize = queryOpenableSize(srcUri);
        String relDir = sanitizeRelDir(requestedDir);
        if (Build.VERSION.SDK_INT >= 29) {
            boolean music = relDir.equals("Music") || relDir.startsWith("Music/");
            Uri collection = music
                    ? MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    : MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            Uri existing = queryUriByRelPath(collection, relDir, displayName);
            if (existing != null) {
                long exSize = queryMediaSize(existing);
                if (srcSize < 0 || exSize < 0 || exSize == srcSize) return existing;
            }
            String mime = null;
            try { mime = cr.getType(srcUri); } catch (Exception ignored) { }
            if (mime == null || mime.length() == 0) mime = mimeOf(displayName);
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, relDir);
            cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = cr.insert(collection, cv);
            if (uri == null) throw new Exception("MediaStore insert null (" + relDir + ")");
            try {
                InputStream is = cr.openInputStream(srcUri);
                if (is == null) throw new Exception("Không mở được file nguồn");
                OutputStream os = cr.openOutputStream(uri);
                if (os == null) throw new Exception("Không mở được stream ghi (" + relDir + ")");
                try {
                    copyStream(is, os);
                } finally {
                    try { is.close(); } catch (Exception ignored) { }
                    try { os.close(); } catch (Exception ignored) { }
                }
                cv.clear();
                cv.put(MediaStore.MediaColumns.IS_PENDING, 0);
                cr.update(uri, cv, null, null);
                verifyReadable(uri, srcSize);
            } catch (Exception e) {
                try { cr.delete(uri, null, null); } catch (Exception ignored) { }
                throw e;
            }
            return uri;
        } else {
            // Android 9 and below: direct File API.
            boolean music = relDir.equals("Music") || relDir.startsWith("Music/");
            String sub = relDir.contains("/") ? relDir.substring(relDir.indexOf('/') + 1) : "";
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    music ? Environment.DIRECTORY_MUSIC : Environment.DIRECTORY_DOCUMENTS), sub);
            if (!dir.exists() && !dir.mkdirs()) {
                throw new Exception("Không tạo được thư mục imports");
            }
            File dest = new File(dir, displayName);
            if (dest.exists() && (srcSize < 0 || dest.length() == srcSize)) {
                return Uri.fromFile(dest);
            }
            InputStream is = cr.openInputStream(srcUri);
            if (is == null) throw new Exception("Không mở được file nguồn");
            FileOutputStream fos = new FileOutputStream(dest);
            try {
                copyStream(is, fos);
            } finally {
                try { is.close(); } catch (Exception ignored) { }
                try { fos.close(); } catch (Exception ignored) { }
            }
            if (srcSize >= 0 && dest.length() != srcSize) {
                throw new Exception("Kiểm chứng thất bại: kích thước file không khớp");
            }
            return Uri.fromFile(dest);
        }
    }

    /** Normalizes a relative directory coming from the page: forward
     *  slashes, no leading/trailing slash, no "." or ".." segments. */
    private String sanitizeRelDir(String relDir) {
        String d = relDir.replace('\\', '/');
        String[] parts = d.split("/");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            String seg = p.trim();
            if (seg.length() == 0 || seg.equals(".") || seg.equals("..")) continue;
            seg = seg.replaceAll("[*?\"<>|]", "_");
            if (sb.length() > 0) sb.append("/");
            sb.append(seg);
        }
        return sb.length() > 0 ? sb.toString() : "Music/Filethuam";
    }

    private String projectAudioDir(String projectId) {
        String id = sanitizeName(projectId, "project");
        if (id.length() > 80) id = id.substring(0, 80);
        return "Documents/duan/" + id + "/audio";
    }

    private void onRecordingChanged(boolean recording) {
        recordingActive = recording;
        if (recording) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        refreshKeepAlive();
    }

    private void onBusyChanged(boolean busy) {
        busyActive = busy;
        refreshKeepAlive();
    }

    /** Keeps the app alive (Foreground Service + WakeLock) while either
     *  recording or a long export/save is running. The service is only
     *  stopped when BOTH are done. While exporting (and not recording) the
     *  notification reads "Đang xuất file…". */
    private void refreshKeepAlive() {
        if (recordingActive || busyActive) {
            boolean serviceStarted = false;
            try {
                Intent svc = new Intent(this, RecordingService.class);
                if (busyActive && !recordingActive) {
                    svc.putExtra("label", "Đang xuất file…");
                }
                if (Build.VERSION.SDK_INT >= 26) {
                    startForegroundService(svc);
                } else {
                    startService(svc);
                }
                serviceStarted = true;
            } catch (Exception e) {
                serviceStarted = false;
            }
            if (!serviceStarted) {
                // Fallback: hold a wake lock from the Activity itself.
                acquireActivityWakeLock();
            } else {
                releaseActivityWakeLock();
            }
        } else {
            try { stopService(new Intent(this, RecordingService.class)); } catch (Exception ignored) { }
            releaseActivityWakeLock();
        }
    }

    private void acquireActivityWakeLock() {
        try {
            if (activityWakeLock != null && activityWakeLock.isHeld()) return;
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return;
            activityWakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "NaRecord:recording-activity");
            activityWakeLock.setReferenceCounted(false);
            activityWakeLock.acquire(4L * 60L * 60L * 1000L);
        } catch (Exception ignored) { }
    }

    private void releaseActivityWakeLock() {
        try {
            if (activityWakeLock != null && activityWakeLock.isHeld()) activityWakeLock.release();
        } catch (Exception ignored) { }
        activityWakeLock = null;
    }

    private void showInfoDialog(final String title, final String message) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                try {
                    AlertDialog.Builder b = new AlertDialog.Builder(MainActivity.this);
                    b.setTitle(title);
                    b.setMessage(message);
                    b.setPositiveButton("OK", null);
                    b.show();
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
                }
            }
        });
    }

    private String queryDisplayName(Uri uri) {
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return c.getString(idx);
            }
        } catch (Exception ignored) { }
        finally { if (c != null) c.close(); }
        return null;
    }

    private String shortMsg(Exception e) {
        String m = e.getMessage();
        if (m == null || m.trim().length() == 0) m = e.getClass().getSimpleName();
        if (m.length() > 120) m = m.substring(0, 120);
        return m;
    }

    private void showSaveDialog(final boolean ok, final String path, final String err) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                try {
                    AlertDialog.Builder b = new AlertDialog.Builder(MainActivity.this);
                    if (ok) {
                        b.setTitle("Đã lưu file");
                        b.setMessage("Đã lưu vào " + path
                                + "\n\nMở app Tệp / My Files, vào đúng thư mục trên để xem và nghe lại.");
                    } else {
                        b.setTitle("Lưu file thất bại");
                        b.setMessage(err + "\n\nThử lại, hoặc kiểm tra bộ nhớ máy còn trống.");
                    }
                    b.setPositiveButton("OK", null);
                    b.show();
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this,
                            ok ? ("Đã lưu: " + path) : ("Lưu lỗi: " + err),
                            Toast.LENGTH_LONG).show();
                }
            }
        });
    }

    /** Saves the exported file. Since 1.5 the default target is Music/thuam
     *  via the Audio collection (the Files collection forbids the Music
     *  primary directory — that was the 1.4 "Primary directory Music not
     *  allowed" failure). Falls back to Download/thuam via the Downloads
     *  collection. Returns the path actually saved, to show the user. */
    private String saveAudio(String name, byte[] data) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            Exception lastErr = null;
            // 1) Preferred: Audio collection -> Music/thuam
            try {
                insertViaMediaStore(
                        MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                        "Music/Filethuam", name, data);
                return "Music/Filethuam/" + name;
            } catch (Exception e) {
                lastErr = e;
            }
            // 2) Fallback: Downloads collection -> Download/thuam
            try {
                insertViaMediaStore(
                        MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                        "Download/Filethuam", name, data);
                return "Download/Filethuam/" + name;
            } catch (Exception e) {
                lastErr = e;
            }
            throw lastErr;
        } else {
            // Android 9 and below: direct File API, Music/thuam first.
            try {
                writePublicFile(Environment.DIRECTORY_MUSIC, "Filethuam", name, data);
                return "Music/Filethuam/" + name;
            } catch (Exception e) {
                writePublicFile(Environment.DIRECTORY_DOWNLOADS, "Filethuam", name, data);
                return "Download/Filethuam/" + name;
            }
        }
    }

    private void writePublicFile(String baseType, String subDir, String name, byte[] data)
            throws Exception {
        File dir = new File(Environment.getExternalStoragePublicDirectory(baseType), subDir);
        if (!dir.exists() && !dir.mkdirs()) {
            throw new Exception("Không tạo được thư mục " + baseType + "/" + subDir);
        }
        File f = new File(dir, name);
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write(data);
            fos.flush();
        } finally {
            fos.close();
        }
        if (f.length() != data.length) {
            throw new Exception("Kiểm chứng thất bại: kích thước file không khớp");
        }
    }

    private void insertViaMediaStore(Uri collection, String relPath, String name, byte[] data)
            throws Exception {
        ContentResolver cr = getContentResolver();
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        cv.put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(name));
        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, relPath);
        cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = cr.insert(collection, cv);
        if (uri == null) throw new Exception("MediaStore insert null (" + relPath + ")");
        try {
            OutputStream os = cr.openOutputStream(uri);
            if (os == null) throw new Exception("Không mở được stream ghi (" + relPath + ")");
            try {
                os.write(data);
                os.flush();
            } finally {
                os.close();
            }
            cv.clear();
            cv.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, cv, null, null);
            verifyReadable(uri, data.length);
        } catch (Exception e) {
            // Remove the pending ghost entry so no empty file is left behind.
            try { cr.delete(uri, null, null); } catch (Exception ignored) { }
            throw e;
        }
    }

    /** Closes and discards any in-progress chunked session. Caller must hold chunkLock. */
    private void closeChunkLocked() {
        try { if (chunkOut != null) chunkOut.close(); } catch (Exception ignored) { }
        chunkOut = null;
        try { if (chunkTempFile != null) chunkTempFile.delete(); } catch (Exception ignored) { }
        chunkTempFile = null;
        chunkName = null;
        chunkMime = null;
        chunkRelDir = null;
        chunkBytesWritten = 0L;
    }

    /** Flushes a chunked export to disk before it is published. A successful
     *  JavaScript call is not enough: the complete byte count must exist in
     *  the temp file, otherwise a power loss or full cache could create a
     *  misleading "saved" result. Caller must hold chunkLock. */
    private File finishChunkLocked() throws Exception {
        if (chunkTempFile == null || chunkOut == null) {
            throw new Exception("Chưa mở phiên ghi (beginFile)");
        }
        try {
            chunkOut.flush();
            chunkOut.getFD().sync();
        } finally {
            try { chunkOut.close(); } finally { chunkOut = null; }
        }
        if (chunkBytesWritten <= 0L) {
            throw new Exception("Bản xuất rỗng — không lưu file");
        }
        if (!chunkTempFile.isFile() || chunkTempFile.length() != chunkBytesWritten) {
            throw new Exception("Kiểm chứng dữ liệu xuất thất bại (thiếu byte khi ghi tạm)");
        }
        return chunkTempFile;
    }

    /** Copies the streamed temp file to its final location, same policy as
     *  saveAudio but streaming (64KB at a time): Audio collection ->
     *  Music/thuam preferred, Downloads collection -> Download/thuam
     *  fallback. Returns the path actually saved. */
    private String saveStreamToFinal(String name, String mime, File src) throws Exception {
        // Project files (.thuam) are NOT audio: since 1.10 they are routed
        // to the Downloads collection instead of the Audio table. Writing
        // them through MediaStore.Audio with mime application/octet-stream
        // made them invisible in Samsung My Files even though the write
        // succeeded ("saved but no .thuam file anywhere").
        if (name.toLowerCase().endsWith(".thuam")) {
            return saveProjectStreamToFinal(name, mime, src);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            Exception lastErr = null;
            try {
                insertStreamViaMediaStore(
                        MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                        "Music/Filethuam", name, mime, src);
                return "Music/Filethuam/" + name;
            } catch (Exception e) {
                lastErr = e;
            }
            try {
                insertStreamViaMediaStore(
                        MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                        "Download/Filethuam", name, mime, src);
                return "Download/Filethuam/" + name;
            } catch (Exception e) {
                lastErr = e;
            }
            throw lastErr;
        } else {
            try {
                writePublicFileStream(Environment.DIRECTORY_MUSIC, "Filethuam", name, src);
                return "Music/Filethuam/" + name;
            } catch (Exception e) {
                writePublicFileStream(Environment.DIRECTORY_DOWNLOADS, "Filethuam", name, src);
                return "Download/Filethuam/" + name;
            }
        }
    }

    /** Destination routing for project files (.thuam). These are plain
     *  data files, not music, so they must live where Android shows
     *  generic files: Downloads collection -> Download/thuam (visible in
     *  My Files -> Downloads), falling back to the Files collection ->
     *  Documents/thuam. insertStreamViaMediaStore verifies every write by
     *  reading it back. Returns the path actually saved. */
    private String saveProjectStreamToFinal(String name, String mime, File src) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            Exception lastErr = null;
            try {
                insertStreamViaMediaStore(
                        MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                        "Documents/duan", name, mime, src);
                return "Documents/duan/" + name;
            } catch (Exception e) {
                lastErr = e;
            }
            try {
                insertStreamViaMediaStore(
                        MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                        "Download/duan", name, mime, src);
                return "Download/duan/" + name;
            } catch (Exception e) {
                lastErr = e;
            }
            throw lastErr;
        } else {
            // Android 9 trở xuống: ghi trực tiếp vào thư mục công cộng.
            try {
                writePublicFileStream(Environment.DIRECTORY_DOCUMENTS, "duan", name, src);
                return "Documents/duan/" + name;
            } catch (Exception e) {
                writePublicFileStream(Environment.DIRECTORY_DOWNLOADS, "duan", name, src);
                return "Download/duan/" + name;
            }
        }
    }

    /** Like saveStreamToFinal, but the destination is a caller-chosen
     *  relative directory (e.g. "Music/thuam/NaRecord-Data/<projectId>").
     *  A "Music..." directory goes to the Audio collection (with the
     *  read-back verification in insertStreamViaMediaStore); on failure the
     *  same tree is retried under Download/... via the Downloads
     *  collection. Returns {actualRelativePathWithName, fullContentUri}. */
    private String[] saveStreamToFinalAt(String name, String mime, File src, String relDir)
            throws Exception {
        String dir = sanitizeRelDir(relDir);
        boolean music = dir.equals("Music") || dir.startsWith("Music/");
        boolean documents = dir.equals("Documents") || dir.startsWith("Documents/");
        if (Build.VERSION.SDK_INT >= 29) {
            Exception lastErr = null;
            if (music) {
                try {
                    Uri uri = insertStreamViaMediaStore(
                            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                            dir, name, mime, src);
                    return new String[]{dir + "/" + name, uri.toString()};
                } catch (Exception e) {
                    lastErr = e;
                }
                String fbDir = "Download" + dir.substring("Music".length());
                try {
                    Uri uri = insertStreamViaMediaStore(
                            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                            fbDir, name, mime, src);
                    return new String[]{fbDir + "/" + name, uri.toString()};
                } catch (Exception e) {
                    lastErr = e;
                }
            } else {
                try {
                    Uri collection = documents
                            ? MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                            : MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
                    Uri uri = insertStreamViaMediaStore(
                            collection,
                            dir, name, mime, src);
                    return new String[]{dir + "/" + name, uri.toString()};
                } catch (Exception e) {
                    lastErr = e;
                }
                try {
                    Uri uri = insertStreamViaMediaStore(
                            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                            "Download/duan", name, mime, src);
                    return new String[]{"Download/duan/" + name, uri.toString()};
                } catch (Exception e) {
                    lastErr = e;
                }
            }
            throw lastErr;
        } else {
            // Android 9 and below: direct File API under public storage.
            String baseType = music ? Environment.DIRECTORY_MUSIC
                    : (documents ? Environment.DIRECTORY_DOCUMENTS : Environment.DIRECTORY_DOWNLOADS);
            String sub = dir.contains("/") ? dir.substring(dir.indexOf('/') + 1) : "";
            try {
                File dest = writePublicFileStream(baseType, sub, name, src);
                if (src.length() > 0 && dest.length() == 0) {
                    throw new Exception("Kiểm chứng thất bại: file vừa ghi rỗng");
                }
                return new String[]{dir + "/" + name, Uri.fromFile(dest).toString()};
            } catch (Exception e) {
                String fbDir = music ? ("Download" + dir.substring("Music".length()))
                        : "Download/duan";
                String fbSub = fbDir.contains("/") ? fbDir.substring(fbDir.indexOf('/') + 1) : "";
                File dest = writePublicFileStream(Environment.DIRECTORY_DOWNLOADS, fbSub, name, src);
                return new String[]{fbDir + "/" + name, Uri.fromFile(dest).toString()};
            }
        }
    }

    /** Inserts the streamed file into a MediaStore collection and VERIFIES
     *  the result by reading it back through the returned URI. If the file
     *  cannot be read back (the 1.8-era "saved successfully but no file"
     *  symptom), the entry is deleted and an exception is thrown so the
     *  caller can fall back to the next location. Returns the content URI. */
    private Uri insertStreamViaMediaStore(Uri collection, String relPath, String name,
                                          String mime, File src) throws Exception {
        ContentResolver cr = getContentResolver();
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        cv.put(MediaStore.MediaColumns.MIME_TYPE,
                (mime != null && mime.length() > 0) ? mime : mimeOf(name));
        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, relPath);
        cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = cr.insert(collection, cv);
        if (uri == null) throw new Exception("MediaStore insert null (" + relPath + ")");
        try {
            OutputStream os = cr.openOutputStream(uri);
            if (os == null) throw new Exception("Không mở được stream ghi (" + relPath + ")");
            try {
                FileInputStream fis = new FileInputStream(src);
                try {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = fis.read(buf)) > 0) os.write(buf, 0, n);
                } finally {
                    fis.close();
                }
                os.flush();
            } finally {
                os.close();
            }
            cv.clear();
            cv.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, cv, null, null);
        } catch (Exception e) {
            try { cr.delete(uri, null, null); } catch (Exception ignored) { }
            throw e;
        }
        // Verify the complete file through its own URI, otherwise report
        // failure (and drop the entry) instead of a phantom success.
        try {
            verifyReadable(uri, src.length());
        } catch (Exception e) {
            try { cr.delete(uri, null, null); } catch (Exception ignored) { }
            throw e;
        }
        return uri;
    }

    private File writePublicFileStream(String baseType, String subDir, String name, File src)
            throws Exception {
        File dir = new File(Environment.getExternalStoragePublicDirectory(baseType), subDir);
        if (!dir.exists() && !dir.mkdirs()) {
            throw new Exception("Không tạo được thư mục " + baseType + "/" + subDir);
        }
        File dest = new File(dir, name);
        FileInputStream fis = new FileInputStream(src);
        try {
            FileOutputStream fos = new FileOutputStream(dest);
            try {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = fis.read(buf)) > 0) fos.write(buf, 0, n);
                fos.flush();
            } finally {
                fos.close();
            }
        } finally {
            fis.close();
        }
        if (dest.length() != src.length()) {
            throw new Exception("Kiểm chứng thất bại: kích thước file không khớp");
        }
        return dest;
    }

    private String mimeOf(String name) {
        String l = name.toLowerCase();
        if (l.endsWith(".mp3")) return "audio/mpeg";
        if (l.endsWith(".thuam")) return "application/octet-stream";
        if (l.endsWith(".wav")) return "audio/x-wav";
        if (l.endsWith(".m4a")) return "audio/mp4";
        return "application/octet-stream";
    }

    private void toast(final String msg) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
            }
        });
    }

    // ---------------- Activity ----------------
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Android 15 enforces edge-to-edge for targetSdk 35. The editor has
        // its own sticky header, so let the framework reserve the status-bar
        // inset instead of drawing the project controls underneath it.
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(true);
        }

        requestNeededPermissions();

        int port;
        try {
            startServer();
            port = serverSocket.getLocalPort();
        } catch (Exception e) {
            Toast.makeText(this, "Lỗi khởi động server nội bộ: " + e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }

        webView = new WebView(this);
        rootView = new FrameLayout(this);
        rootView.setBackgroundColor(0xFF141219);
        rootView.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(rootView);

        // On Android 15, targetSdk 35 apps are rendered edge-to-edge even
        // when the old decor-fit flag is set. Give the WebView the real system
        // insets so HTML never starts behind the status or navigation icons.
        // Padding đặt trên khung bao ngoài (WebView bỏ qua padding của chính nó), nên nội dung web
        // luôn nằm dưới thanh trạng thái và trên thanh điều hướng; bàn phím cũng đẩy nội dung lên.
        if (Build.VERSION.SDK_INT >= 30) {
            rootView.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    android.graphics.Insets bars = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
                    v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
                    return WindowInsets.CONSUMED;
                }
            });
            rootView.requestApplyInsets();
        }

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        // The editor is served only from the app's loopback server. It reads
        // picked documents through the explicit AndroidFiles bridge, so raw
        // file:// access is unnecessary and should stay disabled.
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        if (Build.VERSION.SDK_INT >= 21) {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        }

        webView.addJavascriptInterface(new SaveBridge(), "AndroidSave");
        webView.addJavascriptInterface(new RecordBridge(), "AndroidRecord");
        webView.addJavascriptInterface(new FilesBridge(), "AndroidFiles");
        webView.addJavascriptInterface(new RecoveryBridge(), "AndroidRecovery");
        webView.addJavascriptInterface(new UiBridge(), "AndroidUi");
        webView.setDownloadListener(new android.webkit.DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent,
                                        String contentDisposition, String mimeType,
                                        long contentLength) {
                try {
                    if (url != null && url.startsWith("blob:")) {
                        String fname = "ban-xuat.wav";
                        if (contentDisposition != null) {
                            java.util.regex.Matcher m = java.util.regex.Pattern
                                    .compile("filename=\"?([^\";]+)\"?")
                                    .matcher(contentDisposition);
                            if (m.find()) {
                                String cand = m.group(1).trim()
                                        .replaceAll("[\\\\/:*?\"<>|']", "_");
                                if (cand.length() > 0) fname = cand;
                            }
                        }
                        String js = "(function(){"
                                + "fetch('" + url + "').then(function(r){return r.blob();})"
                                + ".then(function(b){var fr=new FileReader();"
                                + "fr.onload=function(){try{AndroidSave.saveFile('" + fname
                                + "', String(fr.result));}catch(e){}};"
                                + "fr.readAsDataURL(b);}).catch(function(e){});"
                                + "})();";
                        webView.evaluateJavascript(js, null);
                    }
                    // data:/http(s): bỏ qua an toàn (app chỉ xuất blob:)
                } catch (Exception ignored) { }
            }
        });
        webView.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, String url) {
                // JavaScript bridges are intentionally available only to the
                // bundled editor. Never let an external page inherit them.
                return url == null || !url.startsWith("http://127.0.0.1:");
            }

            @Override public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (url == null || !url.startsWith("http://127.0.0.1:")) return;
                view.evaluateJavascript(DOWNLOAD_PATCH_JS, null);
                view.evaluateJavascript(RECORDER_PATCH_JS, null);
                view.evaluateJavascript(STUDIO_MOBILE_POLISH_JS, null);
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        boolean wantsAudio = false;
                        for (String r : request.getResources()) {
                            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) wantsAudio = true;
                        }
                        if (!wantsAudio) { request.deny(); return; }
                        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                                == PackageManager.PERMISSION_GRANTED) {
                            request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                        } else {
                            pendingPermRequest = request;
                            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_PERMS);
                        }
                    }
                });
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                // Ask for a persistable read grant so project files can
                // re-open this location after the app restarts (v5 core).
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                // Respect the page's accept types: a pure-audio input keeps
                // "audio/*", but anything else (e.g. ".thuam" project files,
                // or an empty/unknown accept) must open "*/*" — forcing
                // "audio/*" greyed out .thuam files so projects could not
                // even be selected (1.9 bug).
                String type = "*/*";
                try {
                    String[] accepts = params.getAcceptTypes();
                    boolean sawAudio = false;
                    boolean sawOther = false;
                    if (accepts != null) {
                        for (String a : accepts) {
                            if (a == null) continue;
                            String t = a.trim().toLowerCase();
                            if (t.length() == 0) continue;
                            if (t.startsWith("audio")) sawAudio = true;
                            else sawOther = true;
                        }
                    }
                    if (sawAudio && !sawOther) type = "audio/*";
                } catch (Exception ignored) { }
                intent.setType(type);
                try {
                    startActivityForResult(intent, REQ_FILE_CHOOSER);
                } catch (Exception e) {
                    fileCallback = null;
                    callback.onReceiveValue(null);
                    return false;
                }
                return true;
            }
        });

        webView.loadUrl("http://127.0.0.1:" + port + "/index.html");
    }

    private void requestNeededPermissions() {
        java.util.ArrayList<String> perms = new java.util.ArrayList<String>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT < 29
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!perms.isEmpty()) {
            requestPermissions(perms.toArray(new String[0]), REQ_PERMS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS && pendingPermRequest != null) {
            boolean granted = false;
            for (int i = 0; i < permissions.length; i++) {
                if (Manifest.permission.RECORD_AUDIO.equals(permissions[i])
                        && grantResults[i] == PackageManager.PERMISSION_GRANTED) granted = true;
            }
            if (granted) {
                pendingPermRequest.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
            } else {
                pendingPermRequest.deny();
            }
            pendingPermRequest = null;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE_CHOOSER && fileCallback != null) {
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                results = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
            }
            if (results != null && results.length > 0) {
                // Remember this pick (URI + display name) for AndroidFiles,
                // and persist the read grant where the provider allows it,
                // so projects can reload the file from its location later.
                synchronized (lastPicked) {
                    lastPicked.clear();
                    for (Uri u : results) {
                        if (u == null) continue;
                        try {
                            getContentResolver().takePersistableUriPermission(u,
                                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        } catch (Exception ignored) { }
                        String nm = queryDisplayName(u);
                        if (nm == null || nm.trim().length() == 0) {
                            String seg = u.getLastPathSegment();
                            nm = (seg != null) ? seg : u.toString();
                        }
                        lastPicked.add(new String[]{u.toString(), nm});
                    }
                }
            }
            fileCallback.onReceiveValue(results);
            fileCallback = null;
        }
        if (requestCode == REQ_CREATE_DOC) {
            final byte[] bytes = pendingPickerBytes;
            final String name = pendingPickerName;
            pendingPickerBytes = null;
            pendingPickerName = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null && bytes != null) {
                final Uri uri = data.getData();
                new Thread(new Runnable() {
                    @Override public void run() {
                        try {
                            OutputStream os = getContentResolver().openOutputStream(uri, "w");
                            if (os == null) throw new Exception("Không mở được file đích");
                            try {
                                os.write(bytes);
                                os.flush();
                            } finally {
                                try { os.close(); } catch (Exception ignored) { }
                            }
                            verifyReadable(uri, bytes.length);
                            String shown = queryDisplayName(uri);
                            if (shown == null || shown.trim().length() == 0) shown = name;
                            showInfoDialog("Đã lưu file", "Đã lưu file: " + shown);
                        } catch (final Exception e) {
                            showInfoDialog("Lưu file thất bại",
                                    "Lỗi khi ghi file: " + shortMsg(e));
                        }
                    }
                }).start();
            } else {
                toast("Đã hủy lưu");
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        try { stopService(new Intent(this, RecordingService.class)); } catch (Exception ignored) { }
        synchronized (readLock) { closeReadLocked(); }
        synchronized (recoveryLock) {
            if (recoveryOut != null) {
                try { recoveryOut.getFD().sync(); } catch (Exception ignored) { }
                try { recoveryOut.close(); } catch (Exception ignored) { }
                recoveryOut = null;
            }
        }
        releaseActivityWakeLock();
        serverRunning = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) { }
        if (webView != null) webView.destroy();
        super.onDestroy();
    }

    // Mobile Studio polish: keep the detailed editor, but make timeline editing
    // more comfortable on a phone (larger touch targets and calmer icons).
    private static final String STUDIO_MOBILE_POLISH_JS =
        "(function(){\n"
        + "if(document.getElementById('studio-mobile-polish')) return;\n"
        + "var s=document.createElement('style'); s.id='studio-mobile-polish';\n"
        + "s.textContent='@media(max-width:600px){"
        + ":root{--hdrw:104px;--rowh:70px}.wrap{padding-left:10px;padding-right:10px}"
        + ".topbar-in{padding-left:10px;padding-right:10px}.tabs{overflow-x:auto;justify-content:flex-start}"
        + ".tabbtn{flex:0 0 auto;min-width:86px;padding-left:12px;padding-right:12px}"
        + ".card{padding:12px;border-radius:16px}.createbar{gap:8px}.quickbtn,#createLayerBtn,.filebtn{min-height:48px}"
        + ".choice{min-height:72px;padding:10px}.choice .ci{font-size:1.2rem}.choice .ct{font-size:.94rem}"
        + ".tl-scroll{padding-bottom:8px}.thead-col{padding:9px 8px}.tname{font-size:.84rem}.armbtn,.msbtn{min-height:32px;font-size:.72rem}"
        + ".thandle{width:34px;font-size:1rem}.clip{top:7px;bottom:7px;border-radius:10px}.cliplabel{left:38px;max-width:calc(100% - 76px)}"
        + ".zbtn{min-height:44px;padding-left:13px;padding-right:13px}.detail{padding:14px}.dbtn{min-height:44px;padding:9px 13px}"
        + ".dock{padding-left:8px;padding-right:8px}.dock-in{padding:6px 10px 10px;margin-bottom:7px;border-radius:16px}.transport{gap:7px}.tbtn{width:44px;height:44px;font-size:1rem}"
        + "#recBtn{min-height:48px;padding-left:14px;padding-right:14px}.timebox{font-size:.78rem}.presets{gap:7px}.preset{min-height:44px;font-size:.8rem}"
        + "}'; document.head.appendChild(s);\n"
        + "})();";

    // Patch: route blob: downloads (exported WAV) to the AndroidSave bridge.
    // Injected after every onPageFinished; window.__apkSavePatched prevents duplicates.
    private static final String DOWNLOAD_PATCH_JS =
        "(function(){\n"
        + "if (window.__apkSavePatched) return; window.__apkSavePatched = true;\n"
        + "var blobs = {};\n"
        + "var origCreate = URL.createObjectURL.bind(URL);\n"
        + "URL.createObjectURL = function(obj){ var u = origCreate(obj); try{ if (obj instanceof Blob) blobs[u] = obj; }catch(e){} return u; };\n"
        + "function sendBlob(blob, name){\n"
        + "  var fr = new FileReader();\n"
        + "  fr.onload = function(){ try{ AndroidSave.saveFile(name, String(fr.result)); }catch(e){} };\n"
        + "  fr.readAsDataURL(blob);\n"
        + "}\n"
        + "function saveViaBridge(a){\n"
        + "  var href = a.href || '';\n"
        + "  if (href.indexOf('blob:') !== 0 || !a.hasAttribute('download')) return false;\n"
        + "  var name = a.getAttribute('download') || 'file.wav';\n"
        + "  var blob = blobs[href];\n"
        + "  if (blob) { sendBlob(blob, name); return true; }\n"
        + "  // Blob created before patch ran: fetch the blob: URL to recover it.\n"
        + "  fetch(href).then(function(r){ return r.blob(); }).then(function(b){ sendBlob(b, name); }).catch(function(e){});\n"
        + "  return true;\n"
        + "}\n"
        + "var origClick = HTMLAnchorElement.prototype.click;\n"
        + "HTMLAnchorElement.prototype.click = function(){ if (saveViaBridge(this)) return; return origClick.apply(this, arguments); };\n"
        + "document.addEventListener('click', function(e){\n"
        + "  var el = e.target;\n"
        + "  var a = el && el.closest ? el.closest('a') : null;\n"
        + "  if (a && saveViaBridge(a)) { e.preventDefault(); e.stopImmediatePropagation(); e.stopPropagation(); }\n"
        + "}, true);\n"
        + "})();";

    // Patch: notify the AndroidRecord bridge when MediaRecorder starts/stops,
    // so the Activity can run RecordingService (foreground) + keep CPU awake
    // while recording — recording must survive the screen turning off.
    // Guarded by window.__apkRecPatched against duplicate injection.
    private static final String RECORDER_PATCH_JS =
        "(function(){\n"
        + "if (window.__apkRecPatched) return; window.__apkRecPatched = true;\n"
        + "if (typeof MediaRecorder === 'undefined' || !window.AndroidRecord) return;\n"
        + "var active = 0;\n"
        + "function notify(){ try{ AndroidRecord.setRecording(active > 0); }catch(e){} }\n"
        + "var origStart = MediaRecorder.prototype.start;\n"
        + "var origStop = MediaRecorder.prototype.stop;\n"
        + "MediaRecorder.prototype.start = function(){\n"
        + "  var r = origStart.apply(this, arguments);\n"
        + "  active++; if (active === 1) notify();\n"
        + "  return r;\n"
        + "};\n"
        + "MediaRecorder.prototype.stop = function(){\n"
        + "  var r;\n"
        + "  try { r = origStop.apply(this, arguments); }\n"
        + "  finally { if (active > 0) active--; if (active === 0) notify(); }\n"
        + "  return r;\n"
        + "};\n"
        + "})();";
}
