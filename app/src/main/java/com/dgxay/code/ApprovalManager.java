package com.dgxay.code;

import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/** 权限确认挂起与响应：等价于 Desktop 版 main.js 中的 pendingPermissions。 */
public class ApprovalManager {
    public interface EventSink {
        void emit(String channel, JSONObject payload);
    }

    public static class Decision {
        public boolean allow;
        public String reason = "";

        public Decision(boolean allow, String reason) {
            this.allow = allow;
            this.reason = reason == null ? "" : reason;
        }
    }

    private final EventSink sink;
    private final Map<String, CompletableFuture<String>> pending = new ConcurrentHashMap<>();
    private final AtomicInteger seq = new AtomicInteger(0);

    public ApprovalManager(EventSink sink) {
        this.sink = sink;
    }

    public Decision ask(JSONObject payload) {
        String id = "perm_" + seq.incrementAndGet();
        CompletableFuture<String> future = new CompletableFuture<>();
        pending.put(id, future);
        try {
            payload.put("id", id);
        } catch (Exception ignored) {
        }
        sink.emit("permission:request", payload);
        try {
            String decision = future.get(180, TimeUnit.SECONDS);
            boolean allow = "allow".equals(decision);
            return new Decision(allow, allow ? "" : "用户拒绝了该操作");
        } catch (TimeoutException e) {
            pending.remove(id);
            return new Decision(false, "等待确认超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pending.remove(id);
            return new Decision(false, "等待确认被取消");
        } catch (ExecutionException e) {
            pending.remove(id);
            return new Decision(false, "等待确认失败");
        }
    }

    public boolean respond(String id, String decision) {
        CompletableFuture<String> future = pending.remove(id);
        if (future != null) {
            future.complete("allow".equals(decision) ? "allow" : "deny");
        }
        return true;
    }

    public void cancelAll() {
        for (Map.Entry<String, CompletableFuture<String>> entry : pending.entrySet()) {
            entry.getValue().complete("deny");
        }
        pending.clear();
    }
}
