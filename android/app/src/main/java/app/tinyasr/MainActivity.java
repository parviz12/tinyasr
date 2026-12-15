package app.tinyasr;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.ClipData;
import android.database.Cursor;
import android.provider.OpenableColumns;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import android.content.ContentValues;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Base64;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.PermissionRequest;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.core.app.ActivityCompat;

import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import fi.iki.elonen.NanoHTTPD;

public class MainActivity extends Activity {
    private static final int PORT = 18765;
    private static final int REQ_AUDIO = 41;
    private static final int REQ_FILE = 42;
    private static final int REQ_NATIVE_FILE = 43;
    private WebView webView;
    private LocalServer server;
    private ValueCallback<Uri[]> fileCallback;
    private PermissionRequest pendingWebPermission;
    private final ExecutorService nativeExecutor = Executors.newSingleThreadExecutor();
    private volatile NativeFileTranscriber activeNativeTranscriber;
    private final NativeBatchGate nativeBatchGate = new NativeBatchGate();

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
        }
        webView = new WebView(this);
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(false);

        webView.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (!"127.0.0.1".equals(u.getHost()) || u.getPort() != PORT) return super.shouldInterceptRequest(view, request);
                try {
                    String path = u.getPath();
                    if (path == null || path.equals("/")) path = "/web/index.html";
                    if (path.equals("/web") || path.equals("/web/")) path = "/web/index.html";
                    String assetPath = path.startsWith("/") ? path.substring(1) : path;
                    InputStream stream = getAssets().open(assetPath);
                    String mime = mimeType(assetPath);
                    Map<String, String> headers = new HashMap<>();
                    headers.put("Cross-Origin-Opener-Policy", "same-origin");
                    headers.put("Cross-Origin-Embedder-Policy", "require-corp");
                    headers.put("Cross-Origin-Resource-Policy", "same-origin");
                    headers.put("Cache-Control", "no-store");
                    return new WebResourceResponse(mime, "UTF-8", 200, "OK", headers, stream);
                } catch (IOException e) {
                    return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                            Collections.singletonMap("Cross-Origin-Resource-Policy", "same-origin"),
                            new java.io.ByteArrayInputStream("Not found".getBytes()));
                }
            }
        });

        webView.addJavascriptInterface(new ImeBridge(), "AndroidIme");

        webView.setWebChromeClient(new WebChromeClient() {
            @Override public void onPermissionRequest(PermissionRequest request) {
                boolean audio = false;
                for (String resource : request.getResources()) {
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) audio = true;
                }
                if (!audio) { request.deny(); return; }
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                } else {
                    pendingWebPermission = request;
                    ActivityCompat.requestPermissions(MainActivity.this,
                            new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
                }
            }

            @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent intent = params.createIntent();
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try { startActivityForResult(intent, REQ_FILE); }
                catch (Exception e) { fileCallback = null; callback.onReceiveValue(null); return false; }
                return true;
            }
        });

        try {
            server = new LocalServer();
            server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
            String page = "http://127.0.0.1:" + PORT + "/web/index.html";
            if (getIntent().getBooleanExtra("ime_mode", false)) page += "?ime=1";
            webView.loadUrl(page);
        } catch (IOException e) {
            Toast.makeText(this, "Could not start offline engine: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQ_AUDIO && pendingWebPermission != null) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED)
                pendingWebPermission.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
            else pendingWebPermission.deny();
            pendingWebPermission = null;
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE && fileCallback != null) {
            Uri[] result = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
            fileCallback.onReceiveValue(result);
            fileCallback = null;
        } else if (requestCode == REQ_NATIVE_FILE) {
            if (resultCode != RESULT_OK || data == null) {
                evalJs("window.onNativeFilesSelected && window.onNativeFilesSelected([])");
                return;
            }
            JSONArray files = new JSONArray();
            try {
                ClipData clip = data.getClipData();
                if (clip != null) {
                    for (int i = 0; i < clip.getItemCount(); i++) addNativeUri(files, clip.getItemAt(i).getUri(), data);
                } else if (data.getData() != null) {
                    addNativeUri(files, data.getData(), data);
                }
            } catch (Exception ignored) {}
            evalJs("window.onNativeFilesSelected && window.onNativeFilesSelected(" + files.toString() + ")");
        }
    }

    private void addNativeUri(JSONArray files, Uri uri, Intent data) throws Exception {
        if (uri == null) return;
        try {
            getContentResolver().takePersistableUriPermission(uri,
                    data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
        } catch (Exception ignored) {}
        String name = uri.getLastPathSegment() == null ? "audio" : uri.getLastPathSegment();
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int col = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (col >= 0 && cursor.getString(col) != null) name = cursor.getString(col);
            }
        }
        JSONObject item = new JSONObject();
        item.put("uri", uri.toString());
        item.put("name", name);
        files.put(item);
    }

    private void evalJs(String script) {
        runOnUiThread(() -> {
            WebView target = webView;
            if (target != null && !isFinishing() && (Build.VERSION.SDK_INT < 17 || !isDestroyed())) {
                try { target.evaluateJavascript(script, null); } catch (Exception ignored) {}
            }
        });
    }

    @Override public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    @Override protected void onDestroy() {
        nativeBatchGate.stop();
        NativeFileTranscriber current = activeNativeTranscriber;
        if (current != null) current.cancel();
        nativeExecutor.shutdownNow();
        WebView oldWebView = webView;
        webView = null;
        if (oldWebView != null) {
            try { oldWebView.stopLoading(); } catch (Exception ignored) {}
            try { oldWebView.removeJavascriptInterface("AndroidIme"); } catch (Exception ignored) {}
            try { oldWebView.destroy(); } catch (Exception ignored) {}
        }
        if (server != null) server.stop();
        super.onDestroy();
    }

    public class ImeBridge {
        @JavascriptInterface public void pickNativeFiles() {
            runOnUiThread(() -> {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "video/*"});
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                try { startActivityForResult(intent, REQ_NATIVE_FILE); }
                catch (Exception e) { evalJs("window.onNativeFilesSelected && window.onNativeFilesSelected([])"); }
            });
        }
        @JavascriptInterface public long beginNativeBatch() {
            return nativeBatchGate.beginBatch();
        }
        @JavascriptInterface public void transcribeNative(String uriText, String language, long batchToken) {
            if (uriText == null || uriText.isEmpty()) return;
            try {
                nativeExecutor.execute(() -> {
                if (isFinishing() || (Build.VERSION.SDK_INT >= 17 && isDestroyed())) return;
                if (!nativeBatchGate.isCurrent(batchToken)) {
                    evalJs("window.onNativeAsrSkipped && window.onNativeAsrSkipped(" + batchToken + ")");
                    return;
                }
                NativeFileTranscriber transcriber = new NativeFileTranscriber(MainActivity.this, new NativeFileTranscriber.Listener() {
                    @Override public void onEvent(String json) {
                        evalJs("window.onNativeAsrMessage && window.onNativeAsrMessage('events'," + JSONObject.quote(json == null ? "[]" : json) + ")");
                    }
                    @Override public void onProgress(int percent) {
                        evalJs("window.onNativeAsrMessage && window.onNativeAsrMessage('progress'," + percent + ")");
                    }
                    @Override public void onStage(String stage) {
                        evalJs("window.onNativeAsrMessage && window.onNativeAsrMessage('stage'," + JSONObject.quote(stage) + ")");
                    }
                    @Override public void onComplete(String finalJson) {
                        evalJs("window.onNativeAsrMessage && window.onNativeAsrMessage('complete'," + JSONObject.quote(finalJson == null ? "[]" : finalJson) + ")");
                    }
                    @Override public void onError(String message) {
                        evalJs("window.onNativeAsrMessage && window.onNativeAsrMessage('error'," + JSONObject.quote(message == null ? "Unknown error" : message) + ")");
                    }
                });
                activeNativeTranscriber = transcriber;
                if (!nativeBatchGate.isCurrent(batchToken)) transcriber.cancel();
                try {
                    transcriber.transcribe(Uri.parse(uriText), language);
                } finally {
                    if (activeNativeTranscriber == transcriber) activeNativeTranscriber = null;
                }
                });
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
                evalJs("window.onNativeAsrMessage && window.onNativeAsrMessage('error','Application is closing')");
            }
        }
        @JavascriptInterface public void stopNativeTranscription() {
            nativeBatchGate.stop();
            NativeFileTranscriber current = activeNativeTranscriber;
            if (current != null) current.cancel();
        }
        @JavascriptInterface public void setLanguage(String language) {
            if (language == null) return;
            String code = language.trim().toLowerCase();
            if (code.equals("fa") || code.equals("en") || code.equals("de") || code.equals("fr"))
                getSharedPreferences("tinyasr", MODE_PRIVATE).edit().putString("language", code).apply();
        }
        @JavascriptInterface public boolean saveOutput(String name, String mime, String content) {
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, name == null ? "transcript.txt" : name);
                values.put(MediaStore.Downloads.MIME_TYPE, mime == null ? "text/plain" : mime);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) values.put(MediaStore.Downloads.RELATIVE_PATH, "Download/TinyASR");
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) return false;
                try (java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (out == null) return false;
                    out.write((content == null ? "" : content).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    out.flush();
                }
                return true;
            } catch (Exception e) { return false; }
        }
        @JavascriptInterface public void commitText(String text) {
            runOnUiThread(() -> {
                TinyASRAccessibilityService.setPendingText(text);
                finish();
            });
        }
        @JavascriptInterface public void cancel() { runOnUiThread(() -> finish()); }
    }

    private static String mimeType(String path) {
        String p = path.toLowerCase();
        if (p.endsWith(".html")) return "text/html";
        if (p.endsWith(".js")) return "application/javascript";
        if (p.endsWith(".css")) return "text/css";
        if (p.endsWith(".wasm")) return "application/wasm";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".webmanifest") || p.endsWith(".json")) return "application/json";
        if (p.endsWith(".gz")) return "application/gzip";
        if (p.endsWith(".onnx")) return "application/octet-stream";
        return "application/octet-stream";
    }

    private class LocalServer extends NanoHTTPD {
        LocalServer() { super("127.0.0.1", PORT); }
        @Override public Response serve(IHTTPSession session) {
            String path = session.getUri();
            if (path == null || path.equals("/")) path = "/web/index.html";
            if (path.equals("/web") || path.equals("/web/")) path = "/web/index.html";
            try {
                InputStream stream = getAssets().open(path.substring(1));
                Response response = newFixedLengthResponse(Response.Status.OK, mimeType(path), stream, stream.available());
                response.addHeader("Cross-Origin-Opener-Policy", "same-origin");
                response.addHeader("Cross-Origin-Embedder-Policy", "require-corp");
                response.addHeader("Cross-Origin-Resource-Policy", "same-origin");
                response.addHeader("Cache-Control", "no-store");
                return response;
            } catch (IOException e) {
                return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found");
            }
        }
    }
}
