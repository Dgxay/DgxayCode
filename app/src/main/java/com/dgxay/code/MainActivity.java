package com.dgxay.code;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 单 Activity 容器：WebView 复用 Desktop 版渲染层，UI 与交互基本一致；
 * 移动端适配（抽屉侧栏、安全区、触控、返回键、软键盘）由 assets/renderer/mobile.css
 * 与 mobile.js 完成，原生侧负责桥接、Shizuku、目录选择器、文件打开与系统栏。
 */
public class MainActivity extends Activity implements Bridge.Host {
    private static final String TAG = "DgxayCode";
    private static final String APP_HOST = "appassets.androidplatform.net";
    private static final int REQ_PICK = 1001;
    private static final int REQ_SKILL = 1002;

    private WebView webView;
    private Bridge bridge;
    private DgxayApp app;
    private String pendingPickerCallId = null;
    private String pendingSkillCallId = null;
    private ShizukuManager.StatusListener shizukuListener;
    private boolean destroyed = false;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        app = (DgxayApp) getApplication();
        app.store.ensureDir();

        Window window = getWindow();
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#191A1C"));
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setTextZoom(100);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);

        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            try {
                WebView.setWebContentsDebuggingEnabled(true);
            } catch (Throwable ignored) {
            }
        }

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri != null && APP_HOST.equals(uri.getHost())) {
                    return serveAsset(uri);
                }
                return null;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri == null) return false;
                String scheme = uri.getScheme() == null ? "" : uri.getScheme();
                if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                    if (APP_HOST.equals(uri.getHost())) return false;
                    FileOpener.openUrl(MainActivity.this, uri.toString());
                    return true;
                }
                return false;
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage message) {
                if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
                    Log.d(TAG, "[renderer] " + message.message() + " (" + message.sourceId() + ":" + message.lineNumber() + ")");
                }
                return true;
            }
        });

        bridge = new Bridge(this, this, app);
        webView.addJavascriptInterface(bridge, "AndroidBridge");
        bridge.attachWebView(webView);

        shizukuListener = status -> {
            if (bridge != null) bridge.emitShizukuStatus(status);
        };
        app.fs.addListener(shizukuListener);

        applySystemBarsTheme(currentThemePreference());
        webView.loadUrl("https://" + APP_HOST + "/renderer/index.html");
    }

    private String currentThemePreference() {
        try {
            JSONObject config = app.store.readConfig();
            JSONObject ui = config.optJSONObject("ui");
            return ui == null ? "dark" : ui.optString("theme", "dark");
        } catch (Exception e) {
            return "dark";
        }
    }

    private WebResourceResponse serveAsset(Uri uri) {
        String path = uri.getPath();
        if (path == null || path.isEmpty() || "/".equals(path)) path = "/renderer/index.html";
        while (path.startsWith("/")) path = path.substring(1);
        if (path.contains("..")) return notFound();
        if (path.isEmpty()) path = "renderer/index.html";
        String mime = mimeOfAsset(path);
        boolean textual = mime.startsWith("text/") || mime.contains("json") || mime.contains("javascript") || mime.contains("xml");
        try {
            InputStream stream = getAssets().open(path);
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-cache, no-store, must-revalidate");
            headers.put("Pragma", "no-cache");
            headers.put("Access-Control-Allow-Origin", "*");
            return new WebResourceResponse(mime, textual ? "utf-8" : null, 200, "OK", headers, stream);
        } catch (IOException e) {
            return notFound();
        }
    }

    private static WebResourceResponse notFound() {
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-cache");
        byte[] body = "Not Found".getBytes(StandardCharsets.UTF_8);
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", headers, new ByteArrayInputStream(body));
    }

    private static String mimeOfAsset(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html";
        if (lower.endsWith(".css")) return "text/css";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "text/javascript";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".ttf")) return "font/ttf";
        if (lower.endsWith(".otf")) return "font/otf";
        if (lower.endsWith(".woff2")) return "font/woff2";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".ico")) return "image/x-icon";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".txt") || lower.endsWith(".md")) return "text/plain";
        return "application/octet-stream";
    }

    /* ------------------------------ Bridge.Host ------------------------------ */

    @Override
    public void launchDirectoryPicker(String callId, String startPath, boolean selectMode) {
        if (selectMode) pendingPickerCallId = callId;
        Intent intent = new Intent(this, DirectoryPickerActivity.class);
        intent.putExtra("startPath", startPath == null || startPath.isEmpty() ? "/sdcard" : startPath);
        intent.putExtra("selectMode", selectMode);
        runOnUiThread(() -> {
            try {
                startActivityForResult(intent, REQ_PICK);
            } catch (Exception e) {
                if (selectMode && callId != null) bridge.reject(callId, e.getMessage() == null ? "无法打开目录选择器" : e.getMessage());
            }
        });
    }

    @Override
    public void launchOpenPath(String callId, String target) {
        if (target == null || target.isEmpty()) {
            bridge.resolve(callId, "invalid");
            return;
        }
        if (FileOpener.isHttpUrl(target)) {
            FileOpener.openUrl(this, target);
            bridge.resolve(callId, "");
            return;
        }
        if (!app.fs.isGranted() && !app.fs.isAppPath(target)) {
            // 未授权 Shizuku 时打开目录浏览器，由其中的「授权 Shizuku」完成一次授权
            launchDirectoryPicker(null, target, false);
            bridge.resolve(callId, "");
            return;
        }
        boolean isDir = false;
        try {
            isDir = app.fs.isDirectory(target);
        } catch (Exception e) {
            File file = new File(target);
            isDir = file.isDirectory();
        }
        if (isDir) {
            launchDirectoryPicker(null, target, false);
            bridge.resolve(callId, "");
            return;
        }
        FileOpener.openPathAsync(this, app.fs, target, error -> bridge.resolve(callId, error == null ? "" : error));
    }

    @Override
    public void launchShizukuRequest(String callId) {
        runOnUiThread(() -> {
            try {
                app.fs.requestPermission();
                bridge.resolve(callId, true);
            } catch (Exception e) {
                bridge.reject(callId, e.getMessage() == null ? "无法请求 Shizuku 授权" : e.getMessage());
            }
        });
    }

    @Override
    public void launchShizukuApp(String callId) {
        runOnUiThread(() -> {
            try {
                Intent launch = getPackageManager().getLaunchIntentForPackage(ShizukuManager.SHIZUKU_PACKAGE);
                if (launch != null) {
                    startActivity(launch);
                } else {
                    FileOpener.openUrl(this, "https://shizuku.rikka.app/guide/setup/");
                }
                bridge.resolve(callId, true);
            } catch (Exception e) {
                bridge.reject(callId, e.getMessage() == null ? "无法打开 Shizuku" : e.getMessage());
            }
        });
    }

    @Override
    public void launchShizukuDownload(String callId) {
        FileOpener.openUrl(this, "https://github.com/RikkaApps/Shizuku/releases");
        bridge.resolve(callId, true);
    }

    @Override
    public void launchSkillImport(String callId) {
        pendingSkillCallId = callId;
        runOnUiThread(() -> {
            try {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                startActivityForResult(intent, REQ_SKILL);
            } catch (Exception e) {
                pendingSkillCallId = null;
                bridge.reject(callId, e.getMessage() == null ? "无法打开文件选择器" : e.getMessage());
            }
        });
    }

    @Override
    public void applySystemBarsTheme(String theme) {
        runOnUiThread(() -> {
            boolean dark;
            if ("light".equals(theme)) dark = false;
            else if ("dark".equals(theme)) dark = true;
            else {
                int mode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
                dark = mode == Configuration.UI_MODE_NIGHT_YES;
            }
            int color = Color.parseColor(dark ? "#191A1C" : "#FCFCFC");
            Window window = getWindow();
            window.setStatusBarColor(color);
            window.setNavigationBarColor(color);
            if (webView != null) webView.setBackgroundColor(color);
            View decor = window.getDecorView();
            int flags = decor.getSystemUiVisibility();
            if (dark) {
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            } else {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            decor.setSystemUiVisibility(flags);
        });
    }

    @Override
    public void closeApp() {
        runOnUiThread(this::finishAndRemoveTask);
    }

    /* ------------------------------ 生命周期 ------------------------------ */

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK) {
            String callId = pendingPickerCallId;
            pendingPickerCallId = null;
            if (callId == null) return;
            if (resultCode == RESULT_OK && data != null) {
                String path = data.getStringExtra("path");
                bridge.resolve(callId, path == null ? JSONObject.NULL : path);
            } else {
                bridge.resolve(callId, JSONObject.NULL);
            }
        } else if (requestCode == REQ_SKILL) {
            final String callId = pendingSkillCallId;
            pendingSkillCallId = null;
            if (callId == null) return;
            if (resultCode != RESULT_OK || data == null) {
                bridge.resolve(callId, 0);
                return;
            }
            final Intent resultData = data;
            new Thread(() -> {
                int imported = 0;
                try {
                    java.util.List<Uri> uris = new java.util.ArrayList<>();
                    if (resultData.getData() != null) uris.add(resultData.getData());
                    android.content.ClipData clip = resultData.getClipData();
                    if (clip != null) {
                        for (int i = 0; i < clip.getItemCount(); i++) uris.add(clip.getItemAt(i).getUri());
                    }
                    java.io.File skillsDir = app.store.getSkillsDir();
                    if (!skillsDir.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        skillsDir.mkdirs();
                    }
                    for (Uri uri : uris) {
                        String name = "skill.md";
                        try (android.database.Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
                            if (cursor != null && cursor.moveToFirst()) {
                                int idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                                if (idx >= 0) {
                                    String display = cursor.getString(idx);
                                    if (display != null && !display.trim().isEmpty()) name = display.trim();
                                }
                            }
                        } catch (Exception ignored) {
                        }
                        name = name.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
                        if (!name.toLowerCase(java.util.Locale.ROOT).endsWith(".md")) name += ".md";
                        try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                            if (in == null) continue;
                            byte[] dataBytes = in.readAllBytes();
                            if (dataBytes.length > 1024 * 1024) continue;
                            java.io.File target = new java.io.File(skillsDir, name);
                            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(target)) {
                                fos.write(dataBytes);
                            }
                            imported++;
                        } catch (Exception ignored) {
                        }
                    }
                } catch (Exception ignored) {
                }
                bridge.resolve(callId, imported);
            }, "skill-import").start();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        boolean dark = (newConfig.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        if (bridge != null) {
            JSONObject payload = new JSONObject();
            try {
                payload.put("dark", dark);
            } catch (Exception ignored) {
            }
            bridge.emit("theme:system", payload);
        }
        applySystemBarsTheme(currentThemePreference());
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (webView == null) {
            super.onBackPressed();
            return;
        }
        webView.evaluateJavascript("(window.__dcbMobileBack && window.__dcbMobileBack()) ? 'true' : 'false'", new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String value) {
                boolean consumed = value != null && value.contains("true");
                if (!consumed && !destroyed) {
                    MainActivity.super.onBackPressed();
                }
            }
        });
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (app != null && shizukuListener != null) app.fs.removeListener(shizukuListener);
        if (bridge != null) bridge.shutdown();
        if (webView != null) {
            try {
                webView.removeJavascriptInterface("AndroidBridge");
                webView.loadUrl("about:blank");
                webView.destroy();
            } catch (Throwable ignored) {
            }
            webView = null;
        }
        super.onDestroy();
    }
}
