package com.riosyaifullah.tgdrive;

import android.app.DownloadManager;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.JsResult;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final String DRIVE_URL = "https://riosyaifullah.pythonanywhere.com";
    private static final int CHUNK_SIZE = 12; // Aman untuk HP RAM kecil & worker PythonAnywhere
    private static final long CHUNK_DELAY_MS = 900L;

    private WebView webView;
    private ValueCallback<Uri[]> webFilePathCallback;

    private final List<Uri> pendingQueue = new ArrayList<>();
    private final ExecutorService uploadExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile boolean isUploadingQueue = false;
    private volatile boolean cancelQueue = false;
    private String activeFolderId = "";

    private final ActivityResultLauncher<Intent> bulkQueuePickerLauncher =
            registerForActivityResult(
                    new ActivityResultContracts.StartActivityForResult(),
                    result -> {
                        if (result.getResultCode() != RESULT_OK || result.getData() == null) {
                            return;
                        }
                        Intent data = result.getData();
                        int added = 0;

                        if (data.getClipData() != null) {
                            int count = data.getClipData().getItemCount();
                            for (int i = 0; i < count; i++) {
                                Uri uri = data.getClipData().getItemAt(i).getUri();
                                if (uri != null) {
                                    pendingQueue.add(uri);
                                    added++;
                                }
                            }
                        } else if (data.getData() != null) {
                            pendingQueue.add(data.getData());
                            added = 1;
                        }

                        notifyJsQueueStatus("queued", added, 0, pendingQueue.size(), "Antrean siap.");
                        Toast.makeText(
                                this,
                                "Masuk antrean: " + added + " file (total: " + pendingQueue.size() + ")",
                                Toast.LENGTH_SHORT
                        ).show();
                    }
            );

    private final ActivityResultLauncher<Intent> webFileChooserLauncher =
            registerForActivityResult(
                    new ActivityResultContracts.StartActivityForResult(),
                    result -> {
                        ValueCallback<Uri[]> cb = webFilePathCallback;
                        webFilePathCallback = null;
                        if (cb == null) return;

                        Uri[] results = null;
                        try {
                            if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                                Intent data = result.getData();
                                if (data.getClipData() != null) {
                                    int count = data.getClipData().getItemCount();
                                    results = new Uri[count];
                                    for (int i = 0; i < count; i++) {
                                        results[i] = data.getClipData().getItemAt(i).getUri();
                                    }
                                } else if (data.getData() != null) {
                                    results = new Uri[]{data.getData()};
                                }
                            }
                        } catch (Throwable ignored) {
                            results = null;
                        }
                        cb.onReceiveValue(results);
                    }
            );

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        webView = findViewById(R.id.webview);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);

        // Otomatis mengikuti lebar layar HP & nonaktifkan zoom
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setTextZoom(100);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);

        webView.setInitialScale(0);
        webView.setOverScrollMode(WebView.OVER_SCROLL_NEVER);

        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);
        cookieManager.setAcceptThirdPartyCookies(webView, true);

        webView.addJavascriptInterface(new NativeUploaderBridge(), "AndroidUploader");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                if (url.startsWith(DRIVE_URL)) {
                    return false;
                }
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                return true;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(
                    WebView webView,
                    ValueCallback<Uri[]> filePathCallback,
                    FileChooserParams fileChooserParams
            ) {
                if (webFilePathCallback != null) {
                    try {
                        webFilePathCallback.onReceiveValue(null);
                    } catch (Throwable ignored) {
                    }
                    webFilePathCallback = null;
                }
                webFilePathCallback = filePathCallback;

                Intent intent = fileChooserParams.createIntent();
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    webFileChooserLauncher.launch(intent);
                } catch (Exception e) {
                    ValueCallback<Uri[]> cb = webFilePathCallback;
                    webFilePathCallback = null;
                    if (cb != null) cb.onReceiveValue(null);
                    return false;
                }
                return true;
            }

            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton("OK", (d, w) -> result.confirm())
                        .setCancelable(false)
                        .show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton("Ya, Hapus", (d, w) -> result.confirm())
                        .setNegativeButton("Batal", (d, w) -> result.cancel())
                        .setCancelable(false)
                        .show();
                return true;
            }
        });

        webView.setDownloadListener((url, userAgent, contentDisposition, mimetype, contentLength) -> {
            if (url.startsWith("blob:")) {
                Toast.makeText(this, "Unduhan ZIP sedang diproses di browser.", Toast.LENGTH_SHORT).show();
                return;
            }
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            req.setMimeType(mimetype);
            String cookies = CookieManager.getInstance().getCookie(url);
            if (cookies != null) req.addRequestHeader("Cookie", cookies);
            req.addRequestHeader("User-Agent", userAgent);
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "tg_drive_download");
            DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
            if (dm != null) {
                dm.enqueue(req);
                Toast.makeText(this, "Mengunduh ke folder Downloads...", Toast.LENGTH_SHORT).show();
            }
        });

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack();
                } else {
                    finish();
                }
            }
        });

        webView.loadUrl(DRIVE_URL);
    }

    private void openBulkPicker(String folderId) {
        this.activeFolderId = folderId == null ? "" : folderId;
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.setType("image/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        bulkQueuePickerLauncher.launch(Intent.createChooser(intent, "Pilih foto (4.500+ boleh)"));
    }

    private void startQueueUpload(String folderId) {
        if (isUploadingQueue) {
            Toast.makeText(this, "Antrean upload sedang berjalan.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (pendingQueue.isEmpty()) {
            Toast.makeText(this, "Antrean masih kosong.", Toast.LENGTH_SHORT).show();
            return;
        }

        this.activeFolderId = folderId == null ? "" : folderId;
        isUploadingQueue = true;
        cancelQueue = false;

        uploadExecutor.execute(() -> {
            int totalInitial = pendingQueue.size();
            int uploadedOk = 0;
            int chunkNo = 0;

            String cookies = CookieManager.getInstance().getCookie(DRIVE_URL);

            while (!pendingQueue.isEmpty() && !cancelQueue) {
                chunkNo++;
                int take = Math.min(CHUNK_SIZE, pendingQueue.size());
                List<Uri> batch = new ArrayList<>(pendingQueue.subList(0, take));

                final int currentRemaining = pendingQueue.size();
                final int currentUploaded = uploadedOk;
                final int currentChunk = chunkNo;
                notifyJsQueueStatus(
                        "uploading",
                        totalInitial,
                        currentUploaded,
                        currentRemaining,
                        "Chunk #" + currentChunk + " (" + take + " file)..."
                );

                boolean ok = postBatchToServer(DRIVE_URL + "/upload-batch", cookies, activeFolderId, batch);
                if (!ok) {
                    // Retry 1x setelah jeda singkat
                    try {
                        Thread.sleep(2000L);
                    } catch (InterruptedException ignored) {
                    }
                    ok = postBatchToServer(DRIVE_URL + "/upload-batch", cookies, activeFolderId, batch);
                }

                if (ok) {
                    pendingQueue.subList(0, take).clear();
                    uploadedOk += take;
                    notifyJsQueueStatus(
                            "uploading",
                            totalInitial,
                            uploadedOk,
                            pendingQueue.size(),
                            "Terkirim " + uploadedOk + " / " + totalInitial
                    );
                } else {
                    notifyJsQueueStatus(
                            "error",
                            totalInitial,
                            uploadedOk,
                            pendingQueue.size(),
                            "Gagal di chunk #" + currentChunk + ". Sisa " + pendingQueue.size() + " file tetap di antrean."
                    );
                    break;
                }

                if (!pendingQueue.isEmpty() && !cancelQueue) {
                    try {
                        Thread.sleep(CHUNK_DELAY_MS);
                    } catch (InterruptedException ignored) {
                    }
                }
            }

            isUploadingQueue = false;
            final int finalUploaded = uploadedOk;
            final int finalRemaining = pendingQueue.size();
            mainHandler.post(() -> {
                if (finalRemaining == 0 && finalUploaded > 0) {
                    Toast.makeText(this, "Selesai upload " + finalUploaded + " file!", Toast.LENGTH_LONG).show();
                    webView.reload();
                }
            });
        });
    }

    private boolean postBatchToServer(String endpoint, String cookies, String folderId, List<Uri> batch) {
        String boundary = "----TGDriveBoundary" + System.currentTimeMillis();
        String lineEnd = "\r\n";
        String twoHyphens = "--";

        HttpURLConnection conn = null;
        try {
            URL url = new URL(endpoint);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(25000);
            conn.setReadTimeout(90000);
            conn.setDoOutput(true);
            conn.setDoInput(true);
            conn.setUseCaches(false);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Connection", "Keep-Alive");
            conn.setRequestProperty("X-Requested-With", "XMLHttpRequest");
            if (cookies != null && !cookies.isEmpty()) {
                conn.setRequestProperty("Cookie", cookies);
            }
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);

            DataOutputStream dos = new DataOutputStream(conn.getOutputStream());

            // Field folder_id
            dos.writeBytes(twoHyphens + boundary + lineEnd);
            dos.writeBytes("Content-Disposition: form-data; name=\"folder_id\"" + lineEnd + lineEnd);
            dos.writeBytes(folderId + lineEnd);

            ContentResolver resolver = getContentResolver();
            int sentInBatch = 0;

            for (Uri uri : batch) {
                String fileName = queryDisplayName(resolver, uri);
                if (fileName == null || fileName.isEmpty()) {
                    fileName = "photo_" + System.currentTimeMillis() + ".jpg";
                }
                String mime = resolver.getType(uri);
                if (mime == null) mime = "image/jpeg";

                byte[] bytes = readUriBytes(resolver, uri);
                if (bytes == null || bytes.length == 0) continue;

                dos.writeBytes(twoHyphens + boundary + lineEnd);
                dos.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"" + fileName.replace("\"", "_") + "\"" + lineEnd);
                dos.writeBytes("Content-Type: " + mime + lineEnd + lineEnd);
                dos.write(bytes);
                dos.writeBytes(lineEnd);
                sentInBatch++;
            }

            if (sentInBatch == 0) {
                dos.flush();
                dos.close();
                return false;
            }

            dos.writeBytes(twoHyphens + boundary + twoHyphens + lineEnd);
            dos.flush();
            dos.close();

            int code = conn.getResponseCode();
            return code >= 200 && code < 300;
        } catch (Throwable t) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private String queryDisplayName(ContentResolver resolver, Uri uri) {
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return cursor.getString(idx);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private byte[] readUriBytes(ContentResolver resolver, Uri uri) {
        try (InputStream is = resolver.openInputStream(uri);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            if (is == null) return null;
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    private void notifyJsQueueStatus(String state, int total, int uploaded, int remaining, String message) {
        String safeMsg = message.replace("\\", "\\\\").replace("'", "\\'");
        mainHandler.post(() -> {
            if (webView != null) {
                String js = "window.onNativeQueueStatus && window.onNativeQueueStatus('"
                        + state + "'," + total + "," + uploaded + "," + remaining + ",'" + safeMsg + "');";
                webView.evaluateJavascript(js, null);
            }
        });
    }

    @Override
    protected void onDestroy() {
        cancelQueue = true;
        uploadExecutor.shutdownNow();
        super.onDestroy();
    }

    private class NativeUploaderBridge {
        @JavascriptInterface
        public void pickFiles(String folderId) {
            mainHandler.post(() -> openBulkPicker(folderId));
        }

        @JavascriptInterface
        public void startUpload(String folderId) {
            startQueueUpload(folderId);
        }

        @JavascriptInterface
        public void cancelUpload() {
            cancelQueue = true;
        }

        @JavascriptInterface
        public void clearQueue() {
            if (!isUploadingQueue) {
                pendingQueue.clear();
                notifyJsQueueStatus("idle", 0, 0, 0, "Antrean dikosongkan.");
            }
        }
    }
}
