package com.dgxay.code;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * 主进程核心：等价于 Desktop 版 src/main/main.js 中的
 * 聊天循环、系统提示、自动审查、工具审批、终端执行、上下文压缩与提示词优化。
 */
public class ChatEngine {
    public interface EventSink {
        void emit(String channel, JSONObject payload);
    }

    private static final int REVIEW_SYSTEM_LENGTH = 320;

    private static final String REVIEW_SYSTEM = "你是 DgxayCode 的本机操作安全审查模型。AI 助手在获得用户授权前，由你判断一次操作是否可能伤害用户的电脑或泄露数据。\n" +
            "只输出 JSON，不要代码块：{\"decision\":\"allow\",\"reason\":\"...\"} 或 {\"decision\":\"review\",\"reason\":\"...\"}\n" +
            "allow 适用于：读取与任务直接相关的文件、在工作空间内写入普通文本文件、查看目录、执行只读查询、访问公开文档。\n" +
            "review 适用于：删除或覆盖重要文件、修改工作空间外的系统/用户目录、安装/卸载/提权/服务/批量脚本、访问 .ssh/.env/密钥/浏览器数据、上传本地数据到外部、命令或目标不明确、可能不可逆。\n" +
            "不确定时选择 review。理由用简体中文，不超过 60 字。";

    private static final String OPTIMIZE_SYSTEM = "你是提示词改写器。把用户给出的粗提示词改写为更精确、可执行的版本。\n" +
            "要求：保留原始意图、语言与所有专有名词；补全目标、范围、约束、输出格式；不要添加用户没有提到的新需求。\n" +
            "只输出改写后的提示词正文，不要解释、不要加引号、不要使用代码块围栏。";

    private static final Pattern UNFINISHED_PATTERN = Pattern.compile(
            "(我(将|会|马上|这就|现在)(继续|开始|去|来|处理|执行|写入|创建|生成|读取|检查|整理)|接下来(我)?(会|将|继续|需要)|下一步(我)?(会|将)|稍后(会|将|再)|let me (now )?(proceed|continue|start|check)|i(?:'|’)ll (now )?(proceed|continue|start|check|write)|next,? i (?:will|'ll))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CODE_FENCE = Pattern.compile("^```[a-zA-Z0-9_-]*\\n([\\s\\S]*?)\\n```$");

    private final DcbStore store;
    private final ShizukuManager fs;
    private final Tools tools;
    private final McpManager mcp;
    private final OAuthManager oauth;
    private final Skills skills;
    private final EventSink sink;
    private final ApprovalManager approvals;
    private final ExecutorService requestPool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "chat-request");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "chat-scheduler");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, LlmClient.CancelToken> runningRequests = new ConcurrentHashMap<>();
    private final Map<String, TerminalEntry> terminalProcesses = new ConcurrentHashMap<>();

    private static class TerminalEntry {
        volatile boolean aborted = false;
        ScheduledFuture<?> timeout;
        final AtomicInteger totalChars = new AtomicInteger(0);
        final AtomicBoolean truncated = new AtomicBoolean(false);
    }

    public ChatEngine(DcbStore store, ShizukuManager fs, McpManager mcp, OAuthManager oauth, Skills skills, EventSink sink) {
        this.store = store;
        this.fs = fs;
        this.mcp = mcp;
        this.oauth = oauth;
        this.skills = skills;
        this.sink = sink;
        this.tools = new Tools(fs, mcp);
        this.approvals = new ApprovalManager((channel, payload) -> this.sink.emit(channel, payload));
    }

    public ApprovalManager getApprovals() {
        return approvals;
    }

    public ExecutorService getRequestPool() {
        return requestPool;
    }

    public void shutdown() {
        for (LlmClient.CancelToken token : runningRequests.values()) token.abort();
        runningRequests.clear();
        for (TerminalEntry entry : terminalProcesses.values()) {
            try {
                entry.aborted = true;
            } catch (Throwable ignored) {
            }
        }
        terminalProcesses.clear();
        approvals.cancelAll();
        try {
            mcp.killAll();
        } catch (Throwable ignored) {
        }
        requestPool.shutdownNow();
        scheduler.shutdownNow();
    }

    /* ------------------------------ 初始化信息 ------------------------------ */

    public JSONObject initInfo(boolean darkMode) {
        JSONObject config = store.readConfig();
        JSONArray providers = config.optJSONArray("providers");
        JSONObject info = new JSONObject();
        try {
            info.put("config", config);
            info.put("hasDir", true);
            info.put("onboarded", config.optBoolean("onboarded", false) && providers != null && providers.length() > 0);
            info.put("version", "1.8.1");
            info.put("platform", "android");
            JSONObject paths = new JSONObject();
            paths.put("dataDir", store.getDataDir().getAbsolutePath());
            paths.put("config", store.getConfigFile().getAbsolutePath());
            paths.put("mcp", store.getMcpFile().getAbsolutePath());
            paths.put("skills", store.getSkillsDir().getAbsolutePath());
            paths.put("oauth", store.getOauthFile().getAbsolutePath());
            info.put("paths", paths);
            info.put("darkMode", darkMode);
        } catch (Exception ignored) {
        }
        return info;
    }

    /* ------------------------------ 账号与审查 ------------------------------ */

    private JSONObject resolveProviderAuth(JSONObject provider) throws Exception {
        JSONObject out = new JSONObject();
        if ("oauth".equals(provider.optString("authMode", "")) && !provider.optString("oauthProvider", "").isEmpty()) {
            out.put("apiKey", oauth.getAccessToken(provider.optString("oauthProvider", "")));
            out.put("authType", "oauth");
        } else {
            out.put("apiKey", provider.optString("apiKey", ""));
            out.put("authType", "apiKey");
        }
        return out;
    }

    private JSONObject resolveReviewer(JSONObject config, String providerId) {
        JSONArray providers = config.optJSONArray("providers");
        if (providers == null) return null;
        JSONObject own = null;
        for (int i = 0; i < providers.length(); i++) {
            JSONObject provider = providers.optJSONObject(i);
            if (provider == null) continue;
            if (provider.optString("id", "").equals(providerId)) own = provider;
        }
        if (usableReviewer(own)) {
            JSONObject out = new JSONObject();
            try {
                out.put("provider", own);
                out.put("modelId", own.optString("reviewModelId", ""));
                out.put("source", "own");
            } catch (Exception ignored) {
            }
            return out;
        }
        JSONObject fallback = providers.optJSONObject(0);
        if (usableReviewer(fallback)) {
            JSONObject out = new JSONObject();
            try {
                out.put("provider", fallback);
                out.put("modelId", fallback.optString("reviewModelId", ""));
                out.put("source", "default");
            } catch (Exception ignored) {
            }
            return out;
        }
        return null;
    }

    private static boolean usableReviewer(JSONObject provider) {
        if (provider == null) return false;
        String reviewId = provider.optString("reviewModelId", "");
        if (reviewId.isEmpty()) return false;
        JSONArray models = provider.optJSONArray("models");
        if (models == null) return false;
        for (int i = 0; i < models.length(); i++) {
            JSONObject model = models.optJSONObject(i);
            if (model != null && reviewId.equals(model.optString("id", ""))) return true;
        }
        return false;
    }

    private String summarizeArgs(JSONObject args) {
        if (args == null) return "";
        try {
            JSONObject copy = DcbStore.deepCopy(args);
            if (copy.has("content") && copy.opt("content") instanceof String) {
                String content = copy.optString("content", "");
                if (content.length() > 1200) {
                    copy.put("content", content.substring(0, 1200) + "…（共 " + content.length() + " 字符）");
                }
            }
            String text = copy.toString();
            if (text.length() > 2000) text = text.substring(0, 2000) + "…";
            return text;
        } catch (Exception e) {
            return "";
        }
    }

    private JSONObject reviewOperation(JSONObject config, String providerId, String kind, String name, JSONObject args, String command, String workspace) {
        JSONObject result = new JSONObject();
        try {
            JSONObject reviewer = resolveReviewer(config, providerId);
            if (reviewer == null) {
                result.put("decision", "review");
                result.put("reason", "尚未配置自动审查模型，需要你确认");
                result.put("reviewer", JSONObject.NULL);
                result.put("modelId", JSONObject.NULL);
                return result;
            }
            JSONObject provider = reviewer.optJSONObject("provider");
            String modelId = reviewer.optString("modelId", "");
            LlmClient.CancelToken token = new LlmClient.CancelToken();
            ScheduledFuture<?> timer = scheduler.schedule(token::abort, 25, TimeUnit.SECONDS);
            try {
                JSONObject auth = resolveProviderAuth(provider);
                JSONArray messages = new JSONArray();
                JSONObject sys = new JSONObject();
                sys.put("role", "system");
                sys.put("content", REVIEW_SYSTEM);
                messages.put(sys);
                StringBuilder content = new StringBuilder();
                content.append("操作类型：").append("terminal".equals(kind) ? "终端命令" : "工具调用").append('\n');
                content.append("操作名称：").append(name).append('\n');
                if (command != null && !command.isEmpty()) content.append("命令：").append(command).append('\n');
                content.append("工作空间：").append(workspace == null || workspace.isEmpty() ? "（未选择）" : workspace).append('\n');
                if (args != null && args.length() > 0) content.append("参数：").append(summarizeArgs(args)).append('\n');
                content.append("请判断这次操作是否安全。");
                JSONObject user = new JSONObject();
                user.put("role", "user");
                user.put("content", content.toString());
                messages.put(user);
                LlmClient.Result res = LlmClient.streamChat(
                        provider.optString("protocol", "openai"), provider.optString("baseUrl", ""),
                        auth.optString("apiKey", ""), auth.optString("authType", "apiKey"), modelId,
                        messages, null, 0, REVIEW_SYSTEM_LENGTH, false, null, token);
                String text = res.content == null ? "" : res.content.trim();
                String decision = "review";
                String reason = text.length() > 160 ? text.substring(0, 160) : text;
                if (reason.isEmpty()) reason = "审查模型未给出结论";
                int left = text.indexOf('{');
                int right = text.lastIndexOf('}');
                if (left != -1 && right > left) {
                    try {
                        JSONObject parsed = new JSONObject(text.substring(left, right + 1));
                        if ("allow".equalsIgnoreCase(parsed.optString("decision", ""))) decision = "allow";
                        if (!parsed.optString("reason", "").isEmpty()) {
                            String r = parsed.optString("reason", "");
                            reason = r.length() > 200 ? r.substring(0, 200) : r;
                        }
                    } catch (Exception ignored) {
                    }
                }
                result.put("decision", decision);
                result.put("reason", reason);
                result.put("reviewer", provider.optString("name", ""));
                result.put("modelId", modelId);
                result.put("source", reviewer.optString("source", "own"));
            } catch (Exception err) {
                result.put("decision", "review");
                String message = err.getMessage() == null ? "未知错误" : err.getMessage();
                result.put("reason", "自动审查失败：" + message);
                result.put("reviewer", provider != null ? provider.optString("name", "") : "");
                result.put("modelId", modelId);
                result.put("source", reviewer.optString("source", "own"));
            } finally {
                timer.cancel(false);
            }
        } catch (Exception e) {
            try {
                result.put("decision", "review");
                result.put("reason", "自动审查失败：" + e.getMessage());
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    private String describeOperation(String kind, String name, JSONObject args, String command) {
        List<String> lines = new ArrayList<>();
        if ("terminal".equals(kind)) {
            lines.add("命令：" + (command == null ? "" : command));
            return joinLines(lines);
        }
        lines.add("工具：" + name);
        if (args != null) {
            if (!args.optString("path", "").isEmpty()) lines.add("路径：" + args.optString("path", ""));
            if (!args.optString("url", "").isEmpty()) lines.add("地址：" + args.optString("url", ""));
            if (!args.optString("command", "").isEmpty()) lines.add("命令：" + args.optString("command", ""));
            if (!args.optString("name", "").isEmpty()) lines.add("名称：" + args.optString("name", ""));
        }
        String body = summarizeArgs(args);
        if (!body.isEmpty() && !"{}".equals(body)) lines.add("参数：" + body);
        return joinLines(lines);
    }

    private static String joinLines(List<String> lines) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(lines.get(i));
        }
        return sb.toString();
    }

    private interface ApprovalNotify {
        void on(JSONObject event);
    }

    private JSONObject requestOperationApproval(String kind, String name, JSONObject args, String command, String workspace,
                                                String permission, String providerId, String toolId, ApprovalNotify notify) {
        JSONObject result = new JSONObject();
        try {
            if ("full".equals(permission)) {
                result.put("allow", true);
                result.put("source", "full");
                result.put("review", JSONObject.NULL);
                return result;
            }
            if (!"normal".equals(permission) && !"auto".equals(permission)) {
                result.put("allow", false);
                result.put("source", "none");
                result.put("review", JSONObject.NULL);
                result.put("reason", "当前权限禁止该操作");
                return result;
            }
            JSONObject config = store.readConfig();

            if ("normal".equals(permission)) {
                if (notify != null) {
                    JSONObject ev = new JSONObject();
                    ev.put("type", "waiting");
                    ev.put("toolId", toolId == null ? JSONObject.NULL : toolId);
                    ev.put("name", name);
                    ev.put("kind", kind);
                    ev.put("permission", permission);
                    notify.on(ev);
                }
                JSONObject payload = new JSONObject();
                payload.put("kind", kind);
                payload.put("permission", permission);
                payload.put("title", "terminal".equals(kind) ? "AI 请求执行终端命令" : "AI 请求执行操作");
                payload.put("operation", name);
                payload.put("detail", describeOperation(kind, name, args, command));
                payload.put("command", command == null ? "" : command);
                payload.put("workspace", workspace == null ? "" : workspace);
                payload.put("review", "");
                payload.put("reviewer", "");
                payload.put("reviewModel", "");
                ApprovalManager.Decision decision = approvals.ask(payload);
                result.put("allow", decision.allow);
                result.put("source", "user");
                result.put("review", JSONObject.NULL);
                if (!decision.allow) result.put("reason", decision.reason);
                else result.put("reason", "");
                return result;
            }

            // 自动审查
            if (notify != null) {
                JSONObject ev = new JSONObject();
                ev.put("type", "review-start");
                ev.put("toolId", toolId == null ? JSONObject.NULL : toolId);
                ev.put("name", name);
                ev.put("kind", kind);
                notify.on(ev);
            }
            JSONObject review = reviewOperation(config, providerId == null || providerId.isEmpty() ? config.optString("activeProviderId", "") : providerId,
                    kind, name, args, command, workspace);
            if (notify != null) {
                JSONObject ev = new JSONObject();
                ev.put("type", "review");
                ev.put("toolId", toolId == null ? JSONObject.NULL : toolId);
                ev.put("name", name);
                ev.put("kind", kind);
                ev.put("decision", review.optString("decision", "review"));
                ev.put("reason", review.optString("reason", ""));
                ev.put("reviewer", review.optString("reviewer", ""));
                ev.put("modelId", review.optString("modelId", ""));
                notify.on(ev);
            }
            if ("allow".equals(review.optString("decision", ""))) {
                result.put("allow", true);
                result.put("source", "auto");
                result.put("review", review);
                return result;
            }
            JSONObject payload = new JSONObject();
            payload.put("kind", kind);
            payload.put("permission", permission);
            payload.put("title", "terminal".equals(kind) ? "AI 请求执行终端命令" : "AI 请求执行操作");
            payload.put("operation", name);
            payload.put("detail", describeOperation(kind, name, args, command));
            payload.put("command", command == null ? "" : command);
            payload.put("workspace", workspace == null ? "" : workspace);
            payload.put("review", review.optString("reason", ""));
            payload.put("reviewer", review.optString("reviewer", ""));
            payload.put("reviewModel", review.optString("modelId", ""));
            ApprovalManager.Decision decision = approvals.ask(payload);
            result.put("allow", decision.allow);
            result.put("source", "user");
            result.put("review", review);
            if (!decision.allow) result.put("reason", decision.reason);
            else result.put("reason", "");
            return result;
        } catch (Exception e) {
            try {
                result.put("allow", false);
                result.put("source", "error");
                result.put("reason", "授权流程失败：" + e.getMessage());
                result.put("review", JSONObject.NULL);
            } catch (Exception ignored) {
            }
            return result;
        }
    }

    private boolean looksUnfinishedWork(LlmClient.Result result) {
        if (result == null) return true;
        if ("length".equals(result.finishReason)) return true;
        String text = result.content == null ? "" : result.content.trim();
        if (text.isEmpty()) return true;
        String tail = text.length() > 520 ? text.substring(text.length() - 520) : text;
        return UNFINISHED_PATTERN.matcher(tail).find();
    }

    private static String systemPromptFor(String mode, String permission, String workspace, String customPrompt, JSONObject skill, JSONArray agents) {
        List<String> parts = new ArrayList<>();
        parts.add("你是 DgxayCode 应用内置的 AI 助手。回答使用简体中文（除非用户使用其他语言），结构清晰，尽量简洁，合理使用 Markdown。");
        if (skill != null && !skill.optString("content", "").isEmpty()) {
            parts.add("【本对话启用的技能：" + skill.optString("name", "") + "】\n" + skill.optString("content", ""));
        }
        if ("work".equals(mode) && agents != null && agents.length() > 0) {
            StringBuilder sb = new StringBuilder("【本对话启用的 Agent】");
            for (int i = 0; i < agents.length(); i++) {
                JSONObject agent = agents.optJSONObject(i);
                if (agent == null) continue;
                sb.append("\n• ").append(agent.optString("name", "")).append("：").append(agent.optString("prompt", ""));
            }
            parts.add(sb.toString());
        }
        if (customPrompt != null && !customPrompt.trim().isEmpty()) {
            parts.add("用户自定义指令：\n" + customPrompt.trim());
        }

        if (!"work".equals(mode)) {
            parts.add("当前为「对话模式」：不提供文件系统与终端工具，直接通过文字回答用户。");
            if (!"none".equals(permission)) {
                parts.add("如果用户明确要求安装 MCP server，可以调用 install_mcp_server 保存启动配置，并提示用户前往「设置 → MCP」启动。");
            }
            return joinParagraphs(parts);
        }

        parts.add("当前为「工作模式」。工作空间目录：" + (workspace == null || workspace.isEmpty() ? "（尚未选择）" : workspace) + "。");
        if ("none".equals(permission)) {
            parts.add("权限级别：无权限。你只能以只读方式访问工作空间内的文件，禁止修改/创建/删除文件，禁止联网，禁止执行命令。" +
                    "如果用户要求写入文件、联网或执行命令，请说明需要切换到「普通权限」「自动审查」或「完全权限」。");
        } else if ("normal".equals(permission)) {
            parts.add("权限级别：普通权限。你拥有全部能力：可以读写任意文件、执行终端命令、访问网络。" +
                    "但每一次工具调用或终端命令都会先弹出授权请求，必须由用户点击允许后才能执行；如果用户拒绝，不要重试，改用已经获得的信息回答。");
        } else if ("auto".equals(permission)) {
            parts.add("权限级别：自动审查。你拥有全部能力：可以读写任意文件、执行终端命令、访问网络。" +
                    "每一次操作会先由自动审查模型判断风险，安全操作自动放行，可疑操作转交用户确认；如果被拒绝，不要重试。");
        } else {
            parts.add("权限级别：完全权限。你可以执行终端命令、访问任意文件、无限制联网，不再经过审查或询问。执行破坏性操作前请先向用户确认。");
        }

        parts.add("安装 MCP：如果用户明确要求安装 MCP server，调用 install_mcp_server 保存启动配置，完成后提示用户前往「设置 → MCP」点击启动。不要伪造安装结果。");

        if (workspace != null && !workspace.isEmpty()) {
            parts.add("工作模式规则：\n" +
                    "1. 需要查看或修改文件时，必须调用工具，不要凭空假设文件内容；修改前先 read_file。\n" +
                    "2. 所有生成的文件必须保存到工作空间内，优先使用相对路径。\n" +
                    "3. 完成任务后用简短的中文总结你创建/修改了哪些文件。\n" +
                    "4. 手机上的文件与终端命令通过 Shizuku（ADB 权限）访问；若工具返回 Shizuku 未授权，请让用户前往「设置 → 数据与关于 → Shizuku 权限」完成授权，不要反复重试。\n\n" +
                    "【任务执行纪律】\n" +
                    "• 收到目标后先拆成可执行步骤，然后立刻调用工具开始执行。禁止只输出计划、承诺或“接下来我会…”。\n" +
                    "• 在任务真正完成之前不得停止，也不要等待用户说“继续”。每次工具返回后自动进入下一步，直到所有步骤都完成。\n" +
                    "• 需要多次读写、多个文件或多个命令时，连续执行完再结束；不要做完一步就交差。\n" +
                    "• 工具报错时先分析原因并换一种方式重试；只有缺少必要信息、权限被拒绝或任务确实无法继续时才可停下，并说明具体阻塞点。\n" +
                    "• 结束前做一次验证：重新读取关键文件、检查命令输出或运行必要测试。\n" +
                    "• 全部完成后，再用简短列表报告已完成内容与验证结果。未完成时禁止输出结束语或“如需继续请告诉我”。");
        } else {
            parts.add("尚未选择工作空间时，请不要调用任何文件工具，提示用户先在工作空间列表中选择文件夹。");
        }
        return joinParagraphs(parts);
    }

    private static String joinParagraphs(List<String> parts) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append("\n\n");
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    private static JSONArray normalizeHistory(JSONArray messages) {
        JSONArray out = new JSONArray();
        if (messages == null) return out;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject message = messages.optJSONObject(i);
            if (message == null) continue;
            String role = message.optString("role", "");
            if (!"user".equals(role) && !"assistant".equals(role)) continue;
            Object content = message.opt("content");
            if (!(content instanceof String) || ((String) content).trim().isEmpty()) continue;
            try {
                JSONObject item = new JSONObject();
                item.put("role", role);
                item.put("content", content);
                out.put(item);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static JSONObject findProvider(JSONObject config, String providerId) {
        JSONArray providers = config.optJSONArray("providers");
        if (providers == null) return null;
        for (int i = 0; i < providers.length(); i++) {
            JSONObject provider = providers.optJSONObject(i);
            if (provider != null && provider.optString("id", "").equals(providerId)) return provider;
        }
        return null;
    }

    private static JSONObject findModel(JSONArray models, String modelId) {
        if (models == null) return null;
        for (int i = 0; i < models.length(); i++) {
            JSONObject model = models.optJSONObject(i);
            if (model != null && model.optString("id", "").equals(modelId)) return model;
        }
        return null;
    }

    private static JSONArray copyArray(JSONArray source) {
        return source == null ? new JSONArray() : DcbStore.deepCopy(source);
    }

    private static void putAll(JSONObject target, JSONObject source) {
        if (source == null) return;
        Iterator<String> keys = source.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            try {
                target.put(key, source.opt(key));
            } catch (Exception ignored) {
            }
        }
    }

    /* ------------------------------ 聊天事件批量发送 ------------------------------ */

    private class ChatEmitter {
        final String requestId;
        final StringBuilder pendingDelta = new StringBuilder();
        final StringBuilder pendingReasoning = new StringBuilder();
        ScheduledFuture<?> flushFuture = null;

        ChatEmitter(String requestId) {
            this.requestId = requestId;
        }

        synchronized void delta(String text) {
            if (text == null || text.isEmpty()) return;
            pendingDelta.append(text);
            ensureFlush();
        }

        synchronized void reasoning(String text) {
            if (text == null || text.isEmpty()) return;
            pendingReasoning.append(text);
            ensureFlush();
        }

        private void ensureFlush() {
            if (flushFuture != null && !flushFuture.isDone()) return;
            flushFuture = scheduler.schedule(this::flush, 30, TimeUnit.MILLISECONDS);
        }

        synchronized void flush() {
            flushFuture = null;
            if (pendingDelta.length() > 0) {
                String text = pendingDelta.toString();
                pendingDelta.setLength(0);
                JSONObject data = new JSONObject();
                try {
                    data.put("text", text);
                } catch (Exception ignored) {
                }
                sendNow("delta", data);
            }
            if (pendingReasoning.length() > 0) {
                String text = pendingReasoning.toString();
                pendingReasoning.setLength(0);
                JSONObject data = new JSONObject();
                try {
                    data.put("text", text);
                } catch (Exception ignored) {
                }
                sendNow("reasoning", data);
            }
        }

        synchronized void emit(String type, JSONObject data) {
            if ("delta".equals(type) || "reasoning".equals(type)) {
                String text = data == null ? "" : data.optString("text", "");
                if ("delta".equals(type)) delta(text);
                else reasoning(text);
                return;
            }
            flush();
            sendNow(type, data);
        }

        void sendNow(String type, JSONObject data) {
            JSONObject event = new JSONObject();
            try {
                event.put("requestId", requestId);
                event.put("type", type);
                putAll(event, data);
            } catch (Exception ignored) {
            }
            sink.emit("chat:event", event);
        }
    }

    /* ------------------------------ 聊天发送 ------------------------------ */

    public JSONObject chatSend(String requestId, JSONObject payload) throws Exception {
        if (payload == null) payload = new JSONObject();
        JSONObject config = store.readConfig();
        JSONObject provider = findProvider(config, payload.optString("providerId", ""));
        if (provider == null) throw new IOException("未找到对应的供应商，请到设置中检查配置");

        String modelId = payload.optString("modelId", "");
        JSONArray providerModels = provider.optJSONArray("models");
        if (modelId.isEmpty()) {
            String activeModelId = config.optString("activeModelId", "");
            JSONObject activeModel = findModel(providerModels, activeModelId);
            if (activeModel != null) modelId = activeModelId;
            else if (providerModels != null && providerModels.length() > 0) {
                JSONObject first = providerModels.optJSONObject(0);
                if (first != null) modelId = first.optString("id", "");
            }
        }
        if (modelId.isEmpty()) throw new IOException("该供应商下没有可用模型，请先在设置中添加模型");

        String mode = "work".equals(payload.optString("mode", "")) ? "work" : "chat";
        String permission = payload.optString("permission", "normal");
        if (!"none".equals(permission) && !"normal".equals(permission) && !"auto".equals(permission) && !"full".equals(permission)) {
            permission = "normal";
        }
        String workspace = payload.optString("workspace", "").trim();
        if (!workspace.isEmpty()) {
            try {
                if (!"D".equals(fs.stat(workspace)[0])) workspace = "";
            } catch (Exception ignored) {
                // Shizuku 尚未授权时保留工作空间，调用工具时会给出明确的授权提示
            }
        }

        boolean useTools = "work".equals(mode) && !workspace.isEmpty();
        JSONArray toolDefs = new JSONArray();
        if (useTools) {
            toolDefs = Tools.toolsFor(permission);
        } else if (!"none".equals(permission)) {
            JSONObject def = Tools.definition("install_mcp_server");
            if (def != null) toolDefs.put(def);
        }

        String skillName = payload.optString("skill", "").trim();
        JSONObject activeSkill = skillName.isEmpty() ? null : skills.readSkill(skillName);
        JSONArray agentIds = payload.optJSONArray("agents");
        JSONArray activeAgents = new JSONArray();
        if ("work".equals(mode) && agentIds != null) {
            JSONArray configAgents = config.optJSONArray("agents");
            if (configAgents != null) {
                for (int i = 0; i < agentIds.length() && activeAgents.length() < 6; i++) {
                    String id = agentIds.optString(i, "");
                    for (int j = 0; j < configAgents.length(); j++) {
                        JSONObject agent = configAgents.optJSONObject(j);
                        if (agent != null && agent.optString("id", "").equals(id)) {
                            activeAgents.put(agent);
                            break;
                        }
                    }
                }
            }
        }

        JSONArray apiMessages = new JSONArray();
        JSONObject systemMessage = new JSONObject();
        systemMessage.put("role", "system");
        systemMessage.put("content", systemPromptFor(mode, permission, workspace, config.optJSONObject("chat") == null ? "" : config.optJSONObject("chat").optString("systemPrompt", ""), activeSkill, activeAgents));
        apiMessages.put(systemMessage);
        JSONArray history = normalizeHistory(payload.optJSONArray("messages"));
        for (int i = 0; i < history.length(); i++) apiMessages.put(history.opt(i));

        ChatEmitter emitter = new ChatEmitter(requestId);
        LlmClient.CancelToken controller = new LlmClient.CancelToken();
        runningRequests.put(requestId, controller);

        StringBuilder finalText = new StringBuilder();
        StringBuilder reasoningText = new StringBuilder();
        JSONObject totalUsage = null;
        JSONArray toolLog = new JSONArray();
        JSONArray files = new JSONArray();
        boolean aborted = false;

        JSONObject chatSettings = config.optJSONObject("chat");
        double temperature = chatSettings == null ? 0.7 : chatSettings.optDouble("temperature", 0.7);
        boolean stream = chatSettings == null || chatSettings.optBoolean("stream", true);
        int settingsMaxTokens = chatSettings == null ? 4096 : chatSettings.optInt("maxTokens", 4096);
        JSONObject modelConfig = findModel(providerModels, modelId);
        int modelMaxTokens = modelConfig == null ? 0 : modelConfig.optInt("maxTokens", 0);
        int maxTokens = modelMaxTokens > 0 ? modelMaxTokens : settingsMaxTokens;

        try {
            JSONObject providerAuth = resolveProviderAuth(provider);
            int maxSteps = useTools ? 24 : 8;
            int continuationCount = 0;

            for (int step = 0; step < maxSteps; step++) {
                JSONObject status = new JSONObject();
                status.put("text", step == 0 ? "正在生成" : "正在继续处理");
                emitter.emit("status", status);

                final String stepText = finalText.toString();
                final String stepReasoning = reasoningText.toString();
                final String[] stepContentHolder = {""};
                LlmClient.Result result = LlmClient.streamChat(
                        provider.optString("protocol", "openai"), provider.optString("baseUrl", ""),
                        providerAuth.optString("apiKey", ""), providerAuth.optString("authType", "apiKey"), modelId,
                        apiMessages, toolDefs, temperature, maxTokens, stream,
                        new LlmClient.Callbacks() {
                            @Override
                            public void onDelta(String text) {
                                finalText.append(text);
                                stepContentHolder[0] += text;
                                emitter.delta(text);
                            }

                            @Override
                            public void onReasoning(String text) {
                                reasoningText.append(text);
                                emitter.reasoning(text);
                            }
                        }, controller);
                if (result.usage != null) totalUsage = result.usage;

                if (result.toolCalls != null && result.toolCalls.length() > 0) {
                    JSONArray calls = new JSONArray();
                    for (int c = 0; c < result.toolCalls.length(); c++) {
                        JSONObject call = result.toolCalls.optJSONObject(c);
                        if (call == null) continue;
                        JSONObject fn = call.optJSONObject("function");
                        if (fn == null || fn.optString("name", "").isEmpty()) continue;
                        JSONObject normalized = new JSONObject();
                        String id = call.optString("id", "");
                        normalized.put("id", id.isEmpty() ? "call_" + step + "_" + calls.length() : id);
                        normalized.put("type", "function");
                        JSONObject f = new JSONObject();
                        f.put("name", fn.optString("name", ""));
                        String args = fn.optString("arguments", "");
                        f.put("arguments", args.isEmpty() ? "{}" : args);
                        normalized.put("function", f);
                        calls.put(normalized);
                    }
                    if (calls.length() == 0) break;

                    JSONObject assistantMsg = new JSONObject();
                    assistantMsg.put("role", "assistant");
                    assistantMsg.put("content", result.content == null || result.content.isEmpty() ? JSONObject.NULL : result.content);
                    assistantMsg.put("tool_calls", calls);
                    apiMessages.put(assistantMsg);

                    for (int c = 0; c < calls.length(); c++) {
                        JSONObject call = calls.optJSONObject(c);
                        JSONObject fn = call.optJSONObject("function");
                        String toolId = "t_" + System.currentTimeMillis() + "_" + randomHex(6);
                        final String name = fn.optString("name", "");
                        String argsText = fn.optString("arguments", "{}");

                        JSONObject runningTool = new JSONObject();
                        runningTool.put("id", toolId);
                        runningTool.put("name", name);
                        runningTool.put("status", "running");
                        runningTool.put("args", argsText);
                        emitter.emit("tool", runningTool);

                        String output = "";
                        boolean ok = true;
                        final JSONObject[] lastReview = {null};
                        try {
                            JSONObject args = argsText.trim().isEmpty() ? new JSONObject() : new JSONObject(argsText);
                            final String providerId = provider.optString("id", "");
                            final String finalWorkspace = workspace;
                            final String finalPermission = permission;
                            final String finalToolId = toolId;
                            Tools.Ctx ctx = new Tools.Ctx();
                            ctx.permission = finalPermission;
                            ctx.workspace = finalWorkspace;
                            ctx.requestApproval = (operationName, operationArgs) -> {
                                JSONObject approval = requestOperationApproval("tool", operationName, operationArgs, null, finalWorkspace,
                                        finalPermission, providerId, finalToolId, event -> {
                                            JSONObject data = new JSONObject();
                                            putAll(data, event);
                                            String type = data.optString("type", "");
                                            data.remove("type");
                                            emitter.emit(type, data);
                                        });
                                lastReview[0] = approval;
                                return approval.optBoolean("allow", false);
                            };
                            ctx.onFile = file -> {
                                files.put(file);
                                emitter.emit("file", file);
                            };
                            output = tools.execute(name, args, ctx);
                        } catch (Exception err) {
                            ok = false;
                            output = "Error: " + (err.getMessage() == null ? err.toString() : err.getMessage());
                        }

                        JSONObject reviewSummary = null;
                        if (lastReview[0] != null) {
                            JSONObject lr = lastReview[0];
                            JSONObject review = lr.optJSONObject("review");
                            reviewSummary = new JSONObject();
                            reviewSummary.put("source", lr.optBoolean("allow", false) ? lr.optString("source", "user") : "denied");
                            reviewSummary.put("decision", review != null ? review.optString("decision", "allow") : (lr.optBoolean("allow", false) ? "allow" : "review"));
                            reviewSummary.put("reason", review != null ? review.optString("reason", "") : lr.optString("reason", ""));
                        }
                        JSONObject logItem = new JSONObject();
                        logItem.put("id", toolId);
                        logItem.put("name", name);
                        logItem.put("args", argsText);
                        logItem.put("ok", ok);
                        logItem.put("output", output);
                        if (reviewSummary != null) logItem.put("review", reviewSummary);
                        logItem.put("at", System.currentTimeMillis());
                        toolLog.put(logItem);

                        JSONObject doneTool = new JSONObject();
                        doneTool.put("id", toolId);
                        doneTool.put("name", name);
                        doneTool.put("status", ok ? "ok" : "error");
                        doneTool.put("output", output.length() > 4000 ? output.substring(0, 4000) : output);
                        if (reviewSummary != null) doneTool.put("review", reviewSummary);
                        emitter.emit("tool", doneTool);

                        JSONObject toolMsg = new JSONObject();
                        toolMsg.put("role", "tool");
                        toolMsg.put("tool_call_id", call.optString("id", ""));
                        toolMsg.put("content", output);
                        apiMessages.put(toolMsg);
                    }
                    if (finalText.length() > 0) {
                        finalText.append("\n\n");
                        JSONObject data = new JSONObject();
                        data.put("text", "\n\n");
                        emitter.emit("delta", data);
                    }
                    continue;
                }

                if ("work".equals(mode) && useTools && continuationCount < 2 && step < maxSteps - 1 && looksUnfinishedWork(result)) {
                    continuationCount++;
                    if (result.content != null && !result.content.isEmpty()) {
                        JSONObject msg = new JSONObject();
                        msg.put("role", "assistant");
                        msg.put("content", result.content);
                        apiMessages.put(msg);
                    }
                    JSONObject nudge = new JSONObject();
                    nudge.put("role", "user");
                    nudge.put("content", "继续执行，直到任务全部完成。不要只描述计划或承诺下一步，直接调用工具完成剩余步骤；完成后先验证结果，再给出简短总结。");
                    apiMessages.put(nudge);
                    if (finalText.length() > 0) {
                        finalText.append("\n\n");
                        JSONObject data = new JSONObject();
                        data.put("text", "\n\n");
                        emitter.emit("delta", data);
                    }
                    JSONObject continueStatus = new JSONObject();
                    continueStatus.put("text", "正在继续完成任务");
                    emitter.emit("status", continueStatus);
                    continue;
                }
                break;
            }

            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("requestId", requestId);
            out.put("text", finalText.toString());
            out.put("reasoning", reasoningText.toString());
            out.put("usage", totalUsage == null ? JSONObject.NULL : totalUsage);
            out.put("toolLog", toolLog);
            out.put("files", files);
            return out;
        } catch (Exception err) {
            boolean isAbort = err instanceof LlmClient.AbortedException || err instanceof LlmClient.CancelledException || controller.isAborted();
            if (isAbort) {
                aborted = true;
                emitter.emit("aborted", new JSONObject());
                JSONObject out = new JSONObject();
                out.put("ok", false);
                out.put("aborted", true);
                out.put("requestId", requestId);
                out.put("text", finalText.toString());
                out.put("reasoning", reasoningText.toString());
                out.put("usage", totalUsage == null ? JSONObject.NULL : totalUsage);
                out.put("toolLog", toolLog);
                out.put("files", files);
                return out;
            }
            String message = err.getMessage() == null ? err.toString() : err.getMessage();
            JSONObject error = new JSONObject();
            error.put("message", message);
            emitter.emit("error", error);
            JSONObject out = new JSONObject();
            out.put("ok", false);
            out.put("requestId", requestId);
            out.put("error", message);
            out.put("text", finalText.toString());
            out.put("reasoning", reasoningText.toString());
            out.put("usage", totalUsage == null ? JSONObject.NULL : totalUsage);
            out.put("toolLog", toolLog);
            out.put("files", files);
            return out;
        } finally {
            emitter.flush();
            runningRequests.remove(requestId);
            JSONObject end = new JSONObject();
            try {
                end.put("aborted", aborted);
            } catch (Exception ignored) {
            }
            emitter.emit("end", end);
        }
    }

    private static String randomHex(int len) {
        String chars = "0123456789abcdef";
        StringBuilder sb = new StringBuilder();
        java.util.Random random = new java.util.Random();
        for (int i = 0; i < len; i++) sb.append(chars.charAt(random.nextInt(chars.length())));
        return sb.toString();
    }

    public boolean chatAbort(String requestId) {
        LlmClient.CancelToken token = runningRequests.get(requestId);
        if (token == null) return false;
        token.abort();
        return true;
    }

    public boolean respondPermission(String id, String decision) {
        return approvals.respond(id, decision);
    }

    /* ------------------------------ 模型列表 / 压缩 / 优化 ------------------------------ */

    public JSONArray fetchModels(JSONObject payload) throws Exception {
        if (payload == null) payload = new JSONObject();
        String baseUrl = payload.optString("baseUrl", "");
        String apiKey = payload.optString("apiKey", "");
        String protocol = payload.optString("protocol", "openai");
        String authMode = payload.optString("authMode", "apiKey");
        String oauthProvider = payload.optString("oauthProvider", "");
        String token = apiKey;
        String authType = "apiKey";
        if ("oauth".equals(authMode) && !oauthProvider.isEmpty()) {
            token = oauth.getAccessToken(oauthProvider);
            authType = "oauth";
        }
        LlmClient.CancelToken cancel = new LlmClient.CancelToken();
        ScheduledFuture<?> timer = scheduler.schedule(cancel::abort, 20, TimeUnit.SECONDS);
        try {
            return LlmClient.listModels(baseUrl, token, protocol, authType, cancel);
        } catch (LlmClient.AbortedException e) {
            throw new IOException("拉取模型列表超时，请检查 Base URL 与网络");
        } catch (Exception e) {
            if (cancel.isAborted()) throw new IOException("拉取模型列表超时，请检查 Base URL 与网络");
            throw e;
        } finally {
            timer.cancel(false);
        }
    }

    public JSONObject compressContext(JSONObject payload) throws Exception {
        if (payload == null) payload = new JSONObject();
        JSONObject config = store.readConfig();
        JSONArray providers = config.optJSONArray("providers");
        JSONObject provider = null;
        if (providers != null) {
            String wanted = payload.optString("providerId", "");
            for (int i = 0; i < providers.length(); i++) {
                JSONObject item = providers.optJSONObject(i);
                if (item != null && item.optString("id", "").equals(wanted)) {
                    provider = item;
                    break;
                }
            }
            if (provider == null) provider = providers.optJSONObject(0);
        }
        String modelId = payload.optString("modelId", "");
        if (modelId.isEmpty() && provider != null) {
            JSONArray models = provider.optJSONArray("models");
            if (models != null && models.length() > 0) {
                JSONObject first = models.optJSONObject(0);
                if (first != null) modelId = first.optString("id", "");
            }
        }
        if (provider == null || modelId.isEmpty()) throw new IOException("没有可用模型，无法压缩上下文");

        JSONArray history = normalizeHistory(payload.optJSONArray("messages"));
        if (history.length() == 0) {
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("summary", "");
            out.put("usage", JSONObject.NULL);
            return out;
        }
        StringBuilder transcriptBuilder = new StringBuilder();
        for (int i = 0; i < history.length(); i++) {
            JSONObject message = history.optJSONObject(i);
            if (message == null) continue;
            if (transcriptBuilder.length() > 0) transcriptBuilder.append("\n\n");
            transcriptBuilder.append("user".equals(message.optString("role")) ? "用户：" : "助手：").append(message.optString("content", ""));
        }
        String transcript = transcriptBuilder.toString();
        if (transcript.length() > 150000) transcript = transcript.substring(transcript.length() - 150000);

        JSONObject auth = resolveProviderAuth(provider);
        JSONArray messages = new JSONArray();
        JSONObject sys = new JSONObject();
        sys.put("role", "system");
        sys.put("content", "你是上下文压缩器。把长对话压缩成一份可供后续继续工作的摘要。只输出摘要正文，不要寒暄，不要代码块围栏。");
        messages.put(sys);
        JSONObject user = new JSONObject();
        user.put("role", "user");
        user.put("content", "请压缩下面的对话。必须保留：用户目标与偏好、关键事实与数字、已做出的决定、涉及的文件路径与代码位置、未完成事项、重要工具结果。删除寒暄、重复解释和无关内容。用简体中文输出，控制在 800 字以内。\n\n" + transcript);
        messages.put(user);
        JSONObject chatSettings = config.optJSONObject("chat");
        int maxTokens = Math.min(2048, chatSettings == null ? 2048 : chatSettings.optInt("maxTokens", 2048));
        LlmClient.Result result = LlmClient.streamChat(provider.optString("protocol", "openai"), provider.optString("baseUrl", ""),
                auth.optString("apiKey", ""), auth.optString("authType", "apiKey"), modelId, messages, null,
                0.2, maxTokens, false, null, new LlmClient.CancelToken());
        String summary = result.content == null ? "" : result.content.trim();
        if (summary.isEmpty()) throw new IOException("模型没有返回摘要，请稍后重试");
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("summary", summary);
        out.put("usage", result.usage == null ? JSONObject.NULL : result.usage);
        return out;
    }

    public JSONObject optimizePrompt(JSONObject payload) throws Exception {
        if (payload == null) payload = new JSONObject();
        JSONObject config = store.readConfig();
        JSONArray providers = config.optJSONArray("providers");
        JSONObject provider = null;
        JSONObject primaryModel = null;
        if (providers != null) {
            for (int i = 0; i < providers.length(); i++) {
                JSONObject item = providers.optJSONObject(i);
                if (item == null) continue;
                JSONArray models = item.optJSONArray("models");
                if (models == null) continue;
                JSONObject model = null;
                for (int j = 0; j < models.length(); j++) {
                    JSONObject m = models.optJSONObject(j);
                    if (m != null && !m.optString("id", "").isEmpty()) {
                        model = m;
                        break;
                    }
                }
                if (model != null) {
                    provider = item;
                    primaryModel = model;
                    break;
                }
            }
        }
        if (provider == null || primaryModel == null) throw new IOException("请先在设置中配置供应商与模型，再使用提示词优化");
        String original = payload.optString("text", "").trim();
        if (original.isEmpty()) throw new IOException("输入框为空，无法优化");
        if (original.length() > 8000) throw new IOException("提示词过长，请控制在 8000 字符以内");
        JSONObject auth = resolveProviderAuth(provider);
        JSONArray messages = new JSONArray();
        JSONObject sys = new JSONObject();
        sys.put("role", "system");
        sys.put("content", OPTIMIZE_SYSTEM);
        messages.put(sys);
        JSONObject user = new JSONObject();
        user.put("role", "user");
        user.put("content", original);
        messages.put(user);
        int modelMax = primaryModel.optInt("maxTokens", 0);
        int maxTokens = modelMax > 0 ? Math.min(modelMax, 2048) : 1024;
        LlmClient.Result result = LlmClient.streamChat(provider.optString("protocol", "openai"), provider.optString("baseUrl", ""),
                auth.optString("apiKey", ""), auth.optString("authType", "apiKey"), primaryModel.optString("id", ""),
                messages, null, 0.3, maxTokens, false, null, new LlmClient.CancelToken());
        String text = result.content == null ? "" : result.content.trim();
        java.util.regex.Matcher matcher = CODE_FENCE.matcher(text);
        if (matcher.matches()) text = matcher.group(1).trim();
        if (text.isEmpty()) throw new IOException("模型没有返回优化结果，请稍后重试");
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("text", text);
        out.put("providerName", provider.optString("name", ""));
        out.put("modelId", primaryModel.optString("id", ""));
        out.put("modelName", primaryModel.optString("name", primaryModel.optString("id", "")));
        return out;
    }

    /* ------------------------------ 终端 ------------------------------ */

    private JSONObject terminalEvent(String requestId, String type, JSONObject data) {
        JSONObject event = new JSONObject();
        try {
            event.put("requestId", requestId);
            event.put("type", type);
            putAll(event, data);
        } catch (Exception ignored) {
        }
        return event;
    }

    private void emitTerminal(String requestId, String type, JSONObject data) {
        sink.emit("terminal:event", terminalEvent(requestId, type, data));
    }

    public JSONObject terminalRun(String requestId, JSONObject payload) {
        if (payload == null) payload = new JSONObject();
        JSONObject config = store.readConfig();
        String permission = config.optJSONObject("ui") == null ? "normal" : config.optJSONObject("ui").optString("permission", "normal");
        if (!"none".equals(permission) && !"normal".equals(permission) && !"auto".equals(permission) && !"full".equals(permission)) permission = "normal";
        String command = payload.optString("command", "").trim();
        if (command.isEmpty()) {
            JSONObject err = new JSONObject();
            try {
                err.put("message", "命令不能为空");
            } catch (Exception ignored) {
            }
            emitTerminal(requestId, "error", err);
            return errorResult("empty command", false);
        }
        if ("none".equals(permission)) {
            JSONObject err = new JSONObject();
            try {
                err.put("message", "无权限模式禁止执行终端命令");
            } catch (Exception ignored) {
            }
            emitTerminal(requestId, "error", err);
            return errorResult("denied", true);
        }
        if (!fs.isGranted()) {
            JSONObject err = new JSONObject();
            try {
                err.put("message", "Shizuku 尚未授权，请前往「设置 → 数据与关于 → Shizuku 权限」完成授权");
            } catch (Exception ignored) {
            }
            emitTerminal(requestId, "error", err);
            return errorResult("Shizuku 尚未授权", false);
        }

        String workspace = payload.has("workspace") ? payload.optString("workspace", "") : (config.optJSONObject("work") == null ? "" : config.optJSONObject("work").optString("workspace", ""));
        if (!workspace.isEmpty()) {
            try {
                if (!"D".equals(fs.stat(workspace)[0])) workspace = "";
            } catch (Exception ignored) {
                workspace = "";
            }
        }
        String cwd = workspace.isEmpty() ? "/sdcard" : workspace;

        if ("normal".equals(permission) || "auto".equals(permission)) {
            JSONObject approval = requestOperationApproval("terminal", "run_terminal", null, command, workspace,
                    permission, config.optString("activeProviderId", ""), null, event -> {
                        String type = event.optString("type", "");
                        JSONObject data = new JSONObject();
                        putAll(data, event);
                        data.remove("type");
                        emitTerminal(requestId, type, data);
                    });
            if (!approval.optBoolean("allow", false)) {
                String reason = approval.optString("reason", "");
                JSONObject err = new JSONObject();
                try {
                    err.put("message", reason.isEmpty() ? "已拒绝执行该命令" : reason);
                    err.put("denied", true);
                } catch (Exception ignored) {
                }
                emitTerminal(requestId, "error", err);
                JSONObject out = errorResult(reason.isEmpty() ? "已拒绝执行该命令" : reason, true);
                try {
                    out.put("review", approval.has("review") ? approval.opt("review") : JSONObject.NULL);
                } catch (Exception ignored) {
                }
                return out;
            }
            JSONObject approved = new JSONObject();
            try {
                approved.put("source", approval.optString("source", "user"));
                approved.put("review", approval.has("review") ? approval.opt("review") : JSONObject.NULL);
            } catch (Exception ignored) {
            }
            emitTerminal(requestId, "approved", approved);
        }
        return runTerminalCommand(requestId, command, cwd);
    }

    private static JSONObject errorResult(String error, boolean denied) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            out.put("error", error);
            if (denied) out.put("denied", true);
        } catch (Exception ignored) {
        }
        return out;
    }

    private static final Pattern ANSI_PATTERN = Pattern.compile("\u001B\\[[0-9;?]*[ -/]*[@-~]");

    private void emitTerminalOutput(String requestId, TerminalEntry entry, String rawText, String streamName) {
        if (rawText == null || rawText.isEmpty()) return;
        String text = ANSI_PATTERN.matcher(rawText).replaceAll("");
        if (text.isEmpty()) return;
        int total = entry.totalChars.get();
        if (total > 300000) {
            if (entry.truncated.compareAndSet(false, true)) {
                JSONObject trunc = new JSONObject();
                try {
                    trunc.put("text", "\n…（输出过长，已截断）\n");
                    trunc.put("stream", "stderr");
                } catch (Exception ignored) {
                }
                emitTerminal(requestId, "output", trunc);
            }
            return;
        }
        entry.totalChars.addAndGet(text.length());
        JSONObject data = new JSONObject();
        try {
            data.put("text", text);
            data.put("stream", streamName);
        } catch (Exception ignored) {
        }
        emitTerminal(requestId, "output", data);
    }

    private JSONObject runTerminalCommand(String requestId, String command, String cwd) {
        String script = "cd " + ShizukuManager.quote(cwd) + " 2>/dev/null || exit 1\n" + command;
        try {
            fs.startStream(requestId, script, cwd);
        } catch (Exception err) {
            String message = err.getMessage() == null ? "命令启动失败" : err.getMessage();
            JSONObject e = new JSONObject();
            try {
                e.put("message", message);
            } catch (Exception ignored) {
            }
            emitTerminal(requestId, "error", e);
            return errorResult(message, false);
        }

        final TerminalEntry entry = new TerminalEntry();
        terminalProcesses.put(requestId, entry);

        JSONObject start = new JSONObject();
        try {
            start.put("command", command);
            start.put("cwd", cwd);
            start.put("pid", JSONObject.NULL);
        } catch (Exception ignored) {
        }
        emitTerminal(requestId, "start", start);

        entry.timeout = scheduler.schedule(() -> {
            try {
                JSONObject data = new JSONObject();
                data.put("text", "\n…（命令执行超过 5 分钟，已终止）\n");
                data.put("stream", "stderr");
                emitTerminal(requestId, "output", data);
            } catch (Exception ignored) {
            }
            fs.abortStream(requestId);
        }, 300, TimeUnit.SECONDS);

        int code = -1;
        try {
            while (true) {
                JSONObject poll;
                try {
                    poll = fs.pollStream(requestId, 80);
                } catch (Exception err) {
                    String message = err.getMessage() == null ? "读取命令输出失败" : err.getMessage();
                    JSONObject e = new JSONObject();
                    try {
                        e.put("message", message);
                    } catch (Exception ignored) {
                    }
                    emitTerminal(requestId, "error", e);
                    break;
                }
                emitTerminalOutput(requestId, entry, poll.optString("stdout", ""), "stdout");
                emitTerminalOutput(requestId, entry, poll.optString("stderr", ""), "stderr");
                if (poll.optBoolean("done", false)) {
                    code = poll.optInt("code", -1);
                    break;
                }
                if (Thread.currentThread().isInterrupted()) {
                    fs.abortStream(requestId);
                    break;
                }
            }
        } finally {
            entry.timeout.cancel(false);
        }

        terminalProcesses.remove(requestId);
        int finalCode = entry.aborted ? 130 : code;
        JSONObject exit = new JSONObject();
        try {
            exit.put("code", finalCode);
            exit.put("signal", JSONObject.NULL);
            exit.put("aborted", entry.aborted);
        } catch (Exception ignored) {
        }
        emitTerminal(requestId, "exit", exit);
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("code", finalCode);
        } catch (Exception ignored) {
        }
        return out;
    }

    public boolean terminalAbort(String requestId) {
        TerminalEntry entry = terminalProcesses.get(requestId);
        if (entry == null) return false;
        entry.aborted = true;
        fs.abortStream(requestId);
        return true;
    }
}
