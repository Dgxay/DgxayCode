package com.dgxay.code;

import android.app.Application;
import android.os.Build;

import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

public class DgxayApp extends Application {
    public DcbStore store;
    public ShizukuManager fs;
    public McpManager mcp;
    public OAuthManager oauth;
    public Skills skills;

    @Override
    public void onCreate() {
        super.onCreate();
        // Shizuku 启动 UserService 时会在 app_process 中以 shell(UID 2000) 创建本应用的 Application，
        // 该进程没有正常应用沙箱/UI 环境，初始化 DcbStore/Keystore/Shizuku 监听既无必要，
        // 还可能因无权限访问应用私有目录或厂商 ROM 的 app_process 限制而崩溃，导致 UserService 永远无法连接。
        if (!isMainProcess()) return;
        store = new DcbStore(this);
        store.ensureDir();
        fs = ShizukuManager.get(this);
        mcp = new McpManager(store);
        oauth = new OAuthManager(this, store);
        skills = new Skills(store);
    }

    private boolean isMainProcess() {
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                String name = Application.getProcessName();
                if (name != null && !name.isEmpty()) return getPackageName().equals(name);
            }
        } catch (Throwable ignored) {
        }
        try (InputStream in = new FileInputStream("/proc/self/cmdline")) {
            byte[] buf = new byte[256];
            int n = in.read(buf);
            if (n > 0) {
                int end = 0;
                while (end < n && buf[end] != 0) end++;
                String name = new String(buf, 0, end, StandardCharsets.UTF_8).trim();
                if (!name.isEmpty()) return getPackageName().equals(name);
            }
        } catch (Throwable ignored) {
        }
        return true;
    }
}
