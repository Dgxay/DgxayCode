package com.dgxay.code;

import android.content.Context;
import android.content.res.Configuration;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * WebView <-> 原生桥。JS 侧对应 assets/renderer/bridge.js 中的 window.dcb。
 * 方法名与 Desktop 版 preload.js / main.js 的 IPC 通道一一对应。
 */
public class Bridge {
    public interface Host {
        void launchDirectoryPicker(String callId, String startPath, boolean selectMode);

        void launchOpenPath(String callId, String target);

        void launchShizukuRequest(String callId);

        void launchShizukuApp(String callId);

        void launchShizukuDownload(String callId);

        void launchSkillImport(String callId);

        void applySystemBarsTheme(String theme);

        void closeApp();
    }

    private final Context context;
    private final Host host;
    private final DcbStore store;
    private final ShizukuManager fs;
    private final McpManager mcp;
    private final OAuthManager oauth;
    private final Skills skills;
    private final ChatEngine engine;
    private WebView webView;
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "bridge-" + System.nanoTime());
        t.setDaemon(true);
        return t;
    });

    private static final ChatEngine.EventSink SINK_PLACEHOLDER = null;

    public Bridge(Context context, Host host, DgxayApp app) {
        this.context = context;
        this.host = host;
        this.store = app.store;
        this.fs = app.fs;
        this.mcp = app.mcp;
        this.oauth = app.oauth;
        this.skills = app.skills;
        this.engine = new ChatEngine(store, fs, mcp, oauth, skills, this::emit);
    }

    public void attachWebView(WebView view) {
        this.webView = view;
        mcp.setNotifier(payload -> emit("mcp:event", payload));
    }

    public ChatEngine getEngine() {
        return engine;
    }

    public DcbStore getStore() {
        return store;
    }

    public ShizukuManager getFs() {
        return fs;
    }

    public void shutdown() {
        engine.shutdown();
        // 注意：不要在这里解绑 Shizuku UserService。
        // 目录选择等原生 Activity 可能仍在运行（如主 Activity 被系统回收/重建），
        // 共享的绑定应在应用进程存活期间保持，随进程结束自动释放。
        pool.shutdownNow();
    }

    /* ------------------------------ JS 回调 ------------------------------ */

    private static String jsQuote(String value) {
        String quoted = JSONObject.quote(value == null ? "" : value);
        return quoted.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
    }

    private void evalJs(String script) {
        WebView view = webView;
        if (view == null) return;
        view.post(() -> {
            try {
                view.evaluateJavascript(script, null);
            } catch (Throwable ignored) {
            }
        });
    }

    public void resolve(String callId, Object value) {
        String json;
        try {
            if (value == null || value == JSONObject.NULL) json = "null";
            else if (value instanceof JSONObject || value instanceof JSONArray || value instanceof Boolean || value instanceof Number) json = value.toString();
            else json = JSONObject.quote(String.valueOf(value));
        } catch (Exception e) {
            json = "null";
        }
        evalJs("window.__dcbResolve && window.__dcbResolve(" + jsQuote(callId) + ", JSON.parse(" + jsQuote(json) + "))");
    }

    public void reject(String callId, String message) {
        evalJs("window.__dcbReject && window.__dcbReject(" + jsQuote(callId) + ", " + jsQuote(message == null ? "操作失败" : message) + ")");
    }

    public void emit(String channel, JSONObject payload) {
        String json = payload == null ? "{}" : payload.toString();
        evalJs("window.__dcbEmit && window.__dcbEmit(" + jsQuote(channel) + ", JSON.parse(" + jsQuote(json) + "))");
    }

    public void emitShizukuStatus(JSONObject status) {
        emit("shizuku:event", status);
    }

    private boolean isDark() {
        int mode = context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mode == Configuration.UI_MODE_NIGHT_YES;
    }

    /* ------------------------------ JS 入口 ------------------------------ */

    @JavascriptInterface
    public void invoke(String callId, String method, String argsJson) {
        pool.execute(() -> {
            try {
                JSONArray argv;
                try {
                    String raw = argsJson == null || argsJson.isEmpty() || "null".equals(argsJson) ? "[]" : argsJson;
                    argv = new JSONArray(raw);
                } catch (Exception e) {
                    argv = new JSONArray();
                }
                Object a0 = argv.length() > 0 ? argv.opt(0) : null;
                Object a1 = argv.length() > 1 ? argv.opt(1) : null;
                handle(callId, method, argv, a0, a1);
            } catch (Throwable err) {
                String message = err.getMessage();
                if (message == null || message.isEmpty()) message = err.getClass().getSimpleName();
                reject(callId, message);
            }
        });
    }

    private static JSONObject asObject(Object value) {
        if (value instanceof JSONObject) return (JSONObject) value;
        if (value instanceof String) {
            try {
                return new JSONObject((String) value);
            } catch (Exception ignored) {
            }
        }
        return new JSONObject();
    }

    private static String asString(Object value, String fallback) {
        if (value == null || JSONObject.NULL.equals(value)) return fallback;
        return String.valueOf(value);
    }

    private void handle(String callId, String method, JSONArray argv, Object a0, Object a1) throws Exception {
        switch (method) {
            case "init": {
                JSONObject info = engine.initInfo(isDark());
                resolve(callId, info);
                return;
            }
            case "config:get":
                resolve(callId, store.readConfig());
                return;
            case "config:save":
                resolve(callId, store.saveConfig(asObject(a0)));
                return;
            case "config:reset":
                resolve(callId, store.resetConfig());
                return;
            case "config:openFolder":
                store.ensureDir();
                host.launchDirectoryPicker(callId, store.getDataDir().getAbsolutePath(), false);
                resolve(callId, "");
                return;
            case "chats:load":
                resolve(callId, store.loadChats());
                return;
            case "chats:save": {
                JSONArray chats = a0 instanceof JSONArray ? (JSONArray) a0 : new JSONArray();
                resolve(callId, store.saveChats(chats));
                return;
            }
            case "dialog:pickFolder": {
                String defaultPath = asString(a0, "");
                if (defaultPath.isEmpty()) {
                    JSONObject config = store.readConfig();
                    JSONObject work = config.optJSONObject("work");
                    if (work != null) defaultPath = work.optString("workspace", "");
                }
                if (defaultPath.isEmpty()) defaultPath = "/sdcard";
                host.launchDirectoryPicker(callId, defaultPath, true);
                return;
            }
            case "shell:openPath":
                host.launchOpenPath(callId, asString(a0, ""));
                return;
            case "shell:showItem": {
                String target = asString(a0, "");
                String folder = target;
                boolean targetIsDir = false;
                if (!target.isEmpty()) {
                    try {
                        targetIsDir = fs.isDirectory(target);
                    } catch (Exception e) {
                        targetIsDir = new java.io.File(target).isDirectory();
                    }
                }
                if (!target.isEmpty() && !targetIsDir) {
                    int idx = target.lastIndexOf('/');
                    folder = idx > 0 ? target.substring(0, idx) : "/sdcard";
                }
                host.launchDirectoryPicker(null, folder.isEmpty() ? "/sdcard" : folder, false);
                resolve(callId, true);
                return;
            }
            case "models:fetch":
                resolve(callId, engine.fetchModels(asObject(a0)));
                return;
            case "shortcut:status": {
                JSONObject out = new JSONObject();
                out.put("registered", false);
                out.put("accelerator", "");
                resolve(callId, out);
                return;
            }
            case "skills:list":
                resolve(callId, skills.listSkills());
                return;
            case "chat:compress":
                resolve(callId, engine.compressContext(asObject(a0)));
                return;
            case "chat:optimize-prompt":
                resolve(callId, engine.optimizePrompt(asObject(a0)));
                return;
            case "oauth:list":
                resolve(callId, oauth.listProviders());
                return;
            case "oauth:save-client": {
                JSONObject payload = asObject(a0);
                String provider = payload.optString("provider", "");
                resolve(callId, oauth.saveClient(provider, payload));
                return;
            }
            case "oauth:begin":
                resolve(callId, oauth.begin(asObject(a0)));
                return;
            case "oauth:wait":
                resolve(callId, oauth.waitForFlow(asString(a0, "")));
                return;
            case "oauth:complete": {
                JSONObject payload = asObject(a0);
                resolve(callId, oauth.complete(payload.optString("id", ""), payload.optString("code", "")));
                return;
            }
            case "oauth:cancel":
                resolve(callId, oauth.cancel(asString(a0, "")));
                return;
            case "oauth:disconnect":
                resolve(callId, oauth.disconnect(asString(a0, "")));
                return;
            case "terminal:run": {
                JSONObject payload = asObject(a0);
                String requestId = payload.optString("requestId", "term_" + System.currentTimeMillis());
                resolve(callId, engine.terminalRun(requestId, payload));
                return;
            }
            case "terminal:abort":
                resolve(callId, engine.terminalAbort(asString(a0, "")));
                return;
            case "mcp:list":
                resolve(callId, mcp.listServers());
                return;
            case "mcp:add":
                resolve(callId, mcp.addServer(asObject(a0)));
                return;
            case "mcp:remove": {
                mcp.removeServer(asString(a0, ""));
                resolve(callId, mcp.listServers());
                return;
            }
            case "mcp:start":
                resolve(callId, mcp.startServer(asString(a0, "")));
                return;
            case "mcp:stop": {
                mcp.stopServer(asString(a0, ""));
                resolve(callId, true);
                return;
            }
            case "mcp:logs":
                resolve(callId, mcp.logsOf(asString(a0, "")));
                return;
            case "chat:send": {
                JSONObject payload = asObject(a0);
                String requestId = payload.optString("requestId", "req_" + System.currentTimeMillis());
                resolve(callId, engine.chatSend(requestId, payload));
                return;
            }
            case "chat:abort":
                resolve(callId, engine.chatAbort(asString(a0, "")));
                return;
            case "permission:respond": {
                JSONObject payload = asObject(a0);
                resolve(callId, engine.respondPermission(payload.optString("id", ""), payload.optString("decision", "deny")));
                return;
            }
            case "window:minimize":
            case "window:toggle-maximize":
                resolve(callId, null);
                return;
            case "window:close":
                host.closeApp();
                resolve(callId, null);
                return;
            case "shizuku:status":
                resolve(callId, fs.status());
                return;
            case "shizuku:request":
                host.launchShizukuRequest(callId);
                return;
            case "shizuku:open-app":
                host.launchShizukuApp(callId);
                return;
            case "shizuku:open-download":
                host.launchShizukuDownload(callId);
                return;
            case "skills:import":
                host.launchSkillImport(callId);
                return;
            case "ui:setSystemBarsTheme":
                host.applySystemBarsTheme(asString(a0, "dark"));
                resolve(callId, null);
                return;
            case "ui:toast":
                resolve(callId, null);
                return;
            default:
                reject(callId, "未知桥接方法：" + method);
        }
    }
}
