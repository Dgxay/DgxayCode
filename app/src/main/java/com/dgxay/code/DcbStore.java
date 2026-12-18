package com.dgxay.code;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Iterator;

/**
 * 本地优先的数据层：等价于 Desktop 版 src/main/config.js。
 * 数据目录：/data/user/0/com.dgxay.code/files/.dcb
 */
public class DcbStore {
    private static final String AGENT_PLANNER = "收到目标后先拆成可验证的步骤，说明每一步要读写的文件或命令，再按顺序执行；遇到不确定的信息先读文件核对，不要凭印象假设。";
    private static final String AGENT_ENGINEER = "动手前先读现有实现与项目约定，优先最小改动而不是重写；代码要能直接运行，改完自查语法、边界条件与调用方。";
    private static final String AGENT_REVIEWER = "以审查视角检查每一步产出：正确性、安全性、边界条件、遗漏项。发现问题立即指出并给出修复方案，不要为了让任务“看起来完成”而忽略风险。";
    private static final String AGENT_WRITER = "输出结构清晰的中文内容，先给结论再给细节；保留关键文件路径、命令与参数，避免空话和重复描述。";

    private static final String DEFAULT_CONFIG_JSON = "{\n" +
            "  \"version\": 1,\n" +
            "  \"onboarded\": false,\n" +
            "  \"providers\": [],\n" +
            "  \"activeProviderId\": \"\",\n" +
            "  \"activeModelId\": \"\",\n" +
            "  \"ui\": {\n" +
            "    \"mode\": \"chat\",\n" +
            "    \"permission\": \"normal\",\n" +
            "    \"accent\": \"blue\",\n" +
            "    \"theme\": \"dark\",\n" +
            "    \"fontScale\": 1,\n" +
            "    \"showSidebar\": true\n" +
            "  },\n" +
            "  \"agents\": [\n" +
            "    {\n" +
            "      \"id\": \"agent-planner\",\n" +
            "      \"name\": \"规划者\",\n" +
            "      \"desc\": \"先拆解任务，再动手\",\n" +
            "      \"prompt\": " + JSONObject.quote(AGENT_PLANNER) + ",\n" +
            "      \"builtin\": true\n" +
            "    },\n" +
            "    {\n" +
            "      \"id\": \"agent-engineer\",\n" +
            "      \"name\": \"工程师\",\n" +
            "      \"desc\": \"最小改动，保证可运行\",\n" +
            "      \"prompt\": " + JSONObject.quote(AGENT_ENGINEER) + ",\n" +
            "      \"builtin\": true\n" +
            "    },\n" +
            "    {\n" +
            "      \"id\": \"agent-reviewer\",\n" +
            "      \"name\": \"审查者\",\n" +
            "      \"desc\": \"挑错优先于完成\",\n" +
            "      \"prompt\": " + JSONObject.quote(AGENT_REVIEWER) + ",\n" +
            "      \"builtin\": true\n" +
            "    },\n" +
            "    {\n" +
            "      \"id\": \"agent-writer\",\n" +
            "      \"name\": \"文档写手\",\n" +
            "      \"desc\": \"结构化中文输出\",\n" +
            "      \"prompt\": " + JSONObject.quote(AGENT_WRITER) + ",\n" +
            "      \"builtin\": true\n" +
            "    }\n" +
            "  ],\n" +
            "  \"work\": {\n" +
            "    \"workspace\": \"\",\n" +
            "    \"recentWorkspaces\": []\n" +
            "  },\n" +
            "  \"chat\": {\n" +
            "    \"stream\": true,\n" +
            "    \"temperature\": 0.7,\n" +
            "    \"maxTokens\": 4096,\n" +
            "    \"systemPrompt\": \"\",\n" +
            "    \"enterToSend\": true\n" +
            "  },\n" +
            "  \"shortcuts\": {\n" +
            "    \"newChat\": \"Ctrl+N\",\n" +
            "    \"settings\": \"Ctrl+,\",\n" +
            "    \"toggleMode\": \"Ctrl+Shift+M\",\n" +
            "    \"focusInput\": \"Ctrl+L\"\n" +
            "  },\n" +
            "  \"advanced\": {\n" +
            "    \"globalShortcutEnabled\": false,\n" +
            "    \"globalShortcut\": \"Ctrl+Shift+Space\"\n" +
            "  },\n" +
            "  \"meta\": {\n" +
            "    \"createdAt\": null,\n" +
            "    \"updatedAt\": null\n" +
            "  }\n" +
            "}";

    private final File dataDir;
    private final File configFile;
    private final File chatsFile;
    private final File mcpFile;
    private final File oauthFile;
    private final File skillsDir;
    private final JSONObject defaultConfig;
    private final Object lock = new Object();

    public DcbStore(Context context) {
        dataDir = new File(context.getFilesDir(), ".dcb");
        configFile = new File(dataDir, "config.json");
        chatsFile = new File(dataDir, "chats.json");
        mcpFile = new File(dataDir, "mcp.json");
        oauthFile = new File(dataDir, "oauth.json");
        skillsDir = new File(dataDir, "skills");
        try {
            defaultConfig = new JSONObject(DEFAULT_CONFIG_JSON);
        } catch (Exception e) {
            throw new IllegalStateException("默认配置解析失败", e);
        }
    }

    public File getDataDir() {
        return dataDir;
    }

    public File getConfigFile() {
        return configFile;
    }

    public File getChatsFile() {
        return chatsFile;
    }

    public File getMcpFile() {
        return mcpFile;
    }

    public File getOauthFile() {
        return oauthFile;
    }

    public File getSkillsDir() {
        return skillsDir;
    }

    public void ensureDir() {
        if (!dataDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dataDir.mkdirs();
        }
    }

    public boolean hasDir() {
        return dataDir.exists();
    }

    public JSONObject readConfig() {
        synchronized (lock) {
            JSONObject base = deepCopy(defaultConfig);
            if (!configFile.exists()) return base;
            try {
                String raw = readText(configFile);
                JSONObject parsed = new JSONObject(raw);
                JSONObject merged = deepMerge(base, parsed);
                JSONObject ui = merged.optJSONObject("ui");
                if (ui == null) {
                    ui = deepCopy(defaultConfig.optJSONObject("ui"));
                    merged.put("ui", ui);
                }
                String accent = ui.optString("accent", "");
                if (accent.isEmpty() || "coral".equals(accent)) ui.put("accent", "blue");
                if ("system".equals(ui.optString("theme", "")) && !ui.optBoolean("themeMigrated", false)) {
                    ui.put("theme", "dark");
                }
                ui.put("themeMigrated", true);
                JSONObject meta = merged.optJSONObject("meta");
                if (meta == null) meta = new JSONObject();
                String now = Instant.now().toString();
                if (meta.isNull("createdAt") || meta.optString("createdAt", "").isEmpty()) meta.put("createdAt", now);
                if (meta.isNull("updatedAt") || meta.optString("updatedAt", "").isEmpty()) meta.put("updatedAt", now);
                merged.put("meta", meta);
                return merged;
            } catch (Exception e) {
                try {
                    File backup = new File(configFile.getParentFile(), "config.json.broken-" + System.currentTimeMillis());
                    copyFile(configFile, backup);
                } catch (Exception ignored) {
                }
                return base;
            }
        }
    }

    public JSONObject saveConfig(JSONObject patch) {
        synchronized (lock) {
            try {
                JSONObject current = readConfig();
                JSONObject next = patch == null ? current : deepMerge(current, patch);
                JSONObject meta = next.optJSONObject("meta");
                if (meta == null) meta = new JSONObject();
                String now = Instant.now().toString();
                if (meta.isNull("createdAt") || meta.optString("createdAt", "").isEmpty()) meta.put("createdAt", now);
                meta.put("updatedAt", now);
                next.put("meta", meta);
                writeJsonAtomic(configFile, next);
                return next;
            } catch (Exception e) {
                throw new IllegalStateException("保存配置失败：" + e.getMessage(), e);
            }
        }
    }

    public JSONObject resetConfig() {
        synchronized (lock) {
            try {
                JSONObject fresh = deepCopy(defaultConfig);
                JSONObject meta = new JSONObject();
                String now = Instant.now().toString();
                meta.put("createdAt", now);
                meta.put("updatedAt", now);
                fresh.put("meta", meta);
                writeJsonAtomic(configFile, fresh);
                return fresh;
            } catch (Exception e) {
                throw new IllegalStateException("重置配置失败：" + e.getMessage(), e);
            }
        }
    }

    public JSONArray loadChats() {
        if (!chatsFile.exists()) return new JSONArray();
        try {
            String raw = readText(chatsFile);
            Object parsed = new org.json.JSONTokener(raw).nextValue();
            if (parsed instanceof JSONArray) return (JSONArray) parsed;
            return new JSONArray();
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    public boolean saveChats(JSONArray chats) {
        try {
            JSONArray out = new JSONArray();
            if (chats != null) {
                int limit = Math.min(chats.length(), 200);
                for (int i = 0; i < limit; i++) out.put(chats.opt(i));
            }
            writeJsonAtomic(chatsFile, out);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public JSONObject readMcpConfig() {
        JSONObject empty = new JSONObject();
        try {
            if (!mcpFile.exists()) {
                empty.put("servers", new JSONArray());
                return empty;
            }
            JSONObject parsed = new JSONObject(readText(mcpFile));
            if (!(parsed.opt("servers") instanceof JSONArray)) parsed.put("servers", new JSONArray());
            return parsed;
        } catch (Exception e) {
            try {
                empty.put("servers", new JSONArray());
            } catch (Exception ignored) {
            }
            return empty;
        }
    }

    public void writeMcpConfig(JSONObject data) {
        ensureDir();
        try {
            JSONObject out = new JSONObject();
            out.put("servers", data.optJSONArray("servers") == null ? new JSONArray() : data.optJSONArray("servers"));
            writeJsonAtomic(mcpFile, out);
        } catch (Exception e) {
            throw new IllegalStateException("保存 MCP 配置失败：" + e.getMessage(), e);
        }
    }

    public JSONObject readOAuthStore() {
        JSONObject empty = new JSONObject();
        try {
            empty.put("version", 1);
            empty.put("clients", new JSONObject());
            empty.put("connections", new JSONObject());
            if (!oauthFile.exists()) return empty;
            JSONObject parsed = new JSONObject(readText(oauthFile));
            JSONObject out = new JSONObject();
            out.put("version", 1);
            out.put("clients", parsed.opt("clients") instanceof JSONObject ? parsed.optJSONObject("clients") : new JSONObject());
            out.put("connections", parsed.opt("connections") instanceof JSONObject ? parsed.optJSONObject("connections") : new JSONObject());
            return out;
        } catch (Exception e) {
            return empty;
        }
    }

    public void writeOAuthStore(JSONObject store) {
        ensureDir();
        try {
            writeJsonAtomic(oauthFile, store);
        } catch (IOException e) {
            throw new IllegalStateException("保存 OAuth 数据失败：" + e.getMessage(), e);
        }
    }

    public static JSONObject deepCopy(JSONObject source) {
        if (source == null) return new JSONObject();
        try {
            return new JSONObject(source.toString());
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    public static JSONArray deepCopy(JSONArray source) {
        if (source == null) return new JSONArray();
        try {
            return new JSONArray(source.toString());
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    public static JSONObject deepMerge(JSONObject base, JSONObject patch) {
        JSONObject out = deepCopy(base);
        if (patch == null) return out;
        Iterator<String> keys = patch.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object value = patch.opt(key);
            if (value instanceof JSONObject) {
                JSONObject baseChild = out.optJSONObject(key);
                try {
                    out.put(key, deepMerge(baseChild == null ? new JSONObject() : baseChild, (JSONObject) value));
                } catch (Exception ignored) {
                }
            } else {
                try {
                    out.put(key, value);
                } catch (Exception ignored) {
                }
            }
        }
        return out;
    }

    public void writeJsonAtomic(File target, Object data) throws IOException {
        ensureDir();
        byte[] bytes;
        try {
            if (data instanceof JSONObject) {
                bytes = (((JSONObject) data).toString(2) + "\n").getBytes(StandardCharsets.UTF_8);
            } else if (data instanceof JSONArray) {
                bytes = (((JSONArray) data).toString(2) + "\n").getBytes(StandardCharsets.UTF_8);
            } else {
                bytes = String.valueOf(data).getBytes(StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            throw new IOException("JSON 序列化失败：" + e.getMessage(), e);
        }
        File tmp = new File(target.getParentFile(), target.getName() + "." + android.os.Process.myPid() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(bytes);
            fos.getFD().sync();
        }
        if (target.exists() && !target.delete()) {
            // rename may still overwrite on Linux; ignore failure
        }
        if (!tmp.renameTo(target)) {
            // fallback: direct write
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(bytes);
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    public static String readText(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }

    public static void copyFile(File source, File target) throws IOException {
        try (InputStream in = new FileInputStream(source); FileOutputStream out = new FileOutputStream(target)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        }
    }
}
