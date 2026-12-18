package com.dgxay.code;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.os.RemoteException;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Shizuku UserService：由 Shizuku 以 shell（ADB）UID 启动，执行手机文件操作与命令。
 * 不在应用主进程运行，因此拥有 ADB 权限，可访问 /sdcard 等共享存储而无需 SAF / 存储权限弹窗。
 */
public class ShellUserService extends Service {
    private static final int MAX_EXEC_BYTES = 8 * 1024 * 1024;

    private static class StreamEntry {
        Process process;
        final StringBuilder outBuf = new StringBuilder();
        final StringBuilder errBuf = new StringBuilder();
        boolean done = false;
        boolean aborted = false;
        int code = -1;
    }

    private final Map<String, StreamEntry> streams = new ConcurrentHashMap<>();

    private static byte[] readAllCapped(InputStream in, int maxBytes) {
        if (in == null) return new byte[0];
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = stream.read(buf)) != -1) {
                if (out.size() < maxBytes) out.write(buf, 0, Math.min(n, maxBytes - out.size()));
            }
            return out.toByteArray();
        } catch (IOException e) {
            return new byte[0];
        }
    }

    private static String detectEncoding(byte[] prefix) {
        if (prefix.length >= 2) {
            int b0 = prefix[0] & 0xFF;
            int b1 = prefix[1] & 0xFF;
            if (b0 == 0xFF && b1 == 0xFE) return "UTF-16LE";
            if (b0 == 0xFE && b1 == 0xFF) return "UTF-16BE";
        }
        return "UTF-8";
    }

    private static String decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        String enc = detectEncoding(bytes);
        int offset = ("UTF-16LE".equals(enc) || "UTF-16BE".equals(enc)) ? 2 : 0;
        try {
            return new String(bytes, offset, bytes.length - offset, enc);
        } catch (Exception e) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private final IDcbShell.Stub binder = new IDcbShell.Stub() {
        @Override
        public String ping() {
            return "pong";
        }

        @Override
        public String execJson(String script, String cwd, int timeoutMs) throws RemoteException {
            JSONObject result = new JSONObject();
            try {
                ProcessBuilder builder = new ProcessBuilder("sh", "-c", script == null ? "" : script);
                if (cwd != null && !cwd.isEmpty()) {
                    File dir = new File(cwd);
                    if (dir.isDirectory()) builder.directory(dir);
                }
                Process process = builder.start();
                final byte[][] outHolder = new byte[1][];
                final byte[][] errHolder = new byte[1][];
                Thread outThread = new Thread(() -> outHolder[0] = readAllCapped(process.getInputStream(), MAX_EXEC_BYTES));
                Thread errThread = new Thread(() -> errHolder[0] = readAllCapped(process.getErrorStream(), 512 * 1024));
                outThread.start();
                errThread.start();
                boolean finished;
                if (timeoutMs > 0) finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
                else {
                    process.waitFor();
                    finished = true;
                }
                boolean timedOut = false;
                if (!finished) {
                    timedOut = true;
                    process.destroy();
                    if (!process.waitFor(1500, TimeUnit.MILLISECONDS)) process.destroyForcibly();
                }
                outThread.join(2000);
                errThread.join(2000);
                int code;
                try {
                    code = process.exitValue();
                } catch (Exception e) {
                    code = -1;
                }
                result.put("code", code);
                result.put("stdout", decode(outHolder[0]));
                result.put("stderr", decode(errHolder[0]));
                result.put("timedOut", timedOut);
            } catch (Exception e) {
                try {
                    result.put("code", -1);
                    result.put("stdout", "");
                    result.put("stderr", e.getMessage() == null ? "执行失败" : e.getMessage());
                    result.put("timedOut", false);
                } catch (Exception ignored) {
                }
            }
            return result.toString();
        }

        @Override
        public String startStream(String requestId, String script, String cwd) throws RemoteException {
            JSONObject result = new JSONObject();
            try {
                ProcessBuilder builder = new ProcessBuilder("sh", "-c", script == null ? "" : script);
                if (cwd != null && !cwd.isEmpty()) {
                    File dir = new File(cwd);
                    if (dir.isDirectory()) builder.directory(dir);
                }
                Process process = builder.start();
                final StreamEntry entry = new StreamEntry();
                entry.process = process;
                streams.put(requestId, entry);

                Thread outThread = new Thread(() -> pumpStream(entry, process.getInputStream(), true));
                Thread errThread = new Thread(() -> pumpStream(entry, process.getErrorStream(), false));
                outThread.setDaemon(true);
                errThread.setDaemon(true);
                outThread.start();
                errThread.start();

                Thread waiter = new Thread(() -> {
                    int code = -1;
                    try {
                        code = process.waitFor();
                    } catch (InterruptedException ignored) {
                    }
                    try {
                        outThread.join(1500);
                        errThread.join(1500);
                    } catch (InterruptedException ignored) {
                    }
                    synchronized (entry) {
                        entry.code = entry.aborted ? 130 : code;
                        entry.done = true;
                        entry.notifyAll();
                    }
                });
                waiter.setDaemon(true);
                waiter.start();
                result.put("ok", true);
            } catch (Exception e) {
                try {
                    result.put("ok", false);
                    result.put("error", e.getMessage() == null ? "命令启动失败" : e.getMessage());
                } catch (Exception ignored) {
                }
            }
            return result.toString();
        }

        @Override
        public String pollStream(String requestId, int waitMs) throws RemoteException {
            JSONObject result = new JSONObject();
            StreamEntry entry = streams.get(requestId);
            if (entry == null) {
                try {
                    result.put("done", true);
                    result.put("code", -1);
                    result.put("aborted", true);
                    result.put("stdout", "");
                    result.put("stderr", "");
                } catch (Exception ignored) {
                }
                return result.toString();
            }
            boolean shouldRemove = false;
            synchronized (entry) {
                long deadline = System.currentTimeMillis() + Math.max(0, waitMs);
                while (!entry.done && entry.outBuf.length() == 0 && entry.errBuf.length() == 0) {
                    long remain = deadline - System.currentTimeMillis();
                    if (remain <= 0) break;
                    try {
                        entry.wait(remain);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
                try {
                    result.put("done", entry.done);
                    result.put("code", entry.code);
                    result.put("aborted", entry.aborted);
                    result.put("stdout", entry.outBuf.toString());
                    result.put("stderr", entry.errBuf.toString());
                } catch (Exception ignored) {
                }
                entry.outBuf.setLength(0);
                entry.errBuf.setLength(0);
                if (entry.done) shouldRemove = true;
            }
            if (shouldRemove) streams.remove(requestId);
            return result.toString();
        }

        @Override
        public void abortStream(String requestId) {
            StreamEntry entry = streams.get(requestId);
            if (entry == null) return;
            entry.aborted = true;
            try {
                entry.process.destroy();
            } catch (Throwable ignored) {
            }
            new Thread(() -> {
                try {
                    if (!entry.process.waitFor(800, TimeUnit.MILLISECONDS)) entry.process.destroyForcibly();
                } catch (Exception ignored) {
                }
            }).start();
        }

        @Override
        public String stat(String path) throws RemoteException {
            JSONObject result = new JSONObject();
            try {
                File file = new File(path);
                if (!file.exists()) {
                    result.put("type", "N");
                    result.put("size", 0);
                } else if (file.isDirectory()) {
                    result.put("type", "D");
                    result.put("size", 0);
                } else {
                    result.put("type", "F");
                    result.put("size", file.length());
                }
            } catch (Exception e) {
                throw new RemoteException(e.getMessage() == null ? "无法读取路径" : e.getMessage());
            }
            return result.toString();
        }

        @Override
        public String listDirPage(String path, int offset, int limit) throws RemoteException {
            JSONObject result = new JSONObject();
            try {
                File dir = new File(path);
                if (!dir.exists()) {
                    result.put("error", "目录不存在：" + path);
                    return result.toString();
                }
                if (!dir.isDirectory()) {
                    result.put("error", "不是文件夹：" + path);
                    return result.toString();
                }
                File[] files = dir.listFiles();
                if (files == null) {
                    result.put("error", "无法读取目录（权限不足）：" + path);
                    return result.toString();
                }
                List<File> list = new ArrayList<>();
                Collections.addAll(list, files);
                Collections.sort(list, new Comparator<File>() {
                    @Override
                    public int compare(File a, File b) {
                        boolean ad = a.isDirectory();
                        boolean bd = b.isDirectory();
                        if (ad != bd) return ad ? -1 : 1;
                        int cmp = a.getName().compareToIgnoreCase(b.getName());
                        return cmp != 0 ? cmp : a.getName().compareTo(b.getName());
                    }
                });

                int total = list.size();
                int safeOffset = Math.max(0, offset);
                int safeLimit = Math.max(1, Math.min(limit, 1000));
                JSONArray entries = new JSONArray();
                int consumed = 0;
                for (int i = safeOffset; i < total && entries.length() < safeLimit; i++) {
                    File file = list.get(i);
                    String name = file.getName();
                    if (name == null || ".".equals(name) || "..".equals(name)) {
                        consumed++;
                        continue;
                    }
                    JSONObject entry = new JSONObject();
                    entry.put("name", name);
                    try {
                        entry.put("dir", file.isDirectory());
                        entry.put("size", file.isDirectory() ? 0 : file.length());
                    } catch (Exception e) {
                        // 单个条目状态读取失败时仍保留该条目，避免整个目录列表缺失
                        entry.put("dir", false);
                        entry.put("size", 0);
                    }
                    entries.put(entry);
                    consumed++;
                }
                int nextOffset = Math.min(total, safeOffset + consumed);
                result.put("entries", entries);
                result.put("total", total);
                result.put("nextOffset", nextOffset);
                result.put("hasMore", nextOffset < total);
            } catch (Exception e) {
                try {
                    result.put("error", e.getMessage() == null ? "无法读取目录" : e.getMessage());
                } catch (Exception ignored) {
                }
            }
            return result.toString();
        }

        @Override
        public byte[] readFileChunk(String path, long offset, int len) throws RemoteException {
            int size = Math.max(0, Math.min(len, 256 * 1024));
            try (RandomAccessFile file = new RandomAccessFile(path, "r")) {
                long length = file.length();
                if (offset >= length) return new byte[0];
                file.seek(offset);
                int toRead = (int) Math.min(size, length - offset);
                byte[] buffer = new byte[toRead];
                int read = 0;
                while (read < toRead) {
                    int n = file.read(buffer, read, toRead - read);
                    if (n == -1) break;
                    read += n;
                }
                if (read == toRead) return buffer;
                byte[] trimmed = new byte[read];
                System.arraycopy(buffer, 0, trimmed, 0, read);
                return trimmed;
            } catch (Exception e) {
                throw new RemoteException(e.getMessage() == null ? "读取文件失败" : e.getMessage());
            }
        }

        @Override
        public void writeFileRange(String path, long offset, byte[] data, boolean truncateBefore, boolean truncateAfter) throws RemoteException {
            try {
                File file = new File(path);
                if (truncateBefore) {
                    File parent = file.getParentFile();
                    if (parent != null && !parent.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        parent.mkdirs();
                    }
                }
                try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
                    if (truncateBefore) raf.setLength(0);
                    raf.seek(offset);
                    if (data != null && data.length > 0) raf.write(data);
                    if (truncateAfter) raf.setLength(offset + (data == null ? 0 : data.length));
                }
            } catch (Exception e) {
                throw new RemoteException(e.getMessage() == null ? "写入文件失败" : e.getMessage());
            }
        }

        @Override
        public void mkdirs(String path) throws RemoteException {
            File file = new File(path);
            if (file.exists() && file.isDirectory()) return;
            if (!file.mkdirs() && !file.isDirectory()) {
                throw new RemoteException("无法创建目录：" + path);
            }
        }

        @Override
        public void delete(String path) throws RemoteException {
            File file = new File(path);
            if (!file.exists()) throw new RemoteException("路径不存在：" + path);
            try {
                deleteRecursive(file);
            } catch (IOException e) {
                throw new RemoteException(e.getMessage() == null ? "删除失败" : e.getMessage());
            }
        }

        @Override
        public void destroy() {
            System.exit(0);
        }
    };

    private static void pumpStream(StreamEntry entry, InputStream stream, boolean stdout) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            char[] buffer = new char[2048];
            int n;
            while ((n = reader.read(buffer)) != -1) {
                String text = new String(buffer, 0, n);
                synchronized (entry) {
                    if (stdout) entry.outBuf.append(text);
                    else entry.errBuf.append(text);
                    entry.notifyAll();
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static void deleteRecursive(File file) throws IOException {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursive(child);
            }
        }
        if (!file.delete()) throw new IOException("无法删除：" + file.getAbsolutePath());
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }
}
