package com.piv2sticknodes.app;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebViewClient;
import java.io.ByteArrayInputStream;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.Toast;

import java.io.BufferedOutputStream;
import java.io.OutputStream;

/**
 * Reconstructed Android WebView host for the original APK assets.
 * Uses the Storage Access Framework and streams saved files in small chunks.
 */
public final class MainActivity extends Activity {
    private static final int REQUEST_PICK = 2101;
    private static final int REQUEST_SAVE = 2102;
    private static final int MAX_CHUNK_BASE64_CHARS = 96 * 1024;

    private final Object saveLock = new Object();
    private WebView webView;
    private ValueCallback<Uri[]> pendingFileChooser;
    private OutputStream pendingSaveStream;
    private String pendingSaveName;
    private String pendingSaveError;
    private boolean savePickerPending;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setDatabaseEnabled(false);
        settings.setSupportMultipleWindows(false);
        webView.addJavascriptInterface(new AndroidSave(), "AndroidSave");
        // The app needs a real https origin: ES modules, workers and WASM do not load from file://.
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (!"app.local".equals(uri.getHost())) return null;
                String path = uri.getPath() == null || uri.getPath().length() < 2 ? "index.html" : uri.getPath().substring(1);
                String ext = path.substring(path.lastIndexOf('.') + 1);
                String type = ext.equals("mjs") || ext.equals("js") ? "text/javascript" : ext.equals("wasm") ? "application/wasm"
                        : ext.equals("css") ? "text/css" : ext.equals("html") ? "text/html" : ext.equals("svg") ? "image/svg+xml"
                        : ext.equals("json") ? "application/json" : "application/octet-stream";
                try { return new WebResourceResponse(type, null, getAssets().open("www/" + path)); }
                catch (Exception e) { return new WebResourceResponse("text/plain", "utf-8", 404, "Not found", null, new ByteArrayInputStream(new byte[0])); }
            }
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !"app.local".equals(request.getUrl().getHost());
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view,
                                             ValueCallback<Uri[]> filePathCallback,
                                             FileChooserParams fileChooserParams) {
                if (pendingFileChooser != null) pendingFileChooser.onReceiveValue(null);
                pendingFileChooser = filePathCallback;
                Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                pick.setType("*/*");
                try {
                    startActivityForResult(pick, REQUEST_PICK);
                    return true;
                } catch (Exception e) {
                    pendingFileChooser = null;
                    filePathCallback.onReceiveValue(null);
                    Toast.makeText(MainActivity.this, "Could not open file picker: " + e.getMessage(), Toast.LENGTH_LONG).show();
                    return false;
                }
            }
        });
        setContentView(webView);
        webView.loadUrl("https://app.local/index.html");
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_PICK) {
            Uri uri = resultCode == RESULT_OK && data != null ? data.getData() : null;
            if (pendingFileChooser != null) {
                pendingFileChooser.onReceiveValue(uri == null ? null : new Uri[]{uri});
                pendingFileChooser = null;
            }
            return;
        }
        if (requestCode == REQUEST_SAVE) {
            Uri uri = resultCode == RESULT_OK && data != null ? data.getData() : null;
            if (uri == null) {
                clearPendingSave();
                notifySaveReady(false);
                return;
            }
            try {
                // "wt" truncates: with "w", overwriting a longer file can leave old bytes at the end.
                OutputStream raw = getContentResolver().openOutputStream(uri, "wt");
                if (raw == null) throw new IllegalStateException("The selected destination could not be opened.");
                OutputStream stream = new BufferedOutputStream(raw);
                synchronized (saveLock) {
                    pendingSaveStream = stream;
                    pendingSaveError = null;
                    savePickerPending = false;
                }
                notifySaveReady(true);
            } catch (Exception e) {
                clearPendingSave();
                Toast.makeText(this, "Could not save: " + e.getMessage(), Toast.LENGTH_LONG).show();
                notifySaveReady(false);
            }
        }
    }

    private void notifySaveReady(boolean ready) {
        if (webView == null) return;
        webView.post(() -> {
            if (webView != null) webView.evaluateJavascript("window.__onAndroidSaveReady(" + ready + ")", null);
        });
    }

    private void clearPendingSave() {
        synchronized (saveLock) {
            if (pendingSaveStream != null) {
                try { pendingSaveStream.close(); } catch (Exception ignored) { }
            }
            pendingSaveStream = null;
            pendingSaveName = null;
            pendingSaveError = null;
            savePickerPending = false;
        }
    }

    private final class AndroidSave {
        @JavascriptInterface
        public void requestSave(final String fileName) {
            runOnUiThread(() -> {
                final String saveName;
                synchronized (saveLock) {
                    if (savePickerPending || pendingSaveStream != null) {
                        Toast.makeText(MainActivity.this, "A save is already in progress.", Toast.LENGTH_SHORT).show();
                        notifySaveReady(false);
                        return;
                    }
                    pendingSaveName = fileName == null || fileName.trim().isEmpty() ? "animation.stknds" : fileName;
                    saveName = pendingSaveName;
                    pendingSaveError = null;
                    savePickerPending = true;
                }
                Intent create = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                create.addCategory(Intent.CATEGORY_OPENABLE);
                create.setType("application/octet-stream");
                create.putExtra(Intent.EXTRA_TITLE, saveName);
                try {
                    startActivityForResult(create, REQUEST_SAVE);
                } catch (Exception e) {
                    clearPendingSave();
                    Toast.makeText(MainActivity.this, "Could not open save dialog: " + e.getMessage(), Toast.LENGTH_LONG).show();
                    notifySaveReady(false);
                }
            });
        }

        @JavascriptInterface
        public boolean writeChunk(String base64) {
            if (base64 == null || base64.length() > MAX_CHUNK_BASE64_CHARS) return false;
            try {
                byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                synchronized (saveLock) {
                    if (pendingSaveStream == null || pendingSaveError != null) return false;
                    pendingSaveStream.write(bytes);
                }
                return true;
            } catch (Exception e) {
                synchronized (saveLock) { pendingSaveError = e.getMessage(); }
                return false;
            }
        }

        @JavascriptInterface
        public boolean finishSave() {
            String name;
            String error;
            synchronized (saveLock) {
                name = pendingSaveName;
                error = pendingSaveError;
                if (pendingSaveStream != null) {
                    try {
                        if (error == null) pendingSaveStream.flush();
                        pendingSaveStream.close();
                    } catch (Exception e) {
                        if (error == null) error = e.getMessage();
                    }
                } else if (error == null) {
                    error = "The destination stream is no longer available.";
                }
                pendingSaveStream = null;
                pendingSaveName = null;
                pendingSaveError = null;
                savePickerPending = false;
            }
            final String message = error == null ? "Saved " + name : "Could not save: " + error;
            runOnUiThread(() -> Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show());
            return error == null;
        }

        @JavascriptInterface
        public void cancelSave() {
            clearPendingSave();
        }
    }

    @Override
    public void onBackPressed() {
        moveTaskToBack(true); // keep unsaved work
    }

    @Override
    protected void onDestroy() {
        if (pendingFileChooser != null) pendingFileChooser.onReceiveValue(null);
        pendingFileChooser = null;
        clearPendingSave();
        if (webView != null) {
            webView.removeJavascriptInterface("AndroidSave");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
