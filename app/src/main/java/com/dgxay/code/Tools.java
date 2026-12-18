package com.dgxay.code;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具定义、权限矩阵与执行，等价于 Desktop 版 src/main/tools.js。
 * 文件/命令通过 Shizuku（ADB 权限）访问手机存储，不触发额外的系统存储授权弹窗。
 */
public class Tools {
    public static final int MAX_READ = 120000;
    public static final int MAX_OUTPUT = 24000;
    private static final long MAX_READ_BYTES = 2 * 1024 * 1024;

    public interface ApprovalCallback {
        boolean requestApproval(String name, JSONObject args) throws Exception;
    }

    public interface FileCallback {
        void onFile(JSONObject file);
    }

    public static class Ctx {
        public String permission;
        public String workspace;
        public ApprovalCallback requestApproval;
        public FileCallback onFile;
    }

    private static final String DEFINITIONS_JSON = "[\n" +
            "  {\n" +
            "    \"type\": \"function\",\n" +
            "    \"function\": {\n" +
            "      \"name\": \"list_directory\",\n" +
            "      \"description\": \"List files and folders inside a directory. Use it to understand the workspace before reading or editing files.\",\n" +
            "      \"parameters\": {\n" +
            "        \"type\": \"object\",\n" +
            "        \"properties\": {\n" +
            "          \"path\": {\"type\": \"string\", \"description\": \"Directory path, absolute or relative to the workspace. Defaults to workspace root.\"},\n" +
            "          \"depth\": {\"type\": \"integer\", \"description\": \"How deep to recurse, 1-3. Default 1.\"}\n" +
            "        },\n" +
            "        \"additionalProperties\": false\n" +
            "      }\n" +
            "    }\n" +
            "  },\n" +
            "  {\n" +
            "    \"type\": \"function\",\n" +
            "    \"function\": {\n" +
            "      \"name\": \"read_file\",\n" +
            "      \"description\": \"Read the text content of a file. Always read a file before modifying it.\",\n" +
            "      \"parameters\": {\n" +
            "        \"type\": \"object\",\n" +
            "        \"properties\": {\n" +
            "          \"path\": {\"type\": \"string\", \"description\": \"File path, absolute or relative to the workspace.\"}\n" +
            "        },\n" +
            "        \"required\": [\"path\"],\n" +
            "        \"additionalProperties\": false\n" +
            "      }\n" +
            "    }\n" +
            "  },\n" +
            "  {\n" +
            "    \"type\": \"function\",\n" +
            "    \"function\": {\n" +
            "      \"name\": \"write_file\",\n" +
            "      \"description\": \"Create or overwrite a file with the given content. Parent folders are created automatically. Generated files must stay inside the workspace.\",\n" +
            "      \"parameters\": {\n" +
            "        \"type\": \"object\",\n" +
            "        \"properties\": {\n" +
            "          \"path\": {\"type\": \"string\", \"description\": \"Target file path, preferably relative to the workspace.\"},\n" +
            "          \"content\": {\"type\": \"string\", \"description\": \"Full file content to write.\"}\n" +
            "        },\n" +
            "        \"required\": [\"path\", \"content\"],\n" +
            "        \"additionalProperties\": false\n" +
            "      }\n" +
            "    }\n" +
            "  },\n" +
            "  {\n" +
            "    \"type\": \"function\",\n" +
            "    \"function\": {\n" +
            "      \"name\": \"create_directory\",\n" +
            "      \"description\": \"Create a folder (including missing parents) inside the workspace.\",\n" +
            "      \"parameters\": {\n" +
            "        \"type\": \"object\",\n" +
            "        \"properties\": {\"path\": {\"type\": \"string\", \"description\": \"Folder path.\"}},\n" +
            "        \"required\": [\"path\"],\n" +
            "        \"additionalProperties\": false\n" +
            "      }\n" +
            "    }\n" +
            "  },\n" +
            "  {\n" +
            "    \"type\": \"function\",\n" +
            "    \"function\": {\n" +
            "      \"name\": \"delete_path\",\n" +
            "      \"description\": \"Delete a file or folder. Use with care and only when the user asked for it.\",\n" +
            "      \"parameters\": {\n" +
            "        \"type\": \"object\",\n" +
            "        \"properties\": {\"path\": {\"type\": \"string\", \"description\": \"Path to delete.\"}},\n" +
            "        \"required\": [\"path\"],\n" +
            "        \"additionalProperties\": false\n" +
            "      }\n" +
            "    }\n" +
            "  },\n" +
            "  {\n" +
            "    \"type\": \"function\",\n" +
            "    \"function\": {\n" +
            "      \"name\": \"run_command\",\n" +
            "      \"description\": \"Run a shell command on the user machine and return stdout/stderr. Available in normal, auto-review and full permission modes; in normal and auto-review the call must be approved before it runs.\",\n" +
            "      \"parameters\": {\n" +
            "        \"type\": \"object\",\n" +
            "        \"properties\": {\n" +
            "          \"command\": {\"type\": \"string\", \"description\": \"Command line to execute.\"},\n" +
            "          \"cwd\": {\"type\": \"string\", \"description\": \"Working directory, defaults to the workspace.\"}\n" +
            "        },\n" +
            "        \"required\": [\"command\"],\n" +
            "        \"additionalProperties\": false\n" +
            "      }\n" +
            "    }\n" +
            "  },\n" +
            "  {\n" +
            "    \"type\": \"function\",\n" +
            "    \"function\": {\n" +
            "      \"name\": \"install_mcp_server\",\n" +
            "      \"description\": \"Install an MCP server into DgxayCode by saving its startup command to .dcb/mcp.json. The user can start it later from Settings → MCP.\",\n" +
            "      \"parameters\": {\n" +
            "        \"type\": \"object\",\n" +
            "        \"properties\": {\n" +
            "          \"name\": {\"type\": \"string\", \"description\": \"Display name for the MCP server.\"},\n" +
            "          \"command\": {\"type\": \"string\", \"description\": \"Executable used to start the server, e.g. npx or uvx.\"},\n" +
            "          \"args\": {\"type\": \"array\", \"items\": {\"type\": \"string\"}, \"description\": \"Command arguments.\"},\n" +
            "          \"env\": {\"type\": \"object\", \"additionalProperties\": {\"type\": \"string\"}, \"description\": \"Extra environment variables.\"},\n" +
            "          \"cwd\": {\"type\": \"string\", \"description\": \"Optional working directory.\"}\n" +
            "        },\n" +
            "        \"required\": [\"name\", \"command\"],\n" +
            "        \"additionalProperties\": false\n" +
            "      }\n" +
            "    }\n" +
            "  },\n" +
            "  {\n" +
            "    \"type\": \"function\",\n" +
            "    \"function\": {\n" +
            "      \"name\": \"fetch_url\",\n" +
            "      \"description\": \"Fetch a URL over HTTP(S) and return the response body as text. In normal mode the user reviews the request before it runs.\",\n" +
            "      \"parameters\": {\n" +
            "        \"type\": \"object\",\n" +
            "        \"properties\": {\n" +
            "          \"url\": {\"type\": \"string\", \"description\": \"Absolute http(s) URL.\"},\n" +
            "          \"method\": {\"type\": \"string\", \"enum\": [\"GET\", \"POST\", \"PUT\", \"PATCH\", \"DELETE\"], \"description\": \"HTTP method, default GET.\"},\n" +
            "          \"body\": {\"type\": \"string\", \"description\": \"Optional request body (JSON or raw text).\"}\n" +
            "        },\n" +
            "        \"required\": [\"url\"],\n" +
            "        \"additionalProperties\": false\n" +
            "      }\n" +
            "    }\n" +
            "  }\n" +
            "]";

    private static JSONArray definitions;
    private static final Map<String, String> DEFINITION_BY_NAME = new HashMap<>();
    private static final List<String> ALL_TOOLS = Arrays.asList(
            "list_directory", "read_file", "write_file", "create_directory",
            "delete_path", "run_command", "install_mcp_server", "fetch_url"
    );

    private final ShizukuManager fs;
    private final McpManager mcp;

    public Tools(ShizukuManager fs, McpManager mcp) {
        this.fs = fs;
        this.mcp = mcp;
        try {
            definitions = new JSONArray(DEFINITIONS_JSON);
            for (int i = 0; i < definitions.length(); i++) {
                JSONObject def = definitions.optJSONObject(i);
                JSONObject fn = def.optJSONObject("function");
                DEFINITION_BY_NAME.put(fn.optString("name"), def.toString());
            }
        } catch (Exception e) {
            throw new IllegalStateException("工具定义解析失败", e);
        }
    }

    public static JSONObject definition(String name) {
        try {
            return new JSONObject(DEFINITION_BY_NAME.get(name));
        } catch (Exception e) {
            return null;
        }
    }

    public static JSONArray toolsFor(String permission) {
        List<String> names = "none".equals(permission)
                ? Arrays.asList("list_directory", "read_file")
                : ALL_TOOLS;
        JSONArray out = new JSONArray();
        for (String name : names) {
            JSONObject def = definition(name);
            if (def != null) out.put(def);
        }
        return out;
    }

    public static boolean isAllowed(String permission, String name) {
        if ("none".equals(permission)) return "list_directory".equals(name) || "read_file".equals(name);
        if ("normal".equals(permission) || "auto".equals(permission) || "full".equals(permission)) {
            return ALL_TOOLS.contains(name);
        }
        return false;
    }

    /* ------------------------------ 路径与权限 ------------------------------ */

    public static String normalizePath(String path) {
        return Paths.get(path).normalize().toString();
    }

    public static String resolveTarget(String input, String workspace) throws IOException {
        String raw = input == null ? "" : input.trim();
        if (raw.isEmpty()) throw new IOException("缺少路径参数");
        String base = (workspace == null || workspace.isEmpty()) ? "/sdcard" : workspace;
        String full = raw.startsWith("/") ? raw : (base.endsWith("/") ? base + raw : base + "/" + raw);
        return normalizePath(full);
    }

    public static boolean sameOrInside(String root, String target) {
        if (root == null || root.isEmpty()) return false;
        String r = normalizePath(root);
        String t = normalizePath(target);
        return t.equals(r) || t.startsWith(r.equals("/") ? "/" : r + "/");
    }

    public static String displayPath(String abs, String workspace) {
        if (workspace != null && !workspace.isEmpty() && sameOrInside(workspace, abs)) {
            String root = normalizePath(workspace);
            if (abs.equals(root)) return ".";
            String rel = abs.startsWith(root + "/") ? abs.substring(root.length() + 1) : abs;
            return rel.replace('\\', '/');
        }
        return abs;
    }

    private static void assertReadable(String target, Ctx ctx) throws IOException {
        if ("none".equals(ctx.permission)) {
            if (ctx.workspace == null || ctx.workspace.isEmpty()) throw new IOException("当前为无权限模式且未选择工作空间，无法读取文件");
            if (!sameOrInside(ctx.workspace, target)) throw new IOException("无权限模式仅允许读取工作空间内的文件");
        }
    }

    private static void assertWritable(String target, Ctx ctx) throws IOException {
        if ("none".equals(ctx.permission)) throw new IOException("当前为无权限模式，禁止修改文件");
        List<String> roots = new ArrayList<>();
        roots.add("/");
        roots.add("/sdcard");
        roots.add("/storage/emulated/0");
        if (ctx.workspace != null && !ctx.workspace.isEmpty()) roots.add(ctx.workspace);
        String normalized = normalizePath(target);
        for (String root : roots) {
            if (normalized.equals(normalizePath(root))) throw new IOException("拒绝对根目录执行删除或写入操作");
        }
    }

    public static String truncate(String text, int limit) {
        if (text == null) return "";
        if (text.length() <= limit) return text;
        return text.substring(0, limit) + "\n\n... (输出已截断，共 " + text.length() + " 字符)";
    }

    private void walkTree(String dir, int depth, String prefix, List<String> acc, int limit) {
        if (acc.size() >= limit) return;
        List<ShizukuManager.Entry> entries;
        try {
            entries = fs.listEntries(dir);
        } catch (Exception e) {
            acc.add(prefix + "[无法读取: " + e.getMessage() + "]");
            return;
        }
        int count = 0;
        for (ShizukuManager.Entry entry : entries) {
            if (acc.size() >= limit) {
                acc.add(prefix + "... (已截断)");
                return;
            }
            if (entry.name.startsWith(".") && !entry.name.equals(".dcb")) continue;
            count++;
            if (count > 80) {
                acc.add(prefix + "... (已截断)");
                return;
            }
            String full = dir.endsWith("/") ? dir + entry.name : dir + "/" + entry.name;
            if (entry.dir) {
                acc.add(prefix + entry.name + "/");
                if (depth > 1) walkTree(full, depth - 1, prefix + "  ", acc, limit);
            } else {
                acc.add(prefix + entry.name + "  (" + entry.size + " B)");
            }
        }
    }

    private boolean requiresShizuku(String name, JSONObject args, String workspace) {
        if ("install_mcp_server".equals(name) || "fetch_url".equals(name)) return false;
        if ("run_command".equals(name)) return true;
        try {
            String target = resolveTarget(args.optString("path", "."), workspace);
            return !fs.isAppPath(target);
        } catch (Exception e) {
            return true;
        }
    }

    /* ------------------------------ 执行 ------------------------------ */

    public String execute(String name, JSONObject args, Ctx ctx) throws Exception {
        if (args == null) args = new JSONObject();
        String permission = ctx.permission == null ? "none" : ctx.permission;
        if (!isAllowed(permission, name)) {
            throw new IOException("当前权限模式（" + permission + "）不允许调用工具 " + name);
        }
        String workspace = ctx.workspace == null ? "" : ctx.workspace;

        if (requiresShizuku(name, args, workspace) && !fs.isGranted()) {
            throw new IOException("Shizuku 尚未授权，无法访问手机文件或执行命令。请让用户前往「设置 → 数据与关于 → Shizuku 权限」完成一次授权（或在 Work 栏点击「授权 Shizuku」）。");
        }

        if ("normal".equals(permission) || "auto".equals(permission)) {
            if (ctx.requestApproval == null) throw new IOException("当前权限缺少授权回调，已阻止该操作");
            boolean approved = ctx.requestApproval.requestApproval(name, args);
            if (!approved) throw new IOException("用户拒绝了该操作，请勿重试");
        }

        switch (name) {
            case "list_directory": {
                String target = resolveTarget(args.optString("path", "."), workspace);
                assertReadable(target, ctx);
                String type = fs.stat(target)[0];
                if ("N".equals(type)) throw new IOException("目录不存在：" + displayPath(target, workspace));
                if (!"D".equals(type)) throw new IOException(displayPath(target, workspace) + " 不是文件夹");
                List<String> acc = new ArrayList<>();
                acc.add(displayPath(target, workspace) + "/");
                int depth = Math.min(Math.max(args.optInt("depth", 1), 1), 3);
                walkTree(target, depth, "  ", acc, 200);
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < acc.size(); i++) {
                    if (i > 0) sb.append('\n');
                    sb.append(acc.get(i));
                }
                return sb.toString();
            }
            case "read_file": {
                String target = resolveTarget(args.optString("path", ""), workspace);
                assertReadable(target, ctx);
                String[] st = fs.stat(target);
                if ("N".equals(st[0])) throw new IOException("文件不存在：" + displayPath(target, workspace));
                if ("D".equals(st[0])) throw new IOException("该路径是文件夹，请使用 list_directory");
                if (fs.size(target) > MAX_READ_BYTES) throw new IOException("文件过大（>2MB），请使用终端命令处理");
                String content = fs.readText(target, MAX_READ_BYTES + 1024);
                return "文件：" + displayPath(target, workspace) + "\n\n" + truncate(content, MAX_READ);
            }
            case "write_file": {
                String target = resolveTarget(args.optString("path", ""), workspace);
                assertWritable(target, ctx);
                String content = args.has("content") && !args.isNull("content") ? args.optString("content", "") : "";
                boolean existed = fs.exists(target);
                fs.writeBytes(target, content.getBytes(StandardCharsets.UTF_8));
                String action = existed ? "updated" : "created";
                int bytes = content.getBytes(StandardCharsets.UTF_8).length;
                if (ctx.onFile != null) {
                    JSONObject file = new JSONObject();
                    file.put("action", action);
                    file.put("path", target);
                    file.put("display", displayPath(target, workspace));
                    file.put("bytes", bytes);
                    ctx.onFile.onFile(file);
                }
                return "已" + (existed ? "更新" : "创建") + "文件 " + displayPath(target, workspace) + "（" + bytes + " 字节）";
            }
            case "create_directory": {
                String target = resolveTarget(args.optString("path", ""), workspace);
                assertWritable(target, ctx);
                fs.mkdirs(target);
                return "已创建文件夹 " + displayPath(target, workspace);
            }
            case "delete_path": {
                String target = resolveTarget(args.optString("path", ""), workspace);
                assertWritable(target, ctx);
                if ("N".equals(fs.stat(target)[0])) throw new IOException("路径不存在：" + displayPath(target, workspace));
                fs.delete(target);
                if (ctx.onFile != null) {
                    JSONObject file = new JSONObject();
                    file.put("action", "deleted");
                    file.put("path", target);
                    file.put("display", displayPath(target, workspace));
                    file.put("bytes", 0);
                    ctx.onFile.onFile(file);
                }
                return "已删除 " + displayPath(target, workspace);
            }
            case "run_command": {
                String cwd = args.optString("cwd", "").isEmpty() ? (workspace.isEmpty() ? "/sdcard" : workspace) : resolveTarget(args.optString("cwd"), workspace);
                if (!fs.isDirectory(cwd)) cwd = "/sdcard";
                String command = args.optString("command", "");
                ShizukuManager.ExecResult res = fs.exec(command, cwd, 180000);
                StringBuilder sb = new StringBuilder();
                sb.append("$ ").append(command);
                String stdout = res.stdout.trim();
                String stderr = res.stderr.trim();
                if (!stdout.isEmpty()) sb.append("\n\n").append(stdout);
                if (!stderr.isEmpty()) sb.append("\n\n[stderr]\n").append(stderr);
                if (res.code != 0) sb.append("\n\n[exit] code=").append(res.code).append(res.timedOut ? " (超时或终止)" : "");
                if (stdout.isEmpty() && stderr.isEmpty() && res.code == 0) sb.append("\n\n(无输出)");
                return truncate(sb.toString(), MAX_OUTPUT);
            }
            case "fetch_url": {
                String url = args.optString("url", "");
                URL parsed;
                try {
                    parsed = new URL(url);
                } catch (Exception e) {
                    throw new IOException("URL 格式不正确");
                }
                if (!"http".equalsIgnoreCase(parsed.getProtocol()) && !"https".equalsIgnoreCase(parsed.getProtocol())) {
                    throw new IOException("仅支持 http/https 协议");
                }
                String method = args.optString("method", "GET").toUpperCase();
                String body = args.optString("body", "");
                HttpURLConnection conn = (HttpURLConnection) parsed.openConnection();
                conn.setRequestMethod(method);
                conn.setConnectTimeout(30000);
                conn.setReadTimeout(30000);
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 DgxayCode/1.8.1");
                if (!body.isEmpty()) {
                    conn.setRequestProperty("Content-Type", "application/json");
                    conn.setDoOutput(true);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(body.getBytes(StandardCharsets.UTF_8));
                    }
                }
                int status = conn.getResponseCode();
                InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
                String text = "";
                if (stream != null) {
                    try (InputStream in = stream) {
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                        text = out.toString("UTF-8");
                    }
                }
                String contentType = conn.getContentType() == null ? "" : conn.getContentType();
                String message = conn.getResponseMessage() == null ? "" : conn.getResponseMessage();
                conn.disconnect();
                return truncate("HTTP " + status + " " + message + "\ncontent-type: " + contentType + "\n\n" + text, MAX_OUTPUT);
            }
            case "install_mcp_server": {
                JSONObject server = mcp.addServer(args);
                JSONArray serverArgs = server.optJSONArray("args");
                StringBuilder argText = new StringBuilder();
                if (serverArgs != null) {
                    for (int i = 0; i < serverArgs.length(); i++) {
                        if (i > 0) argText.append(' ');
                        argText.append(serverArgs.optString(i, ""));
                    }
                }
                return "已安装 MCP server「" + server.optString("name", "") + "」（启动命令：" + server.optString("command", "") + " " + argText + "）。请前往 设置 → MCP 点击启动。";
            }
            default:
                throw new IOException("未知工具：" + name);
        }
    }
}
