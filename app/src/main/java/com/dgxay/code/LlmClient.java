package com.dgxay.code;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 多协议模型调用：等价于 Desktop 版 src/main/llm.js。
 *  - openai     OpenAI ChatCompletions（/v1/chat/completions）
 *  - anthropic  Anthropic Messages（/v1/messages）
 *  - responses  OpenAI Responses API（/v1/responses）
 * 三种协议统一输出 { content, reasoning, toolCalls, usage, finishReason }。
 */
public class LlmClient {
    public interface Callbacks {
        void onDelta(String text);

        void onReasoning(String text);
    }

    public interface SseHandler {
        void onData(String payload) throws Exception;
    }

    public static class AbortedException extends Exception {
        public AbortedException() {
            super("已停止生成");
        }
    }

    public static class CancelledException extends Exception {
        public CancelledException() {
            super("请求已取消");
        }
    }

    public static class Result {
        public String content = "";
        public String reasoning = "";
        public JSONArray toolCalls = new JSONArray();
        public JSONObject usage = null;
        public String finishReason = null;
    }

    public static class CancelToken {
        private volatile boolean aborted = false;
        private volatile HttpURLConnection connection = null;

        public void abort() {
            aborted = true;
            HttpURLConnection c = connection;
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }

        public boolean isAborted() {
            return aborted;
        }

        void attach(HttpURLConnection c) {
            connection = c;
            if (aborted) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }

        void detach() {
            connection = null;
        }
    }

    private static final Pattern VERSION_ROOT = Pattern.compile(".*/v\\d+[a-z0-9]*(?:/.*)?$", Pattern.CASE_INSENSITIVE);

    /* ------------------------------ 基础工具 ------------------------------ */

    static String normalizeBaseUrl(String baseUrl) {
        String value = baseUrl == null ? "" : baseUrl.trim();
        while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        return value;
    }

    static String endpointFor(String baseUrl, String path) throws IOException {
        String base = normalizeBaseUrl(baseUrl);
        if (base.isEmpty()) throw new IOException("Base URL 不能为空");
        if (base.toLowerCase().endsWith(path.toLowerCase())) return base;
        if (VERSION_ROOT.matcher(base).matches()) return base + path;
        return base + "/v1" + path;
    }

    public static String chatEndpoint(String baseUrl, String protocol) throws IOException {
        if ("anthropic".equals(protocol)) return endpointFor(baseUrl, "/messages");
        if ("responses".equals(protocol)) return endpointFor(baseUrl, "/responses");
        return endpointFor(baseUrl, "/chat/completions");
    }

    public static String modelsEndpoint(String baseUrl) throws IOException {
        return endpointFor(baseUrl, "/models");
    }

    private static void applyHeaders(HttpURLConnection conn, String apiKey, String protocol, String accept, String authType) {
        if (accept == null) accept = "text/event-stream";
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Accept", accept);
        conn.setRequestProperty("User-Agent", "DgxayCode/1.8.1");
        String key = apiKey == null ? "" : apiKey.trim();
        boolean oauth = "oauth".equals(authType);
        if ("anthropic".equals(protocol)) {
            if (!key.isEmpty()) {
                if (!oauth) conn.setRequestProperty("x-api-key", key);
                conn.setRequestProperty("Authorization", "Bearer " + key);
            }
            conn.setRequestProperty("anthropic-version", "2023-06-01");
            if (oauth) conn.setRequestProperty("anthropic-beta", "oauth-2025-04-20");
            return;
        }
        if (!key.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + key);
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream stream = in) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String readError(HttpURLConnection conn) {
        String detail = "";
        try {
            InputStream stream = conn.getErrorStream();
            if (stream == null) stream = conn.getInputStream();
            String text = readAll(stream);
            try {
                JSONObject json = new JSONObject(text);
                Object err = json.opt("error");
                if (err instanceof JSONObject) {
                    detail = ((JSONObject) err).optString("message", "");
                } else if (err != null && !JSONObject.NULL.equals(err)) {
                    detail = String.valueOf(err);
                }
                if (detail.isEmpty()) detail = json.optString("message", text);
            } catch (Exception e) {
                detail = text;
            }
        } catch (Exception ignored) {
        }
        String message = "HTTP";
        try {
            message = "HTTP " + conn.getResponseCode() + " " + conn.getResponseMessage();
        } catch (Exception ignored) {
        }
        if (!detail.isEmpty()) message += " · " + truncate(detail, 600);
        return message;
    }

    private static String truncate(String text, int limit) {
        if (text == null) return "";
        return text.length() <= limit ? text : text.substring(0, limit);
    }

    static String textOf(Object content) {
        if (content == null || JSONObject.NULL.equals(content)) return "";
        if (content instanceof String) return (String) content;
        if (content instanceof JSONArray) {
            StringBuilder sb = new StringBuilder();
            JSONArray array = (JSONArray) content;
            for (int i = 0; i < array.length(); i++) {
                Object part = array.opt(i);
                if (part instanceof String) sb.append((String) part);
                else if (part instanceof JSONObject) {
                    JSONObject obj = (JSONObject) part;
                    String value = obj.optString("text", "");
                    if (value.isEmpty()) value = obj.optString("content", "");
                    sb.append(value);
                }
            }
            return sb.toString();
        }
        return String.valueOf(content);
    }

    private static String splitSystem(JSONArray messages) {
        StringBuilder sb = new StringBuilder();
        if (messages == null) return "";
        for (int i = 0; i < messages.length(); i++) {
            JSONObject message = messages.optJSONObject(i);
            if (message == null || !"system".equals(message.optString("role"))) continue;
            String text = textOf(message.opt("content"));
            if (text.isEmpty()) continue;
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(text);
        }
        return sb.toString();
    }

    private static String strOrNull(JSONObject obj, String key) {
        if (obj == null || obj.isNull(key)) return null;
        return obj.optString(key, null);
    }

    private static HttpURLConnection openConnection(String endpoint, String method, String apiKey, String protocol, String accept, String authType, CancelToken token) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(endpoint).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(600000);
        conn.setUseCaches(false);
        applyHeaders(conn, apiKey, protocol, accept, authType);
        if (token != null) token.attach(conn);
        return conn;
    }

    private static HttpURLConnection postJson(String endpoint, String apiKey, String protocol, String authType, JSONObject body, boolean streaming, CancelToken token) throws IOException, AbortedException {
        if (token != null && token.isAborted()) throw new AbortedException();
        HttpURLConnection conn = openConnection(endpoint, "POST", apiKey, protocol, streaming ? "text/event-stream" : "application/json", authType, token);
        conn.setDoOutput(true);
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(bytes.length);
        try {
            if (token != null && token.isAborted()) {
                conn.disconnect();
                throw new AbortedException();
            }
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
                os.flush();
            }
            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) {
                String error = readError(conn);
                conn.disconnect();
                throw new IOException(error);
            }
            return conn;
        } catch (AbortedException e) {
            throw e;
        } catch (IOException e) {
            if (token != null && token.isAborted()) throw new AbortedException();
            try {
                conn.disconnect();
            } catch (Throwable ignored) {
            }
            throw e;
        }
    }

    private static void consumeSSE(InputStream input, SseHandler handler, CancelToken token) throws Exception {
        if (input == null) throw new IOException("当前网络响应不支持流式读取");
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (token != null && token.isAborted()) throw new AbortedException();
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith(":")) continue;
                if (!trimmed.startsWith("data:")) continue;
                String payload = trimmed.substring(5).trim();
                if (payload.isEmpty() || "[DONE]".equals(payload)) continue;
                handler.onData(payload);
            }
        }
        if (token != null && token.isAborted()) throw new AbortedException();
    }

    private static JSONArray normalizeToolCalls(JSONArray list) {
        JSONArray out = new JSONArray();
        if (list == null) return out;
        for (int i = 0; i < list.length(); i++) {
            JSONObject call = list.optJSONObject(i);
            if (call == null) continue;
            JSONObject function = call.optJSONObject("function");
            if (function == null) continue;
            String id = call.optString("id", "");
            String name = function.optString("name", "");
            if (id.isEmpty() || name.isEmpty()) continue;
            JSONObject normalized = new JSONObject();
            try {
                normalized.put("id", id);
                normalized.put("type", "function");
                JSONObject fn = new JSONObject();
                fn.put("name", name);
                String args = function.optString("arguments", "");
                fn.put("arguments", args.isEmpty() ? "{}" : args);
                normalized.put("function", fn);
                out.put(normalized);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /* ------------------------------ OpenAI ChatCompletions ------------------------------ */

    private static Result streamOpenAI(String baseUrl, String apiKey, String authType, String model, JSONArray messages, JSONArray tools, double temperature, int maxTokens, boolean stream, Callbacks callbacks, CancelToken token) throws Exception {
        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("messages", messages);
        body.put("temperature", Double.isFinite(temperature) ? temperature : 0.7);
        body.put("max_tokens", maxTokens);
        body.put("stream", stream);
        if (tools != null && tools.length() > 0) {
            body.put("tools", tools);
            body.put("tool_choice", "auto");
        }

        HttpURLConnection conn = postJson(chatEndpoint(baseUrl, "openai"), apiKey, "openai", authType, body, stream, token);
        try {
            Result result = new Result();
            if (!stream) {
                JSONObject json = new JSONObject(readAll(conn.getInputStream()));
                JSONArray choices = json.optJSONArray("choices");
                JSONObject choice = choices != null && choices.length() > 0 ? choices.optJSONObject(0) : new JSONObject();
                if (choice == null) choice = new JSONObject();
                JSONObject message = choice.optJSONObject("message");
                if (message == null) message = new JSONObject();
                result.content = textOf(message.opt("content"));
                result.reasoning = message.optString("reasoning_content", message.optString("reasoning", ""));
                if (message.isNull("reasoning")) result.reasoning = "";
                if (!result.content.isEmpty() && callbacks != null) callbacks.onDelta(result.content);
                if (!result.reasoning.isEmpty() && callbacks != null) callbacks.onReasoning(result.reasoning);
                JSONArray calls = message.optJSONArray("tool_calls");
                if (calls != null) {
                    for (int i = 0; i < calls.length(); i++) {
                        JSONObject call = calls.optJSONObject(i);
                        if (call == null) continue;
                        JSONObject fn = call.optJSONObject("function");
                        if (fn == null) fn = new JSONObject();
                        JSONObject item = new JSONObject();
                        item.put("id", call.optString("id", "call_" + i));
                        item.put("type", "function");
                        JSONObject f = new JSONObject();
                        f.put("name", fn.optString("name", ""));
                        f.put("arguments", fn.optString("arguments", "{}"));
                        item.put("function", f);
                        result.toolCalls.put(item);
                    }
                }
                result.usage = json.optJSONObject("usage");
                result.finishReason = strOrNull(choice, "finish_reason");
                result.toolCalls = normalizeToolCalls(result.toolCalls);
                return result;
            }

            final Map<Integer, JSONObject> toolCalls = new TreeMap<>();
            consumeSSE(conn.getInputStream(), payload -> {
                JSONObject json;
                try {
                    json = new JSONObject(payload);
                } catch (Exception e) {
                    return;
                }
                if (json.has("error") && !json.isNull("error")) {
                    Object err = json.opt("error");
                    String msg = err instanceof JSONObject ? ((JSONObject) err).optString("message", "模型返回错误") : String.valueOf(err);
                    throw new IOException(msg);
                }
                JSONArray choices = json.optJSONArray("choices");
                JSONObject choice = choices != null && choices.length() > 0 ? choices.optJSONObject(0) : null;
                if (choice != null) {
                    String finish = strOrNull(choice, "finish_reason");
                    if (finish != null) result.finishReason = finish;
                    JSONObject delta = choice.optJSONObject("delta");
                    if (delta == null) delta = choice.optJSONObject("message");
                    if (delta != null) {
                        Object reason = delta.has("reasoning_content") ? delta.opt("reasoning_content") : delta.opt("reasoning");
                        if (reason instanceof String && !((String) reason).isEmpty()) {
                            result.reasoning += reason;
                            if (callbacks != null) callbacks.onReasoning((String) reason);
                        }
                        Object content = delta.opt("content");
                        if (content instanceof String && !((String) content).isEmpty()) {
                            result.content += content;
                            if (callbacks != null) callbacks.onDelta((String) content);
                        }
                        JSONArray parts = delta.optJSONArray("tool_calls");
                        if (parts != null) {
                            for (int i = 0; i < parts.length(); i++) {
                                JSONObject part = parts.optJSONObject(i);
                                if (part == null) continue;
                                int index = part.has("index") && !part.isNull("index") ? part.optInt("index", toolCalls.size()) : toolCalls.size();
                                JSONObject target = toolCalls.get(index);
                                if (target == null) {
                                    target = new JSONObject();
                                    target.put("id", "call_" + index);
                                    target.put("type", "function");
                                    JSONObject fn = new JSONObject();
                                    fn.put("name", "");
                                    fn.put("arguments", "");
                                    target.put("function", fn);
                                    toolCalls.put(index, target);
                                }
                                if (part.has("id") && !part.isNull("id")) target.put("id", part.optString("id", target.optString("id", "call_" + index)));
                                JSONObject pfn = part.optJSONObject("function");
                                if (pfn != null) {
                                    JSONObject fn = target.optJSONObject("function");
                                    if (pfn.has("name") && !pfn.isNull("name")) fn.put("name", fn.optString("name", "") + pfn.optString("name", ""));
                                    if (pfn.has("arguments") && !pfn.isNull("arguments")) fn.put("arguments", fn.optString("arguments", "") + pfn.optString("arguments", ""));
                                }
                            }
                        }
                    }
                }
                JSONObject usage = json.optJSONObject("usage");
                if (usage != null) result.usage = usage;
            }, token);
            JSONArray calls = new JSONArray();
            for (JSONObject call : toolCalls.values()) {
                // 使用最终 id；若模型只给 index 则补齐 id
                String id = call.optString("id", "");
                if (id.isEmpty()) call.put("id", "call_" + calls.length());
                calls.put(call);
            }
            result.toolCalls = normalizeToolCalls(calls);
            return result;
        } catch (Exception e) {
            if (token != null && token.isAborted()) throw new AbortedException();
            throw e;
        } finally {
            if (token != null) token.detach();
            try {
                conn.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }

    /* ------------------------------ Anthropic Messages ------------------------------ */

    private static JSONArray anthropicMessages(JSONArray messages) throws Exception {
        List<JSONObject> out = new ArrayList<>();
        JSONArray pendingToolResults = new JSONArray();

        for (int i = 0; i < messages.length(); i++) {
            JSONObject message = messages.optJSONObject(i);
            if (message == null) continue;
            String role = message.optString("role", "");
            if ("system".equals(role)) continue;

            if ("tool".equals(role)) {
                JSONObject tr = new JSONObject();
                tr.put("type", "tool_result");
                tr.put("tool_use_id", message.optString("tool_call_id", ""));
                tr.put("content", textOf(message.opt("content")));
                pendingToolResults.put(tr);
                continue;
            }

            if (pendingToolResults.length() > 0) {
                JSONObject item = new JSONObject();
                item.put("role", "user");
                item.put("content", pendingToolResults);
                out.add(item);
                pendingToolResults = new JSONArray();
            }

            if ("assistant".equals(role)) {
                JSONArray blocks = new JSONArray();
                String content = textOf(message.opt("content"));
                if (!content.isEmpty()) {
                    JSONObject text = new JSONObject();
                    text.put("type", "text");
                    text.put("text", content);
                    blocks.put(text);
                }
                JSONArray calls = message.optJSONArray("tool_calls");
                if (calls != null) {
                    for (int c = 0; c < calls.length(); c++) {
                        JSONObject call = calls.optJSONObject(c);
                        if (call == null) continue;
                        JSONObject fn = call.optJSONObject("function");
                        if (fn == null) fn = new JSONObject();
                        String rawArgs = fn.optString("arguments", "");
                        Object input;
                        try {
                            input = rawArgs.isEmpty() ? new JSONObject() : new JSONTokener(rawArgs).nextValue();
                        } catch (Exception e) {
                            JSONObject raw = new JSONObject();
                            raw.put("raw", rawArgs);
                            input = raw;
                        }
                        JSONObject use = new JSONObject();
                        use.put("type", "tool_use");
                        use.put("id", call.optString("id", "tool_" + blocks.length()));
                        use.put("name", fn.optString("name", "tool"));
                        use.put("input", input);
                        blocks.put(use);
                    }
                }
                if (blocks.length() > 0) {
                    JSONObject item = new JSONObject();
                    item.put("role", "assistant");
                    item.put("content", blocks);
                    out.add(item);
                }
                continue;
            }

            if ("user".equals(role)) {
                JSONObject item = new JSONObject();
                item.put("role", "user");
                item.put("content", textOf(message.opt("content")));
                out.add(item);
            }
        }
        if (pendingToolResults.length() > 0) {
            JSONObject item = new JSONObject();
            item.put("role", "user");
            item.put("content", pendingToolResults);
            out.add(item);
        }

        // Anthropic 要求 user / assistant 交替出现，合并连续同角色消息
        List<JSONObject> merged = new ArrayList<>();
        for (JSONObject message : out) {
            JSONObject last = merged.isEmpty() ? null : merged.get(merged.size() - 1);
            if (last != null && last.optString("role").equals(message.optString("role"))) {
                Object left = last.opt("content");
                Object right = message.opt("content");
                if (left instanceof String && right instanceof String) {
                    last.put("content", left + "\n\n" + right);
                } else {
                    JSONArray leftArr = left instanceof JSONArray ? (JSONArray) left : textBlocks(String.valueOf(left));
                    JSONArray rightArr = right instanceof JSONArray ? (JSONArray) right : textBlocks(String.valueOf(right));
                    JSONArray combined = new JSONArray();
                    for (int a = 0; a < leftArr.length(); a++) combined.put(leftArr.opt(a));
                    for (int a = 0; a < rightArr.length(); a++) combined.put(rightArr.opt(a));
                    last.put("content", combined);
                }
            } else {
                merged.add(message);
            }
        }
        JSONArray result = new JSONArray();
        for (JSONObject item : merged) result.put(item);
        return result;
    }

    private static JSONArray textBlocks(String text) throws Exception {
        JSONArray array = new JSONArray();
        JSONObject block = new JSONObject();
        block.put("type", "text");
        block.put("text", text);
        array.put(block);
        return array;
    }

    private static Result streamAnthropic(String baseUrl, String apiKey, String authType, String model, JSONArray messages, JSONArray tools, double temperature, int maxTokens, boolean stream, Callbacks callbacks, CancelToken token) throws Exception {
        String system = splitSystem(messages);
        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("max_tokens", maxTokens);
        body.put("messages", anthropicMessages(messages));
        body.put("stream", stream);
        double temp = Math.min(1, Math.max(0, temperature));
        body.put("temperature", temp);
        if (!system.isEmpty()) body.put("system", system);
        if (tools != null && tools.length() > 0) {
            JSONArray mapped = new JSONArray();
            for (int i = 0; i < tools.length(); i++) {
                JSONObject tool = tools.optJSONObject(i);
                JSONObject fn = tool != null ? tool.optJSONObject("function") : null;
                if (fn == null) continue;
                JSONObject t = new JSONObject();
                t.put("name", fn.optString("name", ""));
                t.put("description", fn.optString("description", ""));
                JSONObject params = fn.optJSONObject("parameters");
                if (params == null) {
                    params = new JSONObject();
                    params.put("type", "object");
                    params.put("properties", new JSONObject());
                }
                t.put("input_schema", params);
                mapped.put(t);
            }
            body.put("tools", mapped);
        }

        HttpURLConnection conn = postJson(chatEndpoint(baseUrl, "anthropic"), apiKey, "anthropic", authType, body, stream, token);
        try {
            Result result = new Result();
            if (!stream) {
                JSONObject json = new JSONObject(readAll(conn.getInputStream()));
                if (json.has("error") && !json.isNull("error")) {
                    Object err = json.opt("error");
                    throw new IOException(err instanceof JSONObject ? ((JSONObject) err).optString("message", "Anthropic 返回错误") : String.valueOf(err));
                }
                JSONArray content = json.optJSONArray("content");
                if (content != null) {
                    for (int i = 0; i < content.length(); i++) {
                        JSONObject block = content.optJSONObject(i);
                        if (block == null) continue;
                        String type = block.optString("type", "");
                        if ("text".equals(type)) result.content += block.optString("text", "");
                        else if ("thinking".equals(type)) result.reasoning += block.optString("thinking", "");
                        else if ("tool_use".equals(type)) {
                            JSONObject call = new JSONObject();
                            call.put("id", block.optString("id", "tool_" + i));
                            call.put("type", "function");
                            JSONObject fn = new JSONObject();
                            fn.put("name", block.optString("name", ""));
                            fn.put("arguments", block.opt("input") == null || block.isNull("input") ? "{}" : block.opt("input").toString());
                            call.put("function", fn);
                            result.toolCalls.put(call);
                        }
                    }
                }
                if (!result.content.isEmpty() && callbacks != null) callbacks.onDelta(result.content);
                if (!result.reasoning.isEmpty() && callbacks != null) callbacks.onReasoning(result.reasoning);
                result.usage = json.optJSONObject("usage");
                result.finishReason = strOrNull(json, "stop_reason");
                result.toolCalls = normalizeToolCalls(result.toolCalls);
                return result;
            }

            final Map<Integer, JSONObject> toolBlocks = new TreeMap<>();
            consumeSSE(conn.getInputStream(), payload -> {
                JSONObject event;
                try {
                    event = new JSONObject(payload);
                } catch (Exception e) {
                    return;
                }
                String type = event.optString("type", "");
                if ("message_start".equals(type)) {
                    JSONObject message = event.optJSONObject("message");
                    JSONObject usage = message != null ? message.optJSONObject("usage") : null;
                    if (usage != null) result.usage = usage;
                } else if ("content_block_start".equals(type)) {
                    JSONObject block = event.optJSONObject("content_block");
                    if (block == null) block = new JSONObject();
                    String bt = block.optString("type", "");
                    int index = event.optInt("index", 0);
                    if ("text".equals(bt)) {
                        String text = block.optString("text", "");
                        if (!text.isEmpty()) {
                            result.content += text;
                            if (callbacks != null) callbacks.onDelta(text);
                        }
                    } else if ("thinking".equals(bt)) {
                        String thinking = block.optString("thinking", "");
                        if (!thinking.isEmpty()) {
                            result.reasoning += thinking;
                            if (callbacks != null) callbacks.onReasoning(thinking);
                        }
                    } else if ("tool_use".equals(bt)) {
                        JSONObject tool = new JSONObject();
                        tool.put("id", block.optString("id", "tool_" + index));
                        tool.put("name", block.optString("name", ""));
                        tool.put("json", "");
                        tool.put("input", block.opt("input"));
                        toolBlocks.put(index, tool);
                    }
                } else if ("content_block_delta".equals(type)) {
                    JSONObject delta = event.optJSONObject("delta");
                    if (delta == null) delta = new JSONObject();
                    String dt = delta.optString("type", "");
                    int index = event.optInt("index", 0);
                    if ("text_delta".equals(dt)) {
                        String text = delta.optString("text", "");
                        if (!text.isEmpty()) {
                            result.content += text;
                            if (callbacks != null) callbacks.onDelta(text);
                        }
                    } else if ("thinking_delta".equals(dt)) {
                        String thinking = delta.optString("thinking", "");
                        if (!thinking.isEmpty()) {
                            result.reasoning += thinking;
                            if (callbacks != null) callbacks.onReasoning(thinking);
                        }
                    } else if ("input_json_delta".equals(dt)) {
                        JSONObject block = toolBlocks.get(index);
                        if (block != null) block.put("json", block.optString("json", "") + delta.optString("partial_json", ""));
                    }
                } else if ("message_delta".equals(type)) {
                    JSONObject delta = event.optJSONObject("delta");
                    if (delta != null) {
                        String stop = strOrNull(delta, "stop_reason");
                        if (stop != null) result.finishReason = stop;
                    }
                    JSONObject usage = event.optJSONObject("usage");
                    if (usage != null) {
                        JSONObject merged = result.usage == null ? new JSONObject() : DcbStore.deepCopy(result.usage);
                        java.util.Iterator<String> keys = usage.keys();
                        while (keys.hasNext()) {
                            String key = keys.next();
                            merged.put(key, usage.opt(key));
                        }
                        result.usage = merged;
                    }
                } else if ("error".equals(type)) {
                    JSONObject err = event.optJSONObject("error");
                    throw new IOException(err != null ? err.optString("message", "Anthropic 返回错误") : "Anthropic 返回错误");
                }
            }, token);

            JSONArray calls = new JSONArray();
            for (Map.Entry<Integer, JSONObject> entry : toolBlocks.entrySet()) {
                JSONObject block = entry.getValue();
                JSONObject call = new JSONObject();
                call.put("id", block.optString("id", "tool_" + entry.getKey()));
                call.put("type", "function");
                JSONObject fn = new JSONObject();
                fn.put("name", block.optString("name", ""));
                String json = block.optString("json", "");
                if (json.isEmpty()) {
                    Object input = block.opt("input");
                    json = input == null || JSONObject.NULL.equals(input) ? "{}" : input.toString();
                }
                fn.put("arguments", json);
                call.put("function", fn);
                calls.put(call);
            }
            result.toolCalls = normalizeToolCalls(calls);
            return result;
        } catch (Exception e) {
            if (token != null && token.isAborted()) throw new AbortedException();
            throw e;
        } finally {
            if (token != null) token.detach();
            try {
                conn.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }

    /* ------------------------------ OpenAI Responses API ------------------------------ */

    private static JSONArray responsesInput(JSONArray messages) throws Exception {
        JSONArray input = new JSONArray();
        for (int i = 0; i < messages.length(); i++) {
            JSONObject message = messages.optJSONObject(i);
            if (message == null) continue;
            String role = message.optString("role", "");
            if ("system".equals(role)) continue;
            if ("user".equals(role)) {
                JSONObject item = new JSONObject();
                item.put("role", "user");
                item.put("content", textOf(message.opt("content")));
                input.put(item);
                continue;
            }
            if ("assistant".equals(role)) {
                String content = textOf(message.opt("content"));
                if (!content.isEmpty()) {
                    JSONObject item = new JSONObject();
                    item.put("role", "assistant");
                    item.put("content", content);
                    input.put(item);
                }
                JSONArray calls = message.optJSONArray("tool_calls");
                if (calls != null) {
                    for (int c = 0; c < calls.length(); c++) {
                        JSONObject call = calls.optJSONObject(c);
                        JSONObject fn = call != null ? call.optJSONObject("function") : null;
                        if (call == null) continue;
                        if (fn == null) fn = new JSONObject();
                        JSONObject item = new JSONObject();
                        item.put("type", "function_call");
                        item.put("call_id", call.optString("id", ""));
                        item.put("name", fn.optString("name", "tool"));
                        item.put("arguments", fn.optString("arguments", "{}"));
                        input.put(item);
                    }
                }
                continue;
            }
            if ("tool".equals(role)) {
                JSONObject item = new JSONObject();
                item.put("type", "function_call_output");
                item.put("call_id", message.optString("tool_call_id", ""));
                item.put("output", textOf(message.opt("content")));
                input.put(item);
            }
        }
        return input;
    }

    private static Result collectResponsesOutput(JSONObject json) throws Exception {
        Result result = new Result();
        JSONArray output = json.optJSONArray("output");
        if (output != null) {
            for (int i = 0; i < output.length(); i++) {
                JSONObject item = output.optJSONObject(i);
                if (item == null) continue;
                String type = item.optString("type", "");
                if ("message".equals(type)) {
                    JSONArray content = item.optJSONArray("content");
                    if (content != null) {
                        for (int c = 0; c < content.length(); c++) {
                            JSONObject part = content.optJSONObject(c);
                            if (part == null) continue;
                            String pt = part.optString("type", "");
                            if ("output_text".equals(pt) || "text".equals(pt)) result.content += part.optString("text", "");
                            else if ("refusal".equals(pt)) result.content += part.optString("refusal", "");
                        }
                    }
                } else if ("reasoning".equals(type)) {
                    JSONArray summary = item.optJSONArray("summary");
                    if (summary != null) {
                        for (int s = 0; s < summary.length(); s++) {
                            JSONObject part = summary.optJSONObject(s);
                            if (part != null) result.reasoning += part.optString("text", "");
                        }
                    }
                } else if ("function_call".equals(type)) {
                    JSONObject call = new JSONObject();
                    String id = item.optString("call_id", "");
                    if (id.isEmpty()) id = item.optString("id", "");
                    call.put("id", id);
                    call.put("type", "function");
                    JSONObject fn = new JSONObject();
                    fn.put("name", item.optString("name", ""));
                    fn.put("arguments", item.optString("arguments", "{}"));
                    call.put("function", fn);
                    result.toolCalls.put(call);
                }
            }
        }
        if (result.content.isEmpty()) {
            String outputText = json.optString("output_text", "");
            if (!outputText.isEmpty()) result.content = outputText;
        }
        result.toolCalls = normalizeToolCalls(result.toolCalls);
        return result;
    }

    private static Result streamResponses(String baseUrl, String apiKey, String authType, String model, JSONArray messages, JSONArray tools, int maxTokens, boolean stream, Callbacks callbacks, CancelToken token) throws Exception {
        String system = splitSystem(messages);
        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("input", responsesInput(messages));
        body.put("stream", stream);
        body.put("max_output_tokens", maxTokens);
        if (!system.isEmpty()) body.put("instructions", system);
        if (tools != null && tools.length() > 0) {
            JSONArray mapped = new JSONArray();
            for (int i = 0; i < tools.length(); i++) {
                JSONObject tool = tools.optJSONObject(i);
                JSONObject fn = tool != null ? tool.optJSONObject("function") : null;
                if (fn == null) continue;
                JSONObject t = new JSONObject();
                t.put("type", "function");
                t.put("name", fn.optString("name", ""));
                t.put("description", fn.optString("description", ""));
                JSONObject params = fn.optJSONObject("parameters");
                if (params == null) {
                    params = new JSONObject();
                    params.put("type", "object");
                    params.put("properties", new JSONObject());
                }
                t.put("parameters", params);
                mapped.put(t);
            }
            body.put("tools", mapped);
            body.put("tool_choice", "auto");
        }

        HttpURLConnection conn = postJson(chatEndpoint(baseUrl, "responses"), apiKey, "responses", authType, body, stream, token);
        try {
            if (!stream) {
                JSONObject json = new JSONObject(readAll(conn.getInputStream()));
                if (json.has("error") && !json.isNull("error")) {
                    Object err = json.opt("error");
                    throw new IOException(err instanceof JSONObject ? ((JSONObject) err).optString("message", "Responses 返回错误") : String.valueOf(err));
                }
                Result result = collectResponsesOutput(json);
                if (!result.content.isEmpty() && callbacks != null) callbacks.onDelta(result.content);
                if (!result.reasoning.isEmpty() && callbacks != null) callbacks.onReasoning(result.reasoning);
                result.usage = json.optJSONObject("usage");
                result.finishReason = strOrNull(json, "status");
                return result;
            }

            Result result = new Result();
            final Map<String, JSONObject> calls = new LinkedHashMap<>();
            consumeSSE(conn.getInputStream(), payload -> {
                JSONObject event;
                try {
                    event = new JSONObject(payload);
                } catch (Exception e) {
                    return;
                }
                String type = event.optString("type", "");
                if ("response.output_text.delta".equals(type) || "response.refusal.delta".equals(type)) {
                    String delta = event.optString("delta", "");
                    if (!delta.isEmpty()) {
                        result.content += delta;
                        if (callbacks != null) callbacks.onDelta(delta);
                    }
                } else if ("response.reasoning_summary_text.delta".equals(type) || "response.reasoning_text.delta".equals(type)) {
                    String delta = event.optString("delta", "");
                    if (!delta.isEmpty()) {
                        result.reasoning += delta;
                        if (callbacks != null) callbacks.onReasoning(delta);
                    }
                } else if ("response.output_item.added".equals(type)) {
                    JSONObject item = event.optJSONObject("item");
                    if (item != null && "function_call".equals(item.optString("type", ""))) {
                        String key = item.optString("id", "");
                        JSONObject call = new JSONObject();
                        String callId = item.optString("call_id", "");
                        call.put("id", callId.isEmpty() ? key : callId);
                        call.put("name", item.optString("name", ""));
                        call.put("arguments", item.optString("arguments", ""));
                        calls.put(key, call);
                    }
                } else if ("response.function_call_arguments.delta".equals(type)) {
                    JSONObject call = calls.get(event.optString("item_id", ""));
                    if (call != null) call.put("arguments", call.optString("arguments", "") + event.optString("delta", ""));
                } else if ("response.function_call_arguments.done".equals(type)) {
                    JSONObject call = calls.get(event.optString("item_id", ""));
                    if (call != null && !event.optString("arguments", "").isEmpty()) call.put("arguments", event.optString("arguments", ""));
                } else if ("response.output_item.done".equals(type)) {
                    JSONObject item = event.optJSONObject("item");
                    if (item != null && "function_call".equals(item.optString("type", ""))) {
                        String key = item.optString("id", "");
                        JSONObject call = calls.get(key);
                        if (call == null) {
                            call = new JSONObject();
                            String callId = item.optString("call_id", "");
                            call.put("id", callId.isEmpty() ? key : callId);
                            call.put("name", item.optString("name", ""));
                            call.put("arguments", "");
                        }
                        if (!item.optString("arguments", "").isEmpty()) call.put("arguments", item.optString("arguments", ""));
                        calls.put(key, call);
                    }
                } else if ("response.completed".equals(type)) {
                    JSONObject response = event.optJSONObject("response");
                    if (response != null) {
                        JSONObject usage = response.optJSONObject("usage");
                        if (usage != null) result.usage = usage;
                        String status = strOrNull(response, "status");
                        if (status != null) result.finishReason = status;
                    }
                } else if ("response.failed".equals(type)) {
                    JSONObject response = event.optJSONObject("response");
                    JSONObject error = response != null ? response.optJSONObject("error") : null;
                    throw new IOException(error != null ? error.optString("message", "Responses 请求失败") : "Responses 请求失败");
                } else if ("error".equals(type)) {
                    JSONObject error = event.optJSONObject("error");
                    throw new IOException(error != null ? error.optString("message", "Responses 返回错误") : "Responses 返回错误");
                }
            }, token);
            JSONArray callArray = new JSONArray();
            for (JSONObject call : calls.values()) {
                JSONObject item = new JSONObject();
                String id = call.optString("id", "");
                if (id.isEmpty()) id = "call_" + callArray.length();
                item.put("id", id);
                item.put("type", "function");
                JSONObject fn = new JSONObject();
                fn.put("name", call.optString("name", ""));
                String args = call.optString("arguments", "");
                fn.put("arguments", args.isEmpty() ? "{}" : args);
                item.put("function", fn);
                callArray.put(item);
            }
            result.toolCalls = normalizeToolCalls(callArray);
            return result;
        } catch (Exception e) {
            if (token != null && token.isAborted()) throw new AbortedException();
            throw e;
        } finally {
            if (token != null) token.detach();
            try {
                conn.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }

    /* ------------------------------ 对外接口 ------------------------------ */

    public static Result streamChat(String protocol, String baseUrl, String apiKey, String authType, String model, JSONArray messages, JSONArray tools, double temperature, int maxTokens, boolean stream, Callbacks callbacks, CancelToken token) throws Exception {
        if (!"openai".equals(protocol) && !"anthropic".equals(protocol) && !"responses".equals(protocol)) protocol = "openai";
        if (model == null || model.isEmpty()) throw new IOException("未选择模型");
        if (messages == null || messages.length() == 0) throw new IOException("消息不能为空");
        if ("anthropic".equals(protocol)) {
            return streamAnthropic(baseUrl, apiKey, authType, model, messages, tools, temperature, maxTokens, stream, callbacks, token);
        }
        if ("responses".equals(protocol)) {
            return streamResponses(baseUrl, apiKey, authType, model, messages, tools, maxTokens, stream, callbacks, token);
        }
        return streamOpenAI(baseUrl, apiKey, authType, model, messages, tools, temperature, maxTokens, stream, callbacks, token);
    }

    public static JSONArray listModels(String baseUrl, String apiKey, String protocol, String authType, CancelToken token) throws Exception {
        if (!"anthropic".equals(protocol) && !"responses".equals(protocol)) protocol = "openai";
        HttpURLConnection conn = openConnection(modelsEndpoint(baseUrl), "GET", apiKey, protocol, "application/json", authType == null ? "apiKey" : authType, token);
        try {
            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) throw new IOException(readError(conn));
            String text = readAll(conn.getInputStream());
            JSONObject json = new JSONObject(text);
            JSONArray rows = json.optJSONArray("data");
            if (rows == null) rows = json.optJSONArray("models");
            List<String> names = new ArrayList<>();
            if (rows != null) {
                for (int i = 0; i < rows.length(); i++) {
                    Object row = rows.opt(i);
                    String name = null;
                    if (row instanceof String) name = (String) row;
                    else if (row instanceof JSONObject) {
                        JSONObject obj = (JSONObject) row;
                        name = obj.optString("id", "");
                        if (name.isEmpty()) name = obj.optString("name", "");
                    }
                    if (name != null && !name.isEmpty()) names.add(name);
                }
            }
            Collections.sort(names, String.CASE_INSENSITIVE_ORDER);
            JSONArray out = new JSONArray();
            for (String name : names) out.put(name);
            return out;
        } finally {
            if (token != null) token.detach();
            try {
                conn.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }
}
