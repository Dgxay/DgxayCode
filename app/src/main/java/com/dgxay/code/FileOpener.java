package com.dgxay.code;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.function.Consumer;

/** 打开手机上的文件：通过 Shizuku 读取后放入应用缓存，再以 content:// 交给系统查看器。 */
public class FileOpener {
    public interface Callback {
        void onResult(String error);
    }

    public static String mimeOf(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        String ext = dot >= 0 ? lower.substring(dot + 1) : "";
        switch (ext) {
            case "txt":
            case "log":
            case "md":
            case "markdown":
                return "text/plain";
            case "json":
                return "application/json";
            case "html":
            case "htm":
                return "text/html";
            case "css":
                return "text/css";
            case "js":
            case "mjs":
                return "text/javascript";
            case "xml":
                return "text/xml";
            case "csv":
                return "text/csv";
            case "pdf":
                return "application/pdf";
            case "png":
                return "image/png";
            case "jpg":
            case "jpeg":
                return "image/jpeg";
            case "gif":
                return "image/gif";
            case "webp":
                return "image/webp";
            case "svg":
                return "image/svg+xml";
            case "mp3":
                return "audio/mpeg";
            case "mp4":
                return "video/mp4";
            case "zip":
                return "application/zip";
            case "apk":
                return "application/vnd.android.package-archive";
            default:
                return "*/*";
        }
    }

    public static boolean isHttpUrl(String target) {
        return target != null && (target.startsWith("http://") || target.startsWith("https://"));
    }

    public static void openUrl(Context context, String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Exception ignored) {
        }
    }

    /**
     * 在后台线程读取文件并打开；onResult 在 UI 线程回调，null 表示成功，否则为错误信息。
     */
    public static void openPathAsync(Context context, ShizukuManager fs, String target, Callback callback) {
        if (target == null || target.isEmpty()) {
            callback.onResult("invalid");
            return;
        }
        if (isHttpUrl(target)) {
            openUrl(context, target);
            callback.onResult(null);
            return;
        }
        new Thread(() -> {
            String error = null;
            try {
                File dir = new File(context.getCacheDir(), "share");
                if (!dir.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                }
                String baseName = target.contains("/") ? target.substring(target.lastIndexOf('/') + 1) : target;
                if (baseName.isEmpty()) baseName = "file";
                File out = new File(dir, System.currentTimeMillis() + "_" + baseName.replaceAll("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]", "_"));
                byte[] bytes = fs.readBytes(target, 30L * 1024 * 1024);
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    fos.write(bytes);
                }
                Uri uri = DcbFileProvider.uriFor(out);
                Intent intent = new Intent(Intent.ACTION_VIEW);
                intent.setDataAndType(uri, mimeOf(baseName));
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                final String[] err = {null};
                if (context instanceof Activity) {
                    Activity activity = (Activity) context;
                    final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                    activity.runOnUiThread(() -> {
                        try {
                            activity.startActivity(intent);
                        } catch (ActivityNotFoundException e) {
                            err[0] = "没有可打开该文件的应用";
                        } catch (Exception e) {
                            err[0] = e.getMessage() == null ? "无法打开文件" : e.getMessage();
                        } finally {
                            latch.countDown();
                        }
                    });
                    try {
                        latch.await(2, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                } else {
                    try {
                        context.startActivity(intent);
                    } catch (ActivityNotFoundException e) {
                        error = "没有可打开该文件的应用";
                    }
                }
                if (error == null && err[0] != null) error = err[0];
            } catch (IOException e) {
                error = e.getMessage() == null ? "读取文件失败" : e.getMessage();
            } catch (Exception e) {
                error = e.getMessage() == null ? "无法打开文件" : e.getMessage();
            }
            final String resultError = error;
            if (context instanceof Activity) {
                ((Activity) context).runOnUiThread(() -> callback.onResult(resultError));
            } else {
                callback.onResult(resultError);
            }
        }, "file-opener").start();
    }
}
