package com.dgxay.code;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 账户 OAuth 连接（PKCE）：等价于 Desktop 版 src/main/oauth.js。
 * 回环回调使用本机 ServerSocket，授权在系统浏览器中完成；令牌使用 Android Keystore AES-GCM 加密保存。
 */
public class OAuthManager {
    private static final long FLOW_TIMEOUT = 5 * 60 * 1000L;
    private static final String KEY_ALIAS = "dgxay_dcb_oauth";
    private static final String[] PROVIDER_ORDER = {"openai", "anthropic", "xai", "google"};

    private static class Provider {
        String id, name, subtitle, authorizeUrl, tokenUrl, clientId, scopes;
        String redirectMode, redirectUri, callbackPath, tokenFormat, baseUrl, protocol, hint, userInfoUrl;
        int fixedPort;
        boolean publicClient, stateEqualsVerifier;
        JSONObject extraAuth = new JSONObject();
    }

    private static class Flow {
        String id, providerId, verifier, state, callbackPath, redirectUriTemplate, redirectUri = "";
        int fixedPort;
        JSONObject config;
        ServerSocket server;
        volatile boolean settled = false;
        ScheduledFuture<?> timer;
        final CompletableFuture<JSONObject> future = new CompletableFuture<>();
    }

    private final DcbStore store;
    private final Context appContext;
    private final Map<String, Provider> providers = new LinkedHashMap<>();
    private final Map<String, Flow> flows = new LinkedHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "oauth-timer");
        t.setDaemon(true);
        return t;
    });

    public OAuthManager(Context context, DcbStore store) {
        this.appContext = context.getApplicationContext();
        this.store = store;
        initProviders();
    }

    private Provider provider(String id, String name, String subtitle, String authorizeUrl, String tokenUrl, String clientId, String scopes, String redirectMode, String redirectUri, int fixedPort, String callbackPath, String tokenFormat, String baseUrl, String protocol, String hint, boolean publicClient) {
        Provider p = new Provider();
        p.id = id;
        p.name = name;
        p.subtitle = subtitle;
        p.authorizeUrl = authorizeUrl;
        p.tokenUrl = tokenUrl;
        p.clientId = clientId;
        p.scopes = scopes;
        p.redirectMode = redirectMode;
        p.redirectUri = redirectUri;
        p.fixedPort = fixedPort;
        p.callbackPath = callbackPath;
        p.tokenFormat = tokenFormat;
        p.baseUrl = baseUrl;
        p.protocol = protocol;
        p.hint = hint;
        p.publicClient = publicClient;
        return p;
    }

    private void initProviders() {
        Provider openai = provider("openai", "OpenAI", "ChatGPT / Codex 账户",
                "https://auth.openai.com/oauth/authorize", "https://auth.openai.com/oauth/token",
                "app_EMoamEEZ73f0CkXaXp7hrann", "openid profile email offline_access",
                "loopback", "http://localhost:1455/auth/callback", 1455, "/auth/callback", "form",
                "https://api.openai.com/v1", "openai",
                "使用 ChatGPT 订阅账户。若推理接口拒绝订阅令牌，请为该供应商改用 API Key。", true);
        try {
            openai.extraAuth.put("id_token_add_organizations", "true");
            openai.extraAuth.put("codex_cli_simplified_flow", "true");
            openai.extraAuth.put("originator", "dgxay_code");
        } catch (Exception ignored) {
        }
        providers.put("openai", openai);

        Provider anthropic = provider("anthropic", "Anthropic", "Claude 账户",
                "https://claude.ai/oauth/authorize", "https://console.anthropic.com/v1/oauth/token",
                "9d1c250a-e61b-44d9-88ed-5944d1962f5e", "org:create_api_key user:profile user:inference",
                "manual", "https://console.anthropic.com/oauth/code/callback", 0, "", "json",
                "https://api.anthropic.com", "anthropic",
                "浏览器授权后会显示一段授权码，复制回本窗口即可。官方可能限制订阅令牌用于第三方应用，推理失败时请改用 API Key。", true);
        anthropic.stateEqualsVerifier = true;
        try {
            anthropic.extraAuth.put("code", "true");
        } catch (Exception ignored) {
        }
        providers.put("anthropic", anthropic);

        providers.put("xai", provider("xai", "xAI", "SuperGrok / X Premium+",
                "https://auth.x.ai/oauth2/authorize", "https://auth.x.ai/oauth2/token",
                "b1a00492-073a-47ea-816f-4c329264a828", "openid profile email offline_access grok-cli:access api:access",
                "loopback", "", 0, "/callback", "form",
                "https://api.x.ai/v1", "openai",
                "需要 SuperGrok 或 X Premium+。xAI 可能对 OAuth 推理接口做套餐限制，返回 403 时请改用 API Key。", true));

        Provider google = provider("google", "Google", "Gemini API 账户",
                "https://accounts.google.com/o/oauth2/v2/auth", "https://oauth2.googleapis.com/token",
                "", "openid email profile https://www.googleapis.com/auth/generative-language.retriever",
                "loopback", "", 0, "/callback", "form",
                "https://generativelanguage.googleapis.com/v1beta/openai", "openai",
                "需要先在 Google Cloud Console 创建「桌面应用」OAuth 客户端，并启用 Generative Language API。", false);
        google.userInfoUrl = "https://openidconnect.googleapis.com/v1/userinfo";
        try {
            google.extraAuth.put("access_type", "offline");
            google.extraAuth.put("prompt", "consent");
            google.extraAuth.put("include_granted_scopes", "true");
        } catch (Exception ignored) {
        }
        providers.put("google", google);
    }

    /* ------------------------------ 令牌加解密 ------------------------------ */

    private SecretKey getOrCreateKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias(KEY_ALIAS)) {
            KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            kg.init(new KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());
            kg.generateKey();
        }
        return (SecretKey) ks.getKey(KEY_ALIAS, null);
    }

    private JSONObject encodeConnection(JSONObject connection) throws Exception {
        String json = connection.toString();
        try {
            SecretKey key = getOrCreateKey();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key);
            byte[] iv = cipher.getIV();
            byte[] encrypted = cipher.doFinal(json.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            JSONObject out = new JSONObject();
            out.put("enc", true);
            out.put("data", Base64.encodeToString(combined, Base64.NO_WRAP));
            return out;
        } catch (Exception e) {
            JSONObject out = new JSONObject();
            out.put("enc", false);
            out.put("data", Base64.encodeToString(json.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
            return out;
        }
    }

    private JSONObject decodeConnection(Object rawObj) {
        if (!(rawObj instanceof JSONObject)) return null;
        JSONObject raw = (JSONObject) rawObj;
        try {
            String json;
            byte[] data = Base64.decode(raw.optString("data", ""), Base64.DEFAULT);
            if (raw.optBoolean("enc", false)) {
                SecretKey key = getOrCreateKey();
                if (data.length < 13) return null;
                byte[] iv = new byte[12];
                byte[] ct = new byte[data.length - 12];
                System.arraycopy(data, 0, iv, 0, 12);
                System.arraycopy(data, 12, ct, 0, ct.length);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
                json = new String(cipher.doFinal(ct), StandardCharsets.UTF_8);
            } else {
                json = new String(data, StandardCharsets.UTF_8);
            }
            JSONObject parsed = new JSONObject(json);
            return parsed;
        } catch (Exception e) {
            return null;
        }
    }

    /* ------------------------------ 配置与列表 ------------------------------ */

    private JSONObject clientConfig(String id, JSONObject storeData) throws Exception {
        Provider def = providers.get(id);
        if (def == null) throw new IOException("不支持的 OAuth 供应商");
        JSONObject saved = storeData.optJSONObject("clients") != null ? storeData.optJSONObject("clients").optJSONObject(id) : null;
        if (saved == null) saved = new JSONObject();
        JSONObject config = new JSONObject();
        config.put("id", id);
        config.put("name", def.name);
        config.put("authorizeUrl", pick(saved, "authorizeUrl", def.authorizeUrl));
        config.put("tokenUrl", pick(saved, "tokenUrl", def.tokenUrl));
        config.put("clientId", pick(saved, "clientId", def.clientId));
        config.put("clientSecret", saved.optString("clientSecret", ""));
        config.put("scopes", pick(saved, "scopes", def.scopes));
        config.put("redirectUri", "manual".equals(def.redirectMode) ? pick(saved, "redirectUri", def.redirectUri) : "");
        config.put("hint", def.hint);
        config.put("baseUrl", def.baseUrl);
        config.put("protocol", def.protocol);
        config.put("tokenFormat", def.tokenFormat);
        config.put("publicClient", def.publicClient);
        return config;
    }

    private static String pick(JSONObject saved, String key, String fallback) {
        if (saved != null) {
            String value = saved.optString(key, "");
            if (!value.trim().isEmpty()) return value.trim();
        }
        return fallback == null ? "" : fallback;
    }

    private JSONObject connectionSummary(String id, JSONObject connection) throws Exception {
        if (connection == null) return null;
        JSONObject out = new JSONObject();
        out.put("provider", id);
        out.put("account", connection.optString("account", ""));
        long expiresAt = connection.optLong("expiresAt", 0);
        out.put("expiresAt", expiresAt);
        out.put("expired", expiresAt > 0 && System.currentTimeMillis() > expiresAt - 30000);
        out.put("connectedAt", connection.optLong("connectedAt", 0));
        out.put("canRefresh", !connection.optString("refreshToken", "").isEmpty());
        return out;
    }

    public JSONArray listProviders() {
        JSONArray out = new JSONArray();
        JSONObject storeData = store.readOAuthStore();
        JSONObject connections = storeData.optJSONObject("connections");
        for (String id : PROVIDER_ORDER) {
            Provider def = providers.get(id);
            try {
                JSONObject config = clientConfig(id, storeData);
                JSONObject item = new JSONObject();
                item.put("id", id);
                item.put("name", def.name);
                item.put("subtitle", def.subtitle);
                item.put("hint", def.hint);
                item.put("redirectMode", def.redirectMode);
                String redirectUri = config.optString("redirectUri", "");
                if (redirectUri.isEmpty() && "loopback".equals(def.redirectMode)) redirectUri = "由系统分配回环端口";
                item.put("redirectUri", redirectUri);
                item.put("scopes", config.optString("scopes", ""));
                item.put("authorizeUrl", config.optString("authorizeUrl", ""));
                item.put("tokenUrl", config.optString("tokenUrl", ""));
                item.put("clientId", config.optString("clientId", ""));
                item.put("hasSecret", !config.optString("clientSecret", "").isEmpty());
                item.put("publicClient", def.publicClient);
                item.put("baseUrl", def.baseUrl);
                item.put("protocol", def.protocol);
                JSONObject conn = connections != null ? decodeConnection(connections.opt(id)) : null;
                JSONObject summary = connectionSummary(id, conn);
                item.put("connection", summary == null ? JSONObject.NULL : summary);
                out.put(item);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    public JSONObject saveClient(String id, JSONObject patch) throws Exception {
        Provider def = providers.get(id);
        if (def == null) throw new IOException("不支持的 OAuth 供应商");
        if (patch == null) patch = new JSONObject();
        JSONObject storeData = store.readOAuthStore();
        JSONObject clients = storeData.optJSONObject("clients");
        if (clients == null) {
            clients = new JSONObject();
            storeData.put("clients", clients);
        }
        JSONObject current = clients.optJSONObject(id);
        JSONObject next = current == null ? new JSONObject() : DcbStore.deepCopy(current);
        for (String key : new String[]{"authorizeUrl", "tokenUrl", "clientId", "scopes", "redirectUri"}) {
            if (patch.has(key) && patch.opt(key) instanceof String) {
                String value = patch.optString(key, "").trim();
                if (!value.isEmpty()) next.put(key, value);
                else next.remove(key);
            }
        }
        if (patch.has("clientSecret") && patch.opt("clientSecret") instanceof String) {
            String secret = patch.optString("clientSecret", "").trim();
            if (!secret.isEmpty()) next.put("clientSecret", secret);
            else if (patch.optBoolean("clearSecret", false)) next.remove("clientSecret");
        }
        String authUrl = next.optString("authorizeUrl", "");
        if (!authUrl.isEmpty() && !authUrl.matches("(?i)^https?://.*")) throw new IOException("授权端点必须以 http:// 或 https:// 开头");
        String tokenUrl = next.optString("tokenUrl", "");
        if (!tokenUrl.isEmpty() && !tokenUrl.matches("(?i)^https?://.*")) throw new IOException("令牌端点必须以 http:// 或 https:// 开头");
        clients.put(id, next);
        store.writeOAuthStore(storeData);
        JSONArray list = listProviders();
        for (int i = 0; i < list.length(); i++) {
            JSONObject item = list.optJSONObject(i);
            if (item != null && id.equals(item.optString("id"))) return item;
        }
        return new JSONObject();
    }

    public boolean disconnect(String id) {
        JSONObject storeData = store.readOAuthStore();
        JSONObject connections = storeData.optJSONObject("connections");
        if (connections != null) {
            connections.remove(id);
            try {
                storeData.put("connections", connections);
            } catch (Exception ignored) {
            }
            store.writeOAuthStore(storeData);
        }
        return true;
    }

    /* ------------------------------ JWT / 令牌 ------------------------------ */

    private static String base64url(byte[] input) {
        return Base64.encodeToString(input, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private static JSONObject decodeJwt(String token) {
        try {
            String[] parts = String.valueOf(token == null ? "" : token).split("\\.");
            if (parts.length < 2) return new JSONObject();
            byte[] decoded = Base64.decode(parts[1], Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            return new JSONObject(new String(decoded, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static String accountFromTokens(JSONObject tokens) {
        JSONObject claims = decodeJwt(tokens.optString("id_token", ""));
        JSONObject accessClaims = decodeJwt(tokens.optString("access_token", ""));
        String email = firstNonEmpty(claims.optString("email", ""), accessClaims.optString("email", ""));
        String name = firstNonEmpty(claims.optString("name", ""), claims.optString("preferred_username", ""), accessClaims.optString("name", ""));
        String subject = firstNonEmpty(claims.optString("sub", ""), accessClaims.optString("sub", ""));
        if (!email.isEmpty()) return email;
        if (!name.isEmpty()) return name;
        if (!subject.isEmpty()) return "账户 " + (subject.length() > 10 ? subject.substring(0, 10) : subject);
        return "已连接账户";
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) if (v != null && !v.isEmpty()) return v;
        return "";
    }

    private String fetchAccount(String id, JSONObject tokens) {
        Provider def = providers.get(id);
        if (def == null || def.userInfoUrl == null || def.userInfoUrl.isEmpty() || tokens.optString("access_token", "").isEmpty()) return "";
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(def.userInfoUrl).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setRequestProperty("Authorization", "Bearer " + tokens.optString("access_token", ""));
            conn.setRequestProperty("Accept", "application/json");
            if (conn.getResponseCode() < 200 || conn.getResponseCode() >= 300) {
                conn.disconnect();
                return "";
            }
            String text = readText(conn.getInputStream());
            conn.disconnect();
            JSONObject data = new JSONObject(text);
            return firstNonEmpty(data.optString("email", ""), data.optString("name", ""), data.optString("sub", ""));
        } catch (Exception e) {
            return "";
        }
    }

    private static String readText(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream stream = in) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String formEncode(JSONObject params) throws Exception {
        StringBuilder sb = new StringBuilder();
        Iterator<String> keys = params.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object value = params.opt(key);
            if (value == null || JSONObject.NULL.equals(value)) continue;
            if (sb.length() > 0) sb.append('&');
            sb.append(URLEncoder.encode(key, "UTF-8")).append('=').append(URLEncoder.encode(String.valueOf(value), "UTF-8"));
        }
        return sb.toString();
    }

    private JSONObject requestToken(JSONObject config, JSONObject params) throws Exception {
        boolean jsonFormat = "json".equals(config.optString("tokenFormat", "form"));
        String body = jsonFormat ? params.toString() : formEncode(params);
        HttpURLConnection conn = (HttpURLConnection) new URL(config.optString("tokenUrl", "")).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(25000);
        conn.setReadTimeout(25000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", jsonFormat ? "application/json" : "application/x-www-form-urlencoded");
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("User-Agent", "DgxayCode/1.8.1");
        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int status = conn.getResponseCode();
        InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String text = readText(stream);
        if (text.isEmpty() && status >= 400) {
            try {
                text = readText(conn.getInputStream());
            } catch (Exception ignored) {
            }
        }
        JSONObject data;
        try {
            data = new JSONObject(text);
        } catch (Exception e) {
            data = new JSONObject();
        }
        conn.disconnect();
        if (status < 200 || status >= 300 || data.optString("access_token", "").isEmpty()) {
            String detail = data.optString("error_description", "");
            if (detail.isEmpty()) {
                Object errObj = data.opt("error");
                if (errObj instanceof JSONObject) detail = ((JSONObject) errObj).optString("message", "");
                else if (errObj != null && !JSONObject.NULL.equals(errObj)) detail = String.valueOf(errObj);
            }
            if (detail.isEmpty()) detail = text.length() > 300 ? text.substring(0, 300) : text;
            throw new IOException("OAuth 令牌交换失败：HTTP " + status + (detail.isEmpty() ? "" : " · " + detail));
        }
        return data;
    }

    private JSONObject persistConnection(String id, JSONObject tokens) throws Exception {
        JSONObject storeData = store.readOAuthStore();
        JSONObject connections = storeData.optJSONObject("connections");
        if (connections == null) {
            connections = new JSONObject();
            storeData.put("connections", connections);
        }
        JSONObject existing = connections.has(id) ? decodeConnection(connections.opt(id)) : null;
        if (existing == null) existing = new JSONObject();
        double expiresIn = tokens.optDouble("expires_in", 0);
        JSONObject connection = new JSONObject();
        connection.put("accessToken", tokens.optString("access_token", ""));
        String refresh = tokens.optString("refresh_token", "");
        if (refresh.isEmpty()) refresh = existing.optString("refreshToken", "");
        connection.put("refreshToken", refresh);
        connection.put("tokenType", tokens.optString("token_type", "Bearer"));
        connection.put("scope", tokens.optString("scope", ""));
        connection.put("expiresAt", Double.isFinite(expiresIn) && expiresIn > 0 ? System.currentTimeMillis() + (long) (expiresIn * 1000) : 0);
        String account = tokens.optString("account", "");
        if (account.isEmpty()) account = existing.optString("account", "");
        if (account.isEmpty()) account = accountFromTokens(tokens);
        connection.put("account", account);
        connection.put("connectedAt", existing.optLong("connectedAt", 0) > 0 ? existing.optLong("connectedAt", 0) : System.currentTimeMillis());
        connection.put("updatedAt", System.currentTimeMillis());
        connections.put(id, encodeConnection(connection));
        storeData.put("connections", connections);
        store.writeOAuthStore(storeData);
        return connection;
    }

    private JSONObject refreshConnection(String id, JSONObject connection) throws Exception {
        JSONObject storeData = store.readOAuthStore();
        JSONObject config = clientConfig(id, storeData);
        JSONObject params = new JSONObject();
        params.put("grant_type", "refresh_token");
        params.put("refresh_token", connection.optString("refreshToken", ""));
        params.put("client_id", config.optString("clientId", ""));
        if (!config.optString("clientSecret", "").isEmpty()) params.put("client_secret", config.optString("clientSecret", ""));
        JSONObject tokens = requestToken(config, params);
        if (tokens.optString("refresh_token", "").isEmpty()) tokens.put("refresh_token", connection.optString("refreshToken", ""));
        if (tokens.optString("account", "").isEmpty()) tokens.put("account", connection.optString("account", ""));
        return persistConnection(id, tokens);
    }

    public String getAccessToken(String id) throws Exception {
        JSONObject storeData = store.readOAuthStore();
        JSONObject connections = storeData.optJSONObject("connections");
        JSONObject connection = connections != null && connections.has(id) ? decodeConnection(connections.opt(id)) : null;
        if (connection == null || connection.optString("accessToken", "").isEmpty()) {
            String name = providers.containsKey(id) ? providers.get(id).name : id;
            throw new IOException("尚未连接 " + name + " 账户，请先到 设置 → 账户连接 完成授权");
        }
        long expiresAt = connection.optLong("expiresAt", 0);
        if (expiresAt > 0 && System.currentTimeMillis() > expiresAt - 60000) {
            if (connection.optString("refreshToken", "").isEmpty()) {
                throw new IOException(providers.get(id).name + " 的登录已过期，请重新连接账户");
            }
            JSONObject refreshed = refreshConnection(id, connection);
            return refreshed.optString("accessToken", "");
        }
        return connection.optString("accessToken", "");
    }

    /* ------------------------------ 授权流程 ------------------------------ */

    private void startLoopback(final Flow flow) throws Exception {
        final ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        String host = flow.fixedPort > 0 ? "localhost" : "127.0.0.1";
        server.bind(new InetSocketAddress(InetAddress.getByName(host), flow.fixedPort));
        flow.server = server;
        flow.redirectUri = flow.redirectUriTemplate.replace("{port}", String.valueOf(server.getLocalPort()));

        Thread acceptThread = new Thread(() -> {
            while (!flow.settled) {
                try {
                    Socket socket = server.accept();
                    handleCallback(flow, socket);
                } catch (Exception e) {
                    if (flow.settled) break;
                }
            }
        }, "oauth-loopback-" + flow.id);
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private static String queryParam(Map<String, String> map, String key) {
        String value = map.get(key);
        return value == null ? "" : value;
    }

    private void handleCallback(Flow flow, Socket socket) {
        try {
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String requestLine = reader.readLine();
            if (requestLine == null) {
                socket.close();
                return;
            }
            String target = "";
            String[] parts = requestLine.split(" ");
            if (parts.length >= 2) target = parts[1];
            String path = target;
            Map<String, String> query = new LinkedHashMap<>();
            int q = target.indexOf('?');
            if (q != -1) {
                path = target.substring(0, q);
                String rawQuery = target.substring(q + 1);
                for (String pair : rawQuery.split("&")) {
                    if (pair.isEmpty()) continue;
                    int eq = pair.indexOf('=');
                    String key = eq == -1 ? pair : pair.substring(0, eq);
                    String value = eq == -1 ? "" : pair.substring(eq + 1);
                    query.put(URLDecoder.decode(key, "UTF-8"), URLDecoder.decode(value, "UTF-8"));
                }
            }
            if (!path.equals(flow.callbackPath)) {
                writeHttp(socket, 404, "not found");
                socket.close();
                return;
            }
            String error = queryParam(query, "error");
            String code = queryParam(query, "code");
            String state = queryParam(query, "state");
            boolean ok = error.isEmpty() && !code.isEmpty() && state.equals(flow.state);
            String html = "<!doctype html><meta charset=\"utf-8\"><title>DgxayCode</title>" +
                    "<body style=\"font-family:system-ui,-apple-system,'Segoe UI',sans-serif;display:grid;place-items:center;height:100vh;margin:0;background:#f7f7f5;color:#1f2023\">" +
                    "<div style=\"text-align:center\"><div style=\"width:44px;height:44px;border-radius:12px;background:#2563eb;display:inline-grid;place-items:center;color:#fff;font-size:22px\">✓</div>" +
                    "<h1 style=\"font-size:18px;margin:16px 0 6px\">" + (ok ? "授权完成" : "授权未完成") + "</h1>" +
                    "<p style=\"font-size:13px;color:#6b6d72;margin:0\">" + (ok ? "可以关闭此页面，返回 DgxayCode。" : "请回到应用重试。") + "</p></div></body>";
            writeHttp(socket, 200, html);
            socket.close();
            if (!ok) {
                String message = !error.isEmpty() ? "授权被拒绝：" + error : (!state.equals(flow.state) ? "授权回调 state 不匹配" : "授权回调缺少 code");
                failFlow(flow, message);
                return;
            }
            try {
                finalizeFlow(flow, code, state);
            } catch (Exception e) {
                failFlow(flow, e.getMessage() == null ? "授权失败" : e.getMessage());
            }
        } catch (Exception e) {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static void writeHttp(Socket socket, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + status + (status == 200 ? " OK" : " Not Found") + "\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: " + bytes.length + "\r\n" +
                "Connection: close\r\n\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(bytes);
        out.flush();
    }

    private JSONObject beginInternal(JSONObject input) throws Exception {
        String id = input == null ? "" : input.optString("provider", "");
        Provider def = providers.get(id);
        if (def == null) throw new IOException("不支持的 OAuth 供应商");
        JSONObject storeData = store.readOAuthStore();
        JSONObject config = clientConfig(id, storeData);
        if (config.optString("clientId", "").isEmpty()) throw new IOException("请先填写该平台的 OAuth Client ID");
        String authorizeUrl = config.optString("authorizeUrl", "");
        String tokenUrl = config.optString("tokenUrl", "");
        if (!authorizeUrl.matches("(?i)^https?://.*")) throw new IOException("授权端点必须是 http:// 或 https:// 地址");
        if (!tokenUrl.matches("(?i)^https?://.*")) throw new IOException("令牌端点必须是 http:// 或 https:// 地址");

        byte[] verifierBytes = new byte[32];
        random.nextBytes(verifierBytes);
        String verifier = base64url(verifierBytes);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        String challenge = base64url(digest.digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        String state;
        if (def.stateEqualsVerifier) state = verifier;
        else {
            byte[] stateBytes = new byte[16];
            random.nextBytes(stateBytes);
            state = base64url(stateBytes);
        }
        byte[] flowRandom = new byte[4];
        random.nextBytes(flowRandom);
        String flowId = "oauth_" + Long.toString(System.currentTimeMillis(), 36) + "_" + bytesToHex(flowRandom);

        Flow flow = new Flow();
        flow.id = flowId;
        flow.providerId = id;
        flow.verifier = verifier;
        flow.state = state;
        flow.config = config;
        flow.callbackPath = def.callbackPath;
        flow.fixedPort = def.fixedPort > 0 ? def.fixedPort : 0;
        if ("manual".equals(def.redirectMode)) {
            flow.redirectUriTemplate = config.optString("redirectUri", "");
        } else if (flow.fixedPort > 0) {
            flow.redirectUriTemplate = config.optString("redirectUri", "");
        } else {
            flow.redirectUriTemplate = "http://127.0.0.1:{port}" + def.callbackPath;
        }
        if ("loopback".equals(def.redirectMode)) {
            startLoopback(flow);
        } else {
            flow.redirectUri = flow.redirectUriTemplate;
        }

        StringBuilder url = new StringBuilder(authorizeUrl);
        boolean hasQuery = authorizeUrl.contains("?");
        String[] keys = {"response_type", "client_id", "redirect_uri", "scope", "state", "code_challenge", "code_challenge_method"};
        String[] values = {"code", config.optString("clientId", ""), flow.redirectUri, config.optString("scopes", ""), state, challenge, "S256"};
        for (int i = 0; i < keys.length; i++) {
            url.append(hasQuery ? '&' : '?');
            hasQuery = true;
            url.append(URLEncoder.encode(keys[i], "UTF-8")).append('=').append(URLEncoder.encode(values[i], "UTF-8"));
        }
        Iterator<String> extraKeys = def.extraAuth.keys();
        while (extraKeys.hasNext()) {
            String key = extraKeys.next();
            url.append(hasQuery ? '&' : '?');
            hasQuery = true;
            url.append(URLEncoder.encode(key, "UTF-8")).append('=').append(URLEncoder.encode(def.extraAuth.optString(key, ""), "UTF-8"));
        }

        flows.put(flowId, flow);
        flow.timer = scheduler.schedule(() -> failFlow(flow, "授权等待超时，请重新发起连接"), FLOW_TIMEOUT, TimeUnit.MILLISECONDS);

        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url.toString()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appContext.startActivity(intent);
        } catch (Exception e) {
            failFlow(flow, "无法打开浏览器：" + e.getMessage());
            throw new IOException("无法打开浏览器：" + e.getMessage());
        }

        JSONObject out = new JSONObject();
        out.put("id", flowId);
        out.put("provider", id);
        out.put("mode", def.redirectMode);
        out.put("authUrl", url.toString());
        out.put("redirectUri", flow.redirectUri);
        out.put("expiresAt", System.currentTimeMillis() + FLOW_TIMEOUT);
        return out;
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    public JSONObject begin(JSONObject input) throws Exception {
        return beginInternal(input == null ? new JSONObject() : input);
    }

    private JSONObject finalizeFlow(Flow flow, String rawCode, String state) throws Exception {
        if (flow == null || flow.settled) return null;
        if (state != null && !state.isEmpty() && !flow.state.isEmpty() && !state.equals(flow.state)) {
            throw new IOException("授权回调 state 不匹配，已中止");
        }
        String code = rawCode == null ? "" : rawCode.trim();
        if (code.isEmpty()) throw new IOException("授权码为空");
        Provider def = providers.get(flow.providerId);
        JSONObject params = new JSONObject();
        params.put("grant_type", "authorization_code");
        params.put("code", code);
        params.put("client_id", flow.config.optString("clientId", ""));
        params.put("redirect_uri", flow.redirectUri);
        params.put("code_verifier", flow.verifier);
        if (!flow.config.optString("clientSecret", "").isEmpty()) params.put("client_secret", flow.config.optString("clientSecret", ""));
        if (def.stateEqualsVerifier) params.put("state", state == null || state.isEmpty() ? flow.state : state);
        JSONObject tokens = requestToken(flow.config, params);
        String account = fetchAccount(flow.providerId, tokens);
        if (account == null || account.isEmpty()) account = accountFromTokens(tokens);
        tokens.put("account", account);
        JSONObject connection = persistConnection(flow.providerId, tokens);

        flow.settled = true;
        if (flow.timer != null) flow.timer.cancel(false);
        closeServer(flow);
        JSONObject summary = connectionSummary(flow.providerId, connection);
        flow.future.complete(summary);
        scheduler.schedule(() -> flows.remove(flow.id), 30, TimeUnit.SECONDS);
        return summary;
    }

    private void closeServer(Flow flow) {
        if (flow.server != null) {
            try {
                flow.server.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void failFlow(Flow flow, String message) {
        if (flow == null || flow.settled) return;
        flow.settled = true;
        if (flow.timer != null) flow.timer.cancel(false);
        closeServer(flow);
        flow.future.completeExceptionally(new IOException(message == null ? "授权失败" : message));
        scheduler.schedule(() -> flows.remove(flow.id), 30, TimeUnit.SECONDS);
    }

    public JSONObject waitForFlow(String id) throws Exception {
        Flow flow = flows.get(String.valueOf(id));
        if (flow == null) throw new IOException("授权会话不存在或已结束，请重新发起连接");
        try {
            return flow.future.get(flow.fixedPort > 0 ? 330 : 330, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            failFlow(flow, "授权等待超时，请重新发起连接");
            throw new IOException("授权等待超时，请重新发起连接");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            throw new IOException(cause != null && cause.getMessage() != null ? cause.getMessage() : "授权失败");
        }
    }

    public JSONObject complete(String id, String rawInput) throws Exception {
        Flow flow = flows.get(String.valueOf(id));
        if (flow == null) throw new IOException("授权会话不存在或已结束，请重新发起连接");
        String code = rawInput == null ? "" : rawInput.trim();
        String state = "";
        if (code.contains("#")) {
            String[] parts = code.split("#", 2);
            code = parts[0].trim();
            state = parts.length > 1 ? parts[1].trim() : "";
        } else if (code.matches("(?i)^https?://.*")) {
            try {
                Uri uri = Uri.parse(code);
                code = uri.getQueryParameter("code") == null ? "" : uri.getQueryParameter("code");
                state = uri.getQueryParameter("state") == null ? "" : uri.getQueryParameter("state");
            } catch (Exception ignored) {
            }
        }
        if (code.isEmpty()) throw new IOException("没有识别到授权码，请重新复制");
        return finalizeFlow(flow, code, state);
    }

    public boolean cancel(String id) {
        Flow flow = flows.get(String.valueOf(id));
        if (flow == null) return false;
        failFlow(flow, "已取消授权");
        return true;
    }
}
