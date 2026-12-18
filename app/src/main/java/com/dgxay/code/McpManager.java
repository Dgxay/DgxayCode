package com.dgxay.code;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MCP 进程管理：等价于 Desktop 版 src/main/mcp.js。
 * Android 上直接以应用进程权限启动命令；没有 npx/node 时会给出进程启动错误。
 * 与 Desktop 版一致：只做配置、启停与日志管理，暂未把 MCP 工具接入模型调用。
 */
public class McpManager {
    private static final int MAX_LOGS = 400;

    public interface Notifier {
        void onEvent(JSONObject payload);
    }

    private static class Entry {
        String id;
        Process process;
        String status = "stopped";
        JSONArray logs = new JSONArray();
        long startedAt = 0;
        Integer exitCode = null;
        String error = "";
    }

    private final DcbStore store;
    private final Map<String, Entry> processes = new ConcurrentHashMap<>();
    private volatile Notifier notifier;

    public McpManager(DcbStore store) {
        this.store = store;
    }

    public void setNotifier(Notifier notifier) {
        this.notifier = notifier;
    }

    private void notifyEvent(JSONObject payload) {
        Notifier n = notifier;
        if (n != null) {
            try {
                n.onEvent(payload);
            } catch (Throwable ignored) {
            }
        }
    }

    private static JSONArray normalizeArgs(Object raw) {
        JSONArray out = new JSONArray();
        if (raw instanceof JSONArray) {
            JSONArray arr = (JSONArray) raw;
            for (int i = 0; i < arr.length(); i++) out.put(arr.optString(i, ""));
            return out;
        }
        if (raw instanceof String && !((String) raw).trim().isEmpty()) {
            String trimmed = ((String) raw).trim();
            if (trimmed.startsWith("[")) {
                try {
                    JSONArray parsed = new JSONArray(trimmed);
                    for (int i = 0; i < parsed.length(); i++) out.put(parsed.optString(i, ""));
                    return out;
                } catch (Exception ignored) {
                }
            }
            for (String part : trimmed.split("\\s+")) {
                if (!part.isEmpty()) out.put(part);
            }
        }
        return out;
    }

    private static JSONObject normalizeEnv(Object raw) throws Exception {
        JSONObject env = new JSONObject();
        if (raw instanceof JSONObject) {
            JSONObject obj = (JSONObject) raw;
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                env.put(key, obj.optString(key, ""));
            }
            return env;
        }
        if (raw instanceof String) {
            for (String line : ((String) raw).split("\n")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
                int idx = trimmed.indexOf('=');
                if (idx > 0) env.put(trimmed.substring(0, idx).trim(), trimmed.substring(idx + 1).trim());
            }
        }
        return env;
    }

    public JSONObject addServer(JSONObject input) throws Exception {
        if (input == null) input = new JSONObject();
        String name = input.optString("name", "").trim();
        String command = input.optString("command", "").trim();
        if (name.isEmpty()) throw new IllegalStateException("MCP 名称不能为空");
        if (command.isEmpty()) throw new IllegalStateException("MCP 启动命令不能为空");

        JSONObject data = store.readMcpConfig();
        JSONArray servers = data.optJSONArray("servers");
        if (servers == null) servers = new JSONArray();
        String now = Instant.now().toString();

        JSONObject existing = null;
        for (int i = 0; i < servers.length(); i++) {
            JSONObject server = servers.optJSONObject(i);
            if (server != null && server.optString("name", "").equalsIgnoreCase(name)) {
                existing = server;
                break;
            }
        }
        JSONObject record = existing != null ? existing : new JSONObject();
        record.put("name", name);
        record.put("command", command);
        record.put("args", normalizeArgs(input.opt("args")));
        record.put("env", normalizeEnv(input.opt("env")));
        record.put("cwd", input.optString("cwd", "").trim());
        record.put("enabled", true);
        record.put("updatedAt", now);
        if (existing == null) {
            record.put("id", "mcp_" + Long.toString(System.currentTimeMillis(), 36) + "_" + randomId(4));
            record.put("createdAt", now);
            servers.put(record);
        }
        data.put("servers", servers);
        store.writeMcpConfig(data);
        return record;
    }

    private static String randomId(int len) {
        String chars = "abcdefghijklmnopqrstuvwxyz0123456789";
        StringBuilder sb = new StringBuilder();
        java.util.Random random = new java.util.Random();
        for (int i = 0; i < len; i++) sb.append(chars.charAt(random.nextInt(chars.length())));
        return sb.toString();
    }

    public boolean removeServer(String id) {
        stopServer(id);
        JSONObject data = store.readMcpConfig();
        JSONArray servers = data.optJSONArray("servers");
        JSONArray next = new JSONArray();
        if (servers != null) {
            for (int i = 0; i < servers.length(); i++) {
                JSONObject server = servers.optJSONObject(i);
                if (server != null && !server.optString("id", "").equals(id)) next.put(server);
            }
        }
        try {
            data.put("servers", next);
        } catch (Exception ignored) {
        }
        store.writeMcpConfig(data);
        processes.remove(id);
        return true;
    }

    private JSONObject statusOf(String id) {
        Entry entry = processes.get(id);
        JSONObject out = new JSONObject();
        try {
            if (entry == null) {
                out.put("status", "stopped");
                out.put("logs", new JSONArray());
                return out;
            }
            out.put("status", entry.status);
            out.put("pid", JSONObject.NULL);
            out.put("startedAt", entry.startedAt > 0 ? entry.startedAt : JSONObject.NULL);
            out.put("exitCode", entry.exitCode == null ? JSONObject.NULL : entry.exitCode);
            out.put("error", entry.error == null ? "" : entry.error);
            JSONArray logs = new JSONArray();
            int start = Math.max(0, entry.logs.length() - 120);
            for (int i = start; i < entry.logs.length(); i++) logs.put(entry.logs.opt(i));
            out.put("logs", logs);
        } catch (Exception ignored) {
        }
        return out;
    }

    public JSONArray logsOf(String id) {
        Entry entry = processes.get(id);
        if (entry == null) return new JSONArray();
        JSONArray logs = new JSONArray();
        int start = Math.max(0, entry.logs.length() - 120);
        for (int i = start; i < entry.logs.length(); i++) logs.put(entry.logs.opt(i));
        return logs;
    }

    public JSONArray listServers() {
        JSONObject data = store.readMcpConfig();
        JSONArray servers = data.optJSONArray("servers");
        JSONArray out = new JSONArray();
        if (servers == null) return out;
        for (int i = 0; i < servers.length(); i++) {
            JSONObject server = servers.optJSONObject(i);
            if (server == null) continue;
            try {
                JSONObject merged = DcbStore.deepCopy(server);
                JSONObject status = statusOf(server.optString("id", ""));
                Iterator<String> keys = status.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    merged.put(key, status.opt(key));
                }
                out.put(merged);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private void pushLog(Entry entry, String stream, String text) {
        if (text == null || text.isEmpty()) return;
        String[] lines = text.split("\\r?\\n", -1);
        int count = lines.length;
        if (count > 0 && lines[count - 1].isEmpty()) count--;
        for (int i = 0; i < count; i++) {
            try {
                JSONObject log = new JSONObject();
                log.put("stream", stream);
                log.put("text", lines[i]);
                log.put("at", System.currentTimeMillis());
                entry.logs.put(log);
            } catch (Exception ignored) {
            }
        }
        while (entry.logs.length() > MAX_LOGS) entry.logs.remove(0);
        try {
            JSONObject event = new JSONObject();
            event.put("type", "log");
            event.put("id", entry.id);
            event.put("stream", stream);
            event.put("text", text);
            notifyEvent(event);
        } catch (Exception ignored) {
        }
    }

    public JSONObject startServer(String id) throws Exception {
        JSONObject data = store.readMcpConfig();
        JSONArray servers = data.optJSONArray("servers");
        JSONObject server = null;
        if (servers != null) {
            for (int i = 0; i < servers.length(); i++) {
                JSONObject item = servers.optJSONObject(i);
                if (item != null && item.optString("id", "").equals(id)) {
                    server = item;
                    break;
                }
            }
        }
        if (server == null) throw new IllegalStateException("找不到该 MCP server");

        Entry existing = processes.get(id);
        if (existing != null && "running".equals(existing.status) && existing.process != null && existing.process.isAlive()) {
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("status", "running");
            out.put("pid", JSONObject.NULL);
            return out;
        }

        List<String> command = new ArrayList<>();
        command.add(server.optString("command", ""));
        JSONArray args = server.optJSONArray("args");
        if (args != null) {
            for (int i = 0; i < args.length(); i++) command.add(args.optString(i, ""));
        }
        ProcessBuilder builder = new ProcessBuilder(command);
        String cwd = server.optString("cwd", "");
        File workDir = cwd.isEmpty() ? store.getDataDir() : new File(cwd);
        if (!workDir.exists()) workDir = store.getDataDir();
        builder.directory(workDir);
        JSONObject extraEnv = server.optJSONObject("env");
        if (extraEnv != null) {
            Map<String, String> env = builder.environment();
            Iterator<String> keys = extraEnv.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                env.put(key, extraEnv.optString(key, ""));
            }
        }
        builder.redirectErrorStream(false);

        Process process;
        try {
            process = builder.start();
        } catch (Exception e) {
            throw new IllegalStateException("无法启动 MCP server：" + e.getMessage());
        }

        final Entry entry = new Entry();
        entry.id = id;
        entry.process = process;
        entry.status = "running";
        entry.startedAt = System.currentTimeMillis();
        entry.error = "";
        entry.logs = new JSONArray();
        processes.put(id, entry);

        startReader(entry, process.getInputStream(), "stdout");
        startReader(entry, process.getErrorStream(), "stderr");

        Thread waiter = new Thread(() -> {
            int code = -1;
            try {
                code = process.waitFor();
            } catch (InterruptedException ignored) {
            }
            boolean wasStopping = "stopping".equals(entry.status);
            entry.exitCode = code;
            entry.status = (wasStopping || code == 0) ? "stopped" : "error";
            if (!wasStopping && code != 0) entry.error = "进程退出，code=" + code;
            try {
                JSONObject event = new JSONObject();
                event.put("type", "status");
                event.put("id", id);
                event.put("status", entry.status);
                event.put("code", code);
                notifyEvent(event);
            } catch (Exception ignored) {
            }
        }, "mcp-wait-" + id);
        waiter.setDaemon(true);
        waiter.start();

        try {
            JSONObject event = new JSONObject();
            event.put("type", "status");
            event.put("id", id);
            event.put("status", "running");
            event.put("pid", JSONObject.NULL);
            notifyEvent(event);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("status", "running");
            out.put("pid", JSONObject.NULL);
            return out;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void startReader(Entry entry, InputStream stream, String name) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    pushLog(entry, name, line + "\n");
                }
            } catch (Exception ignored) {
            }
        }, "mcp-" + name + "-" + entry.id);
        thread.setDaemon(true);
        thread.start();
    }

    public Boolean stopServer(String id) {
        Entry entry = processes.get(id);
        if (entry == null || entry.process == null) return false;
        if (!entry.process.isAlive()) return false;
        entry.status = "stopping";
        try {
            JSONObject event = new JSONObject();
            event.put("type", "status");
            event.put("id", id);
            event.put("status", "stopping");
            notifyEvent(event);
        } catch (Exception ignored) {
        }
        entry.process.destroy();
        Thread killer = new Thread(() -> {
            try {
                if (!entry.process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                    entry.process.destroyForcibly();
                }
            } catch (Exception ignored) {
            }
        }, "mcp-stop-" + id);
        killer.setDaemon(true);
        killer.start();
        return true;
    }

    public void killAll() {
        for (String id : new ArrayList<>(processes.keySet())) {
            try {
                stopServer(id);
            } catch (Throwable ignored) {
            }
        }
    }
}
