package com.dgxay.code;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;

import moe.shizuku.server.IRemoteProcess;
import moe.shizuku.server.IShizukuService;

import org.json.JSONArray;
import org.json.JSONObject;

import rikka.shizuku.Shizuku;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shizuku（ADB 权限）管理 + 手机文件/终端能力。
 *
 * 通道策略：
 * 1. 优先使用 Shizuku UserService（ShellUserService，运行在 shell UID 进程），通过 AIDL 调用，延迟最低；
 * 2. 当 UserService 不可用（未绑定、被系统回收，或 Android 15/16 定制系统上 app_process 握手失败/超时）时，
 *    直接通过 Shizuku 服务端 Binder 的 IShizukuService.newProcess 以 shell(ADB) 身份执行命令/读写文件，
 *    不依赖 UserService 绑定，避免出现“Shizuku 正在运行、已授权，却提示服务超时”的问题；
 * 3. 已授权后所有操作静默完成，不再逐次确认。
 */
public class ShizukuManager {
    public static final String SHIZUKU_PACKAGE = "moe.shizuku.privileged.api";
    public static final int PERMISSION_REQUEST_CODE = 4201;
    private static final int USER_SERVICE_VERSION = 10802; // AIDL 接口变化时递增，确保 Shizuku 重启 UserService
    private static final int CHUNK_SIZE = 256 * 1024;
    private static final long BIND_STALE_MS = 8000;

    public interface StatusListener {
        void onStatusChanged(JSONObject status);
    }

    public static class Entry {
        public String name;
        public boolean dir;
        public long size;
    }

    public static class EntryPage {
        public final List<Entry> entries = new ArrayList<>();
        public int total = 0;
        public int nextOffset = 0;
        public boolean hasMore = false;
    }

    public static class ExecResult {
        public int code;
        public String stdout;
        public String stderr;
        public boolean timedOut;
    }

    private final Context appContext;
    private final File appDataDir;
    private final CopyOnWriteArrayList<StatusListener> listeners = new CopyOnWriteArrayList<>();
    private final Object serviceLock = new Object();
    private volatile IDcbShell service;
    private volatile boolean binding = false;
    private volatile long bindingStartedAt = 0;
    private Shizuku.UserServiceArgs serviceArgs;
    private static ShizukuManager instance;

    /* ---------------------------- 直连通道（不依赖 UserService） ---------------------------- */

    private static class DirectResult {
        int code = -1;
        byte[] stdout = new byte[0];
        byte[] stderr = new byte[0];
        boolean timedOut = false;
    }

    private static class DirectStream {
        static final int MAX_CHARS = 300000;
        IRemoteProcess process;
        final Object lock = new Object();
        final StringBuilder stdout = new StringBuilder();
        final StringBuilder stderr = new StringBuilder();
        boolean done = false;
        boolean aborted = false;
        int code = -1;
        int totalChars = 0;
    }

    private final Map<String, DirectStream> directStreams = new ConcurrentHashMap<>();

    private static class DirCache {
        long at;
        List<Entry> entries;
    }

    private final Map<String, DirCache> dirCache = new ConcurrentHashMap<>();

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = IDcbShell.Stub.asInterface(binder);
            resetBindingState();
            notifyStatus();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            clearServiceState();
            notifyStatus();
        }

        @Override
        public void onBindingDied(ComponentName name) {
            clearServiceState();
            notifyStatus();
        }

        @Override
        public void onNullBinding(ComponentName name) {
            clearServiceState();
            notifyStatus();
        }
    };

    private boolean isServiceAlive() {
        IDcbShell current = service;
        if (current == null) return false;
        try {
            IBinder binder = current.asBinder();
            return binder != null && binder.isBinderAlive();
        } catch (Throwable e) {
            return false;
        }
    }

    /** 返回当前存活的 UserService；不存活时返回 null，不做任何等待。 */
    private IDcbShell aliveService() {
        IDcbShell current = service;
        if (current == null) return null;
        try {
            IBinder binder = current.asBinder();
            if (binder != null && binder.isBinderAlive()) return current;
        } catch (Throwable ignored) {
        }
        clearServiceState();
        return null;
    }

    private void resetBindingState() {
        synchronized (serviceLock) {
            binding = false;
            bindingStartedAt = 0;
            serviceLock.notifyAll();
        }
    }

    private void clearServiceState() {
        service = null;
        resetBindingState();
    }

    private ShizukuManager(Context context) {
        appContext = context.getApplicationContext();
        appDataDir = new File(appContext.getFilesDir(), ".dcb");
        try {
            Shizuku.addBinderReceivedListenerSticky(() -> notifyStatus());
            Shizuku.addBinderDeadListener(() -> {
                clearServiceState();
                notifyStatus();
            });
            Shizuku.addRequestPermissionResultListener((requestCode, grantResult) -> {
                if (grantResult == PackageManager.PERMISSION_GRANTED) clearServiceState();
                notifyStatus();
            });
        } catch (Throwable ignored) {
        }
    }

    public static synchronized ShizukuManager get(Context context) {
        if (instance == null) instance = new ShizukuManager(context);
        return instance;
    }

    public void addListener(StatusListener listener) {
        if (listener != null && !listeners.contains(listener)) {
            listeners.add(listener);
            if (isGranted()) bindServiceIfNeeded();
        }
    }

    public void removeListener(StatusListener listener) {
        listeners.remove(listener);
    }

    private void notifyStatus() {
        if (isGranted() && !isServiceAlive()) {
            bindServiceIfNeeded();
        }
        JSONObject status = status();
        for (StatusListener listener : listeners) {
            try {
                listener.onStatusChanged(status);
            } catch (Throwable ignored) {
            }
        }
    }

    public boolean isInstalled() {
        try {
            appContext.getPackageManager().getPackageInfo(SHIZUKU_PACKAGE, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean isRunning() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable e) {
            return false;
        }
    }

    public boolean isGranted() {
        try {
            if (!isRunning()) return false;
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable e) {
            return false;
        }
    }

    public JSONObject status() {
        JSONObject out = new JSONObject();
        try {
            boolean installed = isInstalled();
            boolean running = isRunning();
            boolean granted = running && isGranted();
            out.put("installed", installed);
            out.put("running", running);
            out.put("granted", granted);
            out.put("canRequest", running && !granted);
            out.put("serviceReady", isServiceAlive());
            // 直连通道只需 Shizuku Binder 与已授权即可工作
            out.put("directReady", granted);
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 在 UI 线程调用：弹出 Shizuku 的一次性授权对话框。 */
    public void requestPermission() throws IOException {
        if (!isInstalled()) throw new IOException("尚未安装 Shizuku，请先下载并安装 Shizuku");
        if (!isRunning()) throw new IOException("Shizuku 服务未运行，请先打开 Shizuku 并启动服务");
        if (isGranted()) {
            bindServiceIfNeeded();
            notifyStatus();
            return;
        }
        try {
            Shizuku.requestPermission(PERMISSION_REQUEST_CODE);
        } catch (Throwable e) {
            throw new IOException("无法请求 Shizuku 授权：" + e.getMessage());
        }
    }

    private void buildServiceArgs() {
        if (serviceArgs != null) return;
        boolean debuggable = (appContext.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        serviceArgs = new Shizuku.UserServiceArgs(new ComponentName(appContext.getPackageName(), ShellUserService.class.getName()))
                .daemon(false)
                .tag("dcb_shell")
                .version(USER_SERVICE_VERSION)
                .processNameSuffix("shell")
                .debuggable(debuggable);
    }

    private void bindServiceIfNeeded() {
        if (isServiceAlive()) return;
        if (!isRunning() || !isGranted()) return;
        synchronized (serviceLock) {
            if (isServiceAlive()) return;
            long now = SystemClock.elapsedRealtime();
            if (binding) {
                // 绑定请求超过阈值仍无回调，视为失效并允许重新绑定，避免一直等到超时
                if (now - bindingStartedAt < BIND_STALE_MS) return;
                binding = false;
            }
            binding = true;
            bindingStartedAt = now;
            buildServiceArgs();
            final Shizuku.UserServiceArgs args = serviceArgs;
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    Shizuku.bindUserService(args, serviceConnection);
                } catch (Throwable e) {
                    resetBindingState();
                }
            });
        }
    }

    public void shutdown() {
        try {
            if (serviceArgs != null) Shizuku.unbindUserService(serviceArgs, serviceConnection, true);
        } catch (Throwable ignored) {
        }
        clearServiceState();
    }

    public static String quote(String value) {
        return "'" + String.valueOf(value).replace("'", "'\\''") + "'";
    }

    public boolean isAppPath(String path) {
        if (path == null) return false;
        try {
            String root = appDataDir.getCanonicalPath();
            String target = new File(path).getCanonicalPath();
            return target.equals(root) || target.startsWith(root + File.separator);
        } catch (Exception e) {
            return false;
        }
    }

    private static String messageOf(Throwable e) {
        if (e == null) return "未知错误";
        String msg = e.getMessage();
        return msg == null || msg.isEmpty() ? e.getClass().getSimpleName() : msg;
    }

    private static void joinQuietly(Thread thread, long ms) {
        try {
            thread.join(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /* ---------------------------- Shizuku 直连进程通道 ---------------------------- */

    private IRemoteProcess createDirectProcess(String[] command, String cwd) throws IOException {
        if (!isInstalled()) throw new IOException("尚未安装 Shizuku，请先安装并启动 Shizuku");
        if (!isRunning()) throw new IOException("Shizuku 服务未运行，请先打开 Shizuku 并启动服务");
        if (!isGranted()) throw new IOException("Shizuku 尚未授权，请前往「设置 → 数据与关于 → Shizuku 权限」完成授权");
        IBinder binder = null;
        try {
            binder = Shizuku.getBinder();
        } catch (Throwable ignored) {
        }
        if (binder == null || !binder.pingBinder()) {
            throw new IOException("Shizuku 服务未连接，请确认 Shizuku 正在运行并已启动服务");
        }
        try {
            IShizukuService shellService = IShizukuService.Stub.asInterface(binder);
            if (shellService == null) throw new IOException("Shizuku 服务不可用");
            IRemoteProcess process = shellService.newProcess(command, null, cwd == null || cwd.isEmpty() ? null : cwd);
            if (process == null) throw new IOException("Shizuku 无法创建进程");
            return process;
        } catch (IOException e) {
            throw e;
        } catch (Throwable e) {
            throw new IOException("Shizuku 执行命令失败：" + messageOf(e));
        }
    }

    private static Thread startPipeReader(final InputStream stream, final ByteArrayOutputStream buffer, final int maxBytes) {
        Thread thread = new Thread(() -> {
            byte[] buf = new byte[8192];
            int n;
            try (InputStream in = stream) {
                while ((n = in.read(buf)) != -1) {
                    synchronized (buffer) {
                        int remain = maxBytes - buffer.size();
                        if (remain > 0) buffer.write(buf, 0, Math.min(n, remain));
                    }
                }
            } catch (Throwable ignored) {
            }
        }, "dcb-direct-pipe");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private DirectResult directProcess(String[] command, String cwd, byte[] stdin, long timeoutMs, int maxOutBytes, int maxErrBytes) throws IOException {
        final IRemoteProcess process = createDirectProcess(command, cwd);
        final ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        final ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        Thread outThread = null;
        Thread errThread = null;
        try {
            ParcelFileDescriptor inPfd = process.getInputStream();
            if (inPfd != null) outThread = startPipeReader(new ParcelFileDescriptor.AutoCloseInputStream(inPfd), outBuf, maxOutBytes);
            ParcelFileDescriptor errPfd = process.getErrorStream();
            if (errPfd != null) errThread = startPipeReader(new ParcelFileDescriptor.AutoCloseInputStream(errPfd), errBuf, maxErrBytes);
            ParcelFileDescriptor outPfd = process.getOutputStream();
            if (outPfd != null) {
                if (stdin == null) {
                    try {
                        new ParcelFileDescriptor.AutoCloseOutputStream(outPfd).close();
                    } catch (Throwable ignored) {
                    }
                } else {
                    final ParcelFileDescriptor pfd = outPfd;
                    Thread inThread = new Thread(() -> {
                        try (OutputStream os = new ParcelFileDescriptor.AutoCloseOutputStream(pfd)) {
                            os.write(stdin);
                            os.flush();
                        } catch (Throwable ignored) {
                        }
                    }, "dcb-direct-stdin");
                    inThread.setDaemon(true);
                    inThread.start();
                }
            }
        } catch (Throwable e) {
            try {
                process.destroy();
            } catch (Throwable ignored) {
            }
            throw new IOException("读取进程管道失败：" + messageOf(e));
        }

        final Object waitLock = new Object();
        final AtomicBoolean finished = new AtomicBoolean(false);
        final AtomicInteger exitCode = new AtomicInteger(-1);
        Thread waiter = new Thread(() -> {
            try {
                exitCode.set(process.waitFor());
            } catch (Throwable ignored) {
            }
            finished.set(true);
            synchronized (waitLock) {
                waitLock.notifyAll();
            }
        }, "dcb-direct-wait");
        waiter.setDaemon(true);
        waiter.start();

        boolean timedOut = false;
        long deadline = timeoutMs > 0 ? SystemClock.elapsedRealtime() + timeoutMs : Long.MAX_VALUE;
        synchronized (waitLock) {
            while (!finished.get()) {
                long waitMs;
                if (timeoutMs <= 0) {
                    waitMs = 500;
                } else {
                    long remain = deadline - SystemClock.elapsedRealtime();
                    if (remain <= 0) {
                        timedOut = true;
                        break;
                    }
                    waitMs = Math.min(remain, 300);
                }
                try {
                    waitLock.wait(waitMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (timedOut) {
            try {
                process.destroy();
            } catch (Throwable ignored) {
            }
            synchronized (waitLock) {
                long grace = SystemClock.elapsedRealtime() + 1500;
                while (!finished.get() && SystemClock.elapsedRealtime() < grace) {
                    try {
                        waitLock.wait(100);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        if (outThread != null) joinQuietly(outThread, 1500);
        if (errThread != null) joinQuietly(errThread, 1500);

        int code = exitCode.get();
        if (code < 0) {
            try {
                code = process.exitValue();
            } catch (Throwable ignored) {
            }
        }
        DirectResult result = new DirectResult();
        result.timedOut = timedOut;
        result.code = timedOut ? -1 : code;
        synchronized (outBuf) {
            result.stdout = outBuf.toByteArray();
        }
        synchronized (errBuf) {
            result.stderr = errBuf.toByteArray();
        }
        if (timedOut && result.stderr.length == 0) {
            result.stderr = "命令执行超时".getBytes(StandardCharsets.UTF_8);
        }
        return result;
    }

    private DirectResult directShell(String script, String cwd, byte[] stdin, long timeoutMs, int maxOutBytes, int maxErrBytes, String... args) throws IOException {
        String[] command;
        if (args == null || args.length == 0) {
            command = new String[]{"sh", "-c", script == null ? "" : script};
        } else {
            command = new String[4 + args.length];
            command[0] = "sh";
            command[1] = "-c";
            command[2] = script == null ? "" : script;
            command[3] = "sh";
            System.arraycopy(args, 0, command, 4, args.length);
        }
        return directProcess(command, cwd, stdin, timeoutMs, maxOutBytes, maxErrBytes);
    }

    /* ------------------------------ 命令执行 ------------------------------ */

    public ExecResult exec(String script, String cwd, long timeoutMs) throws IOException {
        return exec(script, cwd, timeoutMs, 8 * 1024 * 1024);
    }

    public ExecResult exec(String script, String cwd, long timeoutMs, int maxBytes) throws IOException {
        IDcbShell shell = aliveService();
        if (shell != null) {
            try {
                int timeout = (int) Math.min(Integer.MAX_VALUE, Math.max(0, timeoutMs));
                String raw = shell.execJson(script == null ? "" : script, cwd == null ? "" : cwd, timeout);
                JSONObject json = new JSONObject(raw);
                ExecResult result = new ExecResult();
                result.code = json.optInt("code", -1);
                result.stdout = json.optString("stdout", "");
                result.stderr = json.optString("stderr", "");
                result.timedOut = json.optBoolean("timedOut", false);
                if (result.stdout.length() > maxBytes) result.stdout = result.stdout.substring(0, maxBytes);
                if (result.stderr.length() > 512 * 1024) result.stderr = result.stderr.substring(0, 512 * 1024);
                return result;
            } catch (RemoteException e) {
                clearServiceState();
            } catch (Exception e) {
                if (!(e instanceof IOException) && !(e instanceof org.json.JSONException)) {
                    throw new IOException(messageOf(e));
                }
            }
        }
        DirectResult res = directShell(script == null ? "" : script, cwd, null, timeoutMs, Math.max(maxBytes + 1024, 4096), 512 * 1024);
        ExecResult result = new ExecResult();
        result.code = res.timedOut ? -1 : res.code;
        result.stdout = new String(res.stdout, StandardCharsets.UTF_8);
        result.stderr = new String(res.stderr, StandardCharsets.UTF_8);
        result.timedOut = res.timedOut;
        if (result.stdout.length() > maxBytes) result.stdout = result.stdout.substring(0, maxBytes);
        if (result.stderr.length() > 512 * 1024) result.stderr = result.stderr.substring(0, 512 * 1024);
        return result;
    }

    /* ------------------------------ 流式终端 ------------------------------ */

    public JSONObject startStream(String requestId, String script, String cwd) throws IOException {
        IDcbShell shell = aliveService();
        if (shell != null) {
            try {
                String raw = shell.startStream(requestId, script == null ? "" : script, cwd == null ? "" : cwd);
                JSONObject json = new JSONObject(raw);
                if (!json.optBoolean("ok", false)) {
                    throw new IOException(json.optString("error", "命令启动失败"));
                }
                return json;
            } catch (RemoteException e) {
                clearServiceState();
            } catch (Exception e) {
                if (e instanceof IOException) throw (IOException) e;
                if (!(e instanceof org.json.JSONException)) throw new IOException(messageOf(e));
            }
        }
        return startDirectStream(requestId, script == null ? "" : script, cwd == null ? "" : cwd);
    }

    private JSONObject startDirectStream(String requestId, String script, String cwd) throws IOException {
        final IRemoteProcess process = createDirectProcess(new String[]{"sh", "-c", script}, cwd);
        final DirectStream entry = new DirectStream();
        entry.process = process;
        directStreams.put(requestId, entry);
        try {
            startStreamPump(entry, process.getInputStream(), true);
            startStreamPump(entry, process.getErrorStream(), false);
            ParcelFileDescriptor outPfd = process.getOutputStream();
            if (outPfd != null) {
                try {
                    new ParcelFileDescriptor.AutoCloseOutputStream(outPfd).close();
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable e) {
            try {
                process.destroy();
            } catch (Throwable ignored) {
            }
            directStreams.remove(requestId);
            throw new IOException("读取进程管道失败：" + messageOf(e));
        }
        Thread waiter = new Thread(() -> {
            int code = -1;
            try {
                code = process.waitFor();
            } catch (Throwable ignored) {
            }
            synchronized (entry.lock) {
                entry.code = entry.aborted ? 130 : code;
                entry.done = true;
                entry.lock.notifyAll();
            }
        }, "dcb-direct-stream-wait");
        waiter.setDaemon(true);
        waiter.start();
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
        } catch (Exception ignored) {
        }
        return out;
    }

    private void startStreamPump(final DirectStream entry, ParcelFileDescriptor pfd, final boolean stdout) {
        if (pfd == null) return;
        Thread thread = new Thread(() -> {
            try (InputStreamReader reader = new InputStreamReader(new ParcelFileDescriptor.AutoCloseInputStream(pfd), StandardCharsets.UTF_8)) {
                char[] buf = new char[2048];
                int n;
                while ((n = reader.read(buf)) != -1) {
                    synchronized (entry.lock) {
                        if (entry.totalChars < DirectStream.MAX_CHARS) {
                            int allow = Math.min(n, DirectStream.MAX_CHARS - entry.totalChars);
                            if (stdout) entry.stdout.append(buf, 0, allow);
                            else entry.stderr.append(buf, 0, allow);
                            entry.totalChars += allow;
                        }
                        entry.lock.notifyAll();
                    }
                }
            } catch (Throwable ignored) {
            }
        }, "dcb-direct-stream-" + (stdout ? "out" : "err"));
        thread.setDaemon(true);
        thread.start();
    }

    public JSONObject pollStream(String requestId, int waitMs) throws IOException {
        IDcbShell shell = aliveService();
        if (shell != null) {
            try {
                return new JSONObject(shell.pollStream(requestId, waitMs));
            } catch (RemoteException e) {
                clearServiceState();
            } catch (Exception e) {
                if (!(e instanceof org.json.JSONException)) throw new IOException(messageOf(e));
            }
        }
        DirectStream entry = directStreams.get(requestId);
        JSONObject result = new JSONObject();
        try {
            if (entry == null) {
                result.put("done", true);
                result.put("code", -1);
                result.put("aborted", true);
                result.put("stdout", "");
                result.put("stderr", "");
                return result;
            }
            boolean remove = false;
            synchronized (entry.lock) {
                long deadline = SystemClock.elapsedRealtime() + Math.max(0, waitMs);
                while (!entry.done && entry.stdout.length() == 0 && entry.stderr.length() == 0) {
                    long remain = deadline - SystemClock.elapsedRealtime();
                    if (remain <= 0) break;
                    try {
                        entry.lock.wait(remain);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                result.put("done", entry.done);
                result.put("code", entry.done ? entry.code : -1);
                result.put("aborted", entry.aborted);
                result.put("stdout", entry.stdout.toString());
                result.put("stderr", entry.stderr.toString());
                entry.stdout.setLength(0);
                entry.stderr.setLength(0);
                if (entry.done) remove = true;
            }
            if (remove) directStreams.remove(requestId);
            return result;
        } catch (Exception e) {
            throw new IOException(messageOf(e));
        }
    }

    public void abortStream(String requestId) {
        try {
            IDcbShell shell = aliveService();
            if (shell != null) shell.abortStream(requestId);
        } catch (Throwable ignored) {
        }
        DirectStream entry = directStreams.get(requestId);
        if (entry != null) {
            entry.aborted = true;
            try {
                entry.process.destroy();
            } catch (Throwable ignored) {
            }
        }
    }

    /* ------------------------------ 文件操作 ------------------------------ */

    /** 返回 {type, size}；type: "N" 不存在、"D" 目录、"F" 文件。 */
    public String[] stat(String path) throws IOException {
        if (isAppPath(path)) {
            File file = new File(path);
            if (!file.exists()) return new String[]{"N", "0"};
            return new String[]{file.isDirectory() ? "D" : "F", String.valueOf(file.length())};
        }
        IDcbShell shell = aliveService();
        if (shell != null) {
            try {
                String raw = shell.stat(path);
                JSONObject json = new JSONObject(raw);
                return new String[]{json.optString("type", "N"), String.valueOf(json.optLong("size", 0))};
            } catch (RemoteException e) {
                clearServiceState();
            } catch (Exception e) {
                if (!(e instanceof org.json.JSONException)) throw new IOException(messageOf(e));
            }
        }
        return statDirect(path);
    }

    private String[] statDirect(String path) throws IOException {
        String script = "if [ -d \"$1\" ]; then printf 'D:0'; elif [ -e \"$1\" ]; then s=$(stat -c %s -- \"$1\" 2>/dev/null); printf 'F:%s' \"${s:-0}\"; else printf 'N:0'; fi";
        DirectResult res = directShell(script, null, null, 15000, 4096, 4096, path);
        if (res.timedOut) throw new IOException("读取路径状态超时：" + path);
        String text = new String(res.stdout, StandardCharsets.UTF_8).trim();
        int idx = text.indexOf(':');
        if (idx <= 0) {
            if (res.code == 0) return new String[]{"N", "0"};
            String err = new String(res.stderr, StandardCharsets.UTF_8).trim();
            throw new IOException(err.isEmpty() ? "无法读取路径：" + path : err);
        }
        String type = text.substring(0, idx);
        String size = text.substring(idx + 1);
        if (!"D".equals(type) && !"F".equals(type) && !"N".equals(type)) type = "N";
        try {
            Long.parseLong(size);
        } catch (Exception e) {
            size = "0";
        }
        return new String[]{type, size};
    }

    public boolean exists(String path) throws IOException {
        return !"N".equals(stat(path)[0]);
    }

    public boolean isDirectory(String path) throws IOException {
        return "D".equals(stat(path)[0]);
    }

    public long size(String path) throws IOException {
        try {
            return Long.parseLong(stat(path)[1]);
        } catch (Exception e) {
            return 0;
        }
    }

    public byte[] readBytes(String path, long maxBytes) throws IOException {
        if (isAppPath(path)) {
            File file = new File(path);
            if (file.length() > maxBytes) throw new IOException("文件过大（>" + (maxBytes / 1024 / 1024) + "MB），请使用终端命令处理");
            try (InputStream in = new FileInputStream(file)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                return out.toByteArray();
            }
        }
        String[] st = stat(path);
        if ("N".equals(st[0])) throw new IOException("文件不存在：" + path);
        if ("D".equals(st[0])) throw new IOException("该路径是文件夹：" + path);
        long len = 0;
        try {
            len = Long.parseLong(st[1]);
        } catch (Exception ignored) {
        }
        if (len > maxBytes) throw new IOException("文件过大（>" + (maxBytes / 1024 / 1024) + "MB），请使用终端命令处理");
        IDcbShell shell = aliveService();
        if (shell != null) {
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                long offset = 0;
                while (true) {
                    byte[] chunk = shell.readFileChunk(path, offset, CHUNK_SIZE);
                    if (chunk == null || chunk.length == 0) break;
                    out.write(chunk);
                    offset += chunk.length;
                    if (out.size() > maxBytes + 512 * 1024) throw new IOException("文件过大，已停止读取");
                }
                return out.toByteArray();
            } catch (RemoteException e) {
                clearServiceState();
            }
        }
        int cap = (int) Math.max(1024, Math.min(maxBytes + 1024, 64L * 1024 * 1024));
        DirectResult res = directShell("cat -- \"$1\"", null, null, 120000, cap, 8192, path);
        if (res.timedOut) throw new IOException("读取文件超时：" + path);
        if (res.code != 0 && res.stdout.length == 0) {
            String err = new String(res.stderr, StandardCharsets.UTF_8).trim();
            throw new IOException(err.isEmpty() ? "读取文件失败：" + path : err);
        }
        return res.stdout;
    }

    public String readText(String path, long maxBytes) throws IOException {
        return new String(readBytes(path, maxBytes), StandardCharsets.UTF_8);
    }

    public long writeBytes(String path, byte[] content) throws IOException {
        if (content == null) content = new byte[0];
        if (isAppPath(path)) {
            File file = new File(path);
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            try (FileOutputStream fos = new FileOutputStream(file)) {
                fos.write(content);
            }
            return content.length;
        }
        IDcbShell shell = aliveService();
        if (shell != null) {
            try {
                if (content.length == 0) {
                    shell.writeFileRange(path, 0, new byte[0], true, true);
                } else {
                    int offset = 0;
                    while (offset < content.length) {
                        int len = Math.min(CHUNK_SIZE, content.length - offset);
                        byte[] chunk = new byte[len];
                        System.arraycopy(content, offset, chunk, 0, len);
                        boolean first = offset == 0;
                        boolean last = offset + len >= content.length;
                        shell.writeFileRange(path, offset, chunk, first, last);
                        offset += len;
                    }
                }
                clearDirCache();
                return content.length;
            } catch (RemoteException e) {
                clearServiceState();
            }
        }
        String script = "p=$1; d=$(dirname -- \"$p\"); if [ ! -d \"$d\" ]; then mkdir -p -- \"$d\" || exit 1; fi; cat > \"$p\"";
        DirectResult res = directShell(script, null, content, 120000, 4096, 8192, path);
        if (res.timedOut) throw new IOException("写入文件超时：" + path);
        if (res.code != 0) {
            String err = new String(res.stderr, StandardCharsets.UTF_8).trim();
            throw new IOException(err.isEmpty() ? "写入文件失败：" + path : err);
        }
        clearDirCache();
        return content.length;
    }

    public void mkdirs(String path) throws IOException {
        if (isAppPath(path)) {
            File file = new File(path);
            if (!file.exists() && !file.mkdirs()) throw new IOException("无法创建目录：" + path);
            return;
        }
        IDcbShell shell = aliveService();
        if (shell != null) {
            try {
                shell.mkdirs(path);
                clearDirCache();
                return;
            } catch (RemoteException e) {
                clearServiceState();
            }
        }
        DirectResult res = directShell("mkdir -p -- \"$1\"", null, null, 30000, 4096, 8192, path);
        if (res.timedOut) throw new IOException("创建目录超时：" + path);
        if (res.code != 0) {
            String err = new String(res.stderr, StandardCharsets.UTF_8).trim();
            throw new IOException(err.isEmpty() ? "创建目录失败：" + path : err);
        }
        clearDirCache();
    }

    public void delete(String path) throws IOException {
        if (isAppPath(path)) {
            deleteRecursive(new File(path));
            return;
        }
        IDcbShell shell = aliveService();
        if (shell != null) {
            try {
                shell.delete(path);
                clearDirCache();
                return;
            } catch (RemoteException e) {
                clearServiceState();
            }
        }
        DirectResult res = directShell("rm -rf -- \"$1\"", null, null, 60000, 4096, 8192, path);
        if (res.timedOut) throw new IOException("删除超时：" + path);
        if (res.code != 0) {
            String err = new String(res.stderr, StandardCharsets.UTF_8).trim();
            throw new IOException(err.isEmpty() ? "删除失败：" + path : err);
        }
        clearDirCache();
    }

    private void deleteRecursive(File file) throws IOException {
        if (!file.exists()) throw new IOException("路径不存在");
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursive(child);
            }
        }
        if (!file.delete()) throw new IOException("无法删除：" + file.getAbsolutePath());
    }

    private void clearDirCache() {
        dirCache.clear();
    }

    /* ------------------------------ 目录遍历 ------------------------------ */

    public EntryPage listEntriesPage(String path, int offset, int limit) throws IOException {
        int safeOffset = Math.max(0, offset);
        int safeLimit = Math.max(1, Math.min(limit, 1000));
        if (isAppPath(path)) {
            return slicePage(listEntriesJava(path), safeOffset, safeLimit);
        }
        IDcbShell shell = aliveService();
        if (shell != null) {
            EntryPage page = null;
            try {
                String raw = shell.listDirPage(path, safeOffset, safeLimit);
                JSONObject json = new JSONObject(raw);
                String error = json.optString("error", "");
                if (!error.isEmpty()) throw new IOException(error);
                page = new EntryPage();
                page.total = json.optInt("total", 0);
                page.nextOffset = json.optInt("nextOffset", safeOffset);
                page.hasMore = json.optBoolean("hasMore", false);
                JSONArray array = json.optJSONArray("entries");
                if (array != null) {
                    for (int i = 0; i < array.length(); i++) {
                        JSONObject item = array.optJSONObject(i);
                        if (item == null) continue;
                        Entry entry = new Entry();
                        entry.name = item.optString("name", "");
                        entry.dir = item.optBoolean("dir", false);
                        entry.size = item.optLong("size", 0);
                        if (!entry.name.isEmpty()) page.entries.add(entry);
                    }
                }
                return page;
            } catch (RemoteException e) {
                clearServiceState();
            } catch (Exception e) {
                // UserService 返回异常/旧版本不支持分页时，走直连通道重试
            }
        }
        List<Entry> all = listEntriesDirectCached(path, safeOffset == 0);
        return slicePage(all, safeOffset, safeLimit);
    }

    /** 供工具等内部调用：遍历所有分页拉取完整目录。 */
    public List<Entry> listEntries(String path) throws IOException {
        if (isAppPath(path)) return listEntriesJava(path);
        IDcbShell shell = aliveService();
        if (shell != null) {
            try {
                List<Entry> list = new ArrayList<>();
                int offset = 0;
                for (int guard = 0; guard < 1000; guard++) {
                    EntryPage page = listEntriesPage(path, offset, 500);
                    list.addAll(page.entries);
                    if (!page.hasMore) break;
                    if (page.nextOffset <= offset) break;
                    offset = page.nextOffset;
                }
                return list;
            } catch (Exception e) {
                // 回退直连
            }
        }
        return new ArrayList<>(listEntriesDirectCached(path, true));
    }

    private static EntryPage slicePage(List<Entry> all, int offset, int limit) {
        EntryPage page = new EntryPage();
        page.total = all.size();
        int from = Math.min(offset, all.size());
        int to = Math.min(all.size(), from + limit);
        page.entries.addAll(all.subList(from, to));
        page.nextOffset = to;
        page.hasMore = to < all.size();
        return page;
    }

    private List<Entry> listEntriesDirectCached(String path, boolean refresh) throws IOException {
        long now = SystemClock.elapsedRealtime();
        if (!refresh) {
            DirCache cached = dirCache.get(path);
            if (cached != null && now - cached.at < 30000) return cached.entries;
        }
        List<Entry> list = listEntriesDirect(path);
        DirCache entry = new DirCache();
        entry.at = now;
        entry.entries = list;
        if (dirCache.size() > 16) dirCache.clear();
        dirCache.put(path, entry);
        return list;
    }

    private List<Entry> listEntriesDirect(String path) throws IOException {
        // 通过 shell 的 glob 与内置 test 列出所有条目（含隐藏文件），名称用 NUL 分隔避免特殊字符/换行问题；
        // 仅对非目录条目调用 stat 获取大小。
        String script =
                "p=$1\n" +
                "if [ ! -d \"$p\" ]; then printf 'E\\000目录不存在或不是文件夹\\000'; exit 1; fi\n" +
                "cd \"$p\" || { printf 'E\\000无法进入目录\\000'; exit 1; }\n" +
                "for f in * .[!.]* ..?*; do\n" +
                "  [ -e \"$f\" ] || [ -L \"$f\" ] || continue\n" +
                "  if [ -d \"$f\" ]; then\n" +
                "    printf 'D\\0000\\000%s\\000' \"$f\"\n" +
                "  else\n" +
                "    s=$(stat -c %s -- \"$f\" 2>/dev/null)\n" +
                "    [ -n \"$s\" ] || s=0\n" +
                "    printf 'F\\000%s\\000%s\\000' \"$s\" \"$f\"\n" +
                "  fi\n" +
                "done\n";
        DirectResult res = directShell(script, null, null, 180000, 64 * 1024 * 1024, 16384, path);
        if (res.timedOut) throw new IOException("读取目录超时：" + path);
        List<String> tokens = splitNul(res.stdout);
        if (res.code != 0) {
            if (!tokens.isEmpty() && "E".equals(tokens.get(0))) {
                String msg = tokens.size() > 1 ? tokens.get(1) : "无法读取目录";
                throw new IOException(msg.isEmpty() ? "无法读取目录：" + path : msg);
            }
            String err = new String(res.stderr, StandardCharsets.UTF_8).trim();
            throw new IOException(err.isEmpty() ? "无法读取目录：" + path : err);
        }
        List<Entry> list = new ArrayList<>();
        for (int i = 0; i + 2 < tokens.size(); i += 3) {
            String type = tokens.get(i);
            if ("E".equals(type)) {
                String msg = tokens.get(i + 1);
                throw new IOException(msg.isEmpty() ? "无法读取目录：" + path : msg);
            }
            String sizeText = tokens.get(i + 1);
            String name = tokens.get(i + 2);
            if (name.isEmpty()) continue;
            Entry entry = new Entry();
            entry.name = name;
            entry.dir = "D".equals(type);
            entry.size = 0;
            if (!entry.dir) {
                try {
                    entry.size = Long.parseLong(sizeText);
                } catch (Exception ignored) {
                }
            }
            list.add(entry);
        }
        sortEntries(list);
        return list;
    }

    private static List<String> splitNul(byte[] data) {
        List<String> tokens = new ArrayList<>();
        if (data == null || data.length == 0) return tokens;
        int start = 0;
        for (int i = 0; i < data.length; i++) {
            if (data[i] == 0) {
                tokens.add(new String(data, start, i - start, StandardCharsets.UTF_8));
                start = i + 1;
            }
        }
        return tokens;
    }

    public List<Entry> listEntriesJava(String path) throws IOException {
        File dir = new File(path);
        if (!dir.exists()) throw new IOException("目录不存在：" + path);
        if (!dir.isDirectory()) throw new IOException("不是文件夹：" + path);
        File[] files = dir.listFiles();
        if (files == null) throw new IOException("无法读取目录：" + path);
        List<Entry> list = new ArrayList<>();
        for (File child : files) {
            if (".".equals(child.getName()) || "..".equals(child.getName())) continue;
            Entry entry = new Entry();
            entry.name = child.getName();
            entry.dir = child.isDirectory();
            entry.size = entry.dir ? 0 : child.length();
            list.add(entry);
        }
        sortEntries(list);
        return list;
    }

    private void sortEntries(List<Entry> list) {
        list.sort(new Comparator<Entry>() {
            @Override
            public int compare(Entry a, Entry b) {
                if (a.dir != b.dir) return a.dir ? -1 : 1;
                return a.name.compareToIgnoreCase(b.name);
            }
        });
    }
}
