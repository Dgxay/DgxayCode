package com.dgxay.code;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import rikka.shizuku.Shizuku;

/**
 * 原生文件夹选择 / 浏览页：通过 Shizuku（或应用目录直接访问）列出手机目录。
 * 选择结果以绝对路径返回给渲染层，供工作空间使用。
 */
public class DirectoryPickerActivity extends Activity {
    private static final int REQ_PERMISSION = 4301;

    private ShizukuManager fs;
    private DgxayApp app;
    private boolean selectMode;
    private String currentPath;
    private TextView pathView;
    private TextView statusView;
    private Button authButton;
    private Button selectButton;
    private final List<String> rowLabels = new ArrayList<>();
    private final List<ShizukuManager.Entry> rowEntries = new ArrayList<>();
    private ArrayAdapter<String> adapter;
    /** 目录读取放到后台线程，避免在 UI 线程等待 Shizuku UserService 绑定或跨进程列目录造成 ANR。 */
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "dir-picker-io");
        thread.setDaemon(true);
        return thread;
    });
    private volatile int loadSeq = 0;

    private boolean dark;
    private int colorBg, colorSurface, colorText, colorText2, colorLine, colorAccent;

    private final Shizuku.OnRequestPermissionResultListener permissionListener = (requestCode, grantResult) -> {
        if (requestCode == REQ_PERMISSION) {
            runOnUiThread(() -> {
                updateHeader();
                loadDirectory();
            });
        }
    };

    /** UserService 绑定完成/断开时刷新界面，连接成功后自动重试读取。 */
    private boolean lastServiceReady = false;
    private final ShizukuManager.StatusListener statusListener = status -> {
        if (status == null) return;
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed() || pathView == null) return;
            boolean ready = status.optBoolean("serviceReady", false);
            boolean wasReady = lastServiceReady;
            lastServiceReady = ready;
            updateHeader();
            if (ready && !wasReady) loadDirectory();
        });
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        app = (DgxayApp) getApplication();
        fs = app.fs;
        selectMode = getIntent().getBooleanExtra("selectMode", true);
        currentPath = getIntent().getStringExtra("startPath");
        if (currentPath == null || currentPath.isEmpty()) currentPath = "/sdcard";

        dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        colorBg = Color.parseColor(dark ? "#191A1C" : "#FCFCFC");
        colorSurface = Color.parseColor(dark ? "#1F2124" : "#FFFFFF");
        colorText = Color.parseColor(dark ? "#E8E8E4" : "#0D0D0D");
        colorText2 = Color.parseColor(dark ? "#A5A7A4" : "#5D5D5D");
        colorLine = dark ? 0x24FFFFFF : 0x1A000000;
        colorAccent = Color.parseColor("#3566F0");

        Shizuku.addRequestPermissionResultListener(permissionListener);
        fs.addListener(statusListener);
        buildUi();
        updateHeader();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (fs != null && pathView != null) {
            updateHeader();
            loadDirectory();
        }
    }

    @Override
    protected void onDestroy() {
        loadSeq++;
        ioExecutor.shutdownNow();
        if (fs != null) fs.removeListener(statusListener);
        try {
            Shizuku.removeRequestPermissionResultListener(permissionListener);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    private int dp(int value) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics());
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(colorBg);
        root.setPadding(dp(16), dp(14), dp(16), dp(12));
        // Android 15/16（含厂商强制边到边）下系统栏可能覆盖内容，按系统栏 insets 预留安全区，
        // 避免顶部路径和底部「选择当前文件夹」按钮被状态栏/导航栏遮挡。
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top;
            int bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                top = bars.top;
                bottom = bars.bottom;
            } else {
                //noinspection deprecation
                top = insets.getSystemWindowInsetTop();
                //noinspection deprecation
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(dp(16), dp(14) + top, dp(16), dp(12) + bottom);
            return insets;
        });

        // 顶部：上一级 + 当前路径
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        Button up = new Button(this);
        up.setText("上一级");
        up.setAllCaps(false);
        up.setTextSize(14);
        up.setTextColor(colorText);
        up.setBackgroundTintList(ColorStateList.valueOf(colorSurface));
        up.setOnClickListener(v -> goUp());
        top.addView(up, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        pathView = new TextView(this);
        pathView.setTextColor(colorText);
        pathView.setTextSize(14);
        pathView.setSingleLine(true);
        pathView.setEllipsize(android.text.TextUtils.TruncateAt.START);
        LinearLayout.LayoutParams pathLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        pathLp.leftMargin = dp(10);
        top.addView(pathView, pathLp);
        root.addView(top, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 状态 / 授权
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams statusRowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusRowLp.topMargin = dp(8);
        statusRowLp.bottomMargin = dp(8);

        statusView = new TextView(this);
        statusView.setTextColor(colorText2);
        statusView.setTextSize(12);
        statusRow.addView(statusView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        authButton = new Button(this);
        authButton.setAllCaps(false);
        authButton.setTextSize(12);
        authButton.setTextColor(colorText);
        authButton.setBackgroundTintList(ColorStateList.valueOf(colorSurface));
        authButton.setOnClickListener(v -> {
            if ("重试".contentEquals(authButton.getText())) {
                updateHeader();
                loadDirectory();
            } else {
                requestShizuku();
            }
        });
        statusRow.addView(authButton, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(statusRow, statusRowLp);

        // 列表
        ListView list = new ListView(this);
        list.setBackgroundColor(colorBg);
        list.setDivider(null);
        list.setDividerHeight(0);
        adapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, rowLabels) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView view = (TextView) super.getView(position, convertView, parent);
                view.setTextColor(colorText);
                view.setTextSize(15);
                view.setSingleLine(true);
                view.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
                view.setPadding(dp(8), dp(14), dp(8), dp(14));
                ShizukuManager.Entry entry = position < rowEntries.size() ? rowEntries.get(position) : null;
                if (entry != null && entry.dir) view.setTextColor(colorAccent);
                return view;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((AdapterView<?> parent, View view, int position, long id) -> onRowClick(position));
        root.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 底部按钮
        selectButton = new Button(this);
        selectButton.setAllCaps(false);
        selectButton.setTextSize(15);
        selectButton.setTextColor(Color.WHITE);
        selectButton.setBackgroundTintList(ColorStateList.valueOf(colorAccent));
        if (selectMode) {
            selectButton.setText("选择当前文件夹");
            selectButton.setOnClickListener(v -> chooseCurrent());
        } else {
            selectButton.setText("关闭");
            selectButton.setOnClickListener(v -> finish());
        }
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        btnLp.topMargin = dp(8);
        root.addView(selectButton, btnLp);

        setContentView(root);
    }

    private void updateHeader() {
        if (pathView == null) return;
        pathView.setText(currentPath);
        boolean granted = fs.isGranted();
        boolean appPath = fs.isAppPath(currentPath);
        statusView.setText(granted ? "已通过 Shizuku 获得 ADB 权限，可浏览手机存储" : (appPath ? "应用数据目录" : "需要授权 Shizuku 才能浏览手机存储"));
        if (!granted) {
            authButton.setVisibility(View.VISIBLE);
            boolean installed = fs.isInstalled();
            boolean running = fs.isRunning();
            authButton.setText(!installed ? "下载 Shizuku" : (!running ? "打开 Shizuku" : "授权 Shizuku"));
        } else {
            authButton.setVisibility(View.GONE);
        }
    }

    private void requestShizuku() {
        try {
            if (!fs.isInstalled()) {
                FileOpener.openUrl(this, "https://github.com/RikkaApps/Shizuku/releases");
                Toast.makeText(this, "请先安装并启动 Shizuku，再回到这里授权", Toast.LENGTH_LONG).show();
                return;
            }
            if (!fs.isRunning()) {
                Intent launch = getPackageManager().getLaunchIntentForPackage(ShizukuManager.SHIZUKU_PACKAGE);
                if (launch != null) {
                    startActivity(launch);
                    Toast.makeText(this, "请在 Shizuku 中启动服务（无线调试或 ADB），再回到这里授权", Toast.LENGTH_LONG).show();
                } else {
                    FileOpener.openUrl(this, "https://shizuku.rikka.app/guide/setup/");
                }
                return;
            }
            fs.requestPermission();
        } catch (Exception e) {
            Toast.makeText(this, e.getMessage() == null ? "无法请求 Shizuku 授权" : e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void chooseCurrent() {
        if (!fs.isGranted() && !fs.isAppPath(currentPath)) {
            Toast.makeText(this, "请先授权 Shizuku，再选择手机存储目录", Toast.LENGTH_LONG).show();
            requestShizuku();
            return;
        }
        Intent data = new Intent();
        data.putExtra("path", currentPath);
        setResult(RESULT_OK, data);
        finish();
    }

    private void goUp() {
        File file = new File(currentPath);
        String parent = file.getParent();
        if (parent != null && !parent.equals(currentPath)) {
            currentPath = parent;
            updateHeader();
            loadDirectory();
        }
    }

    private void onRowClick(int position) {
        ShizukuManager.Entry entry = position < rowEntries.size() ? rowEntries.get(position) : null;
        if (entry == null) return;
        if (entry.dir) {
            currentPath = currentPath.equals("/") ? "/" + entry.name : currentPath + "/" + entry.name;
            currentPath = Tools.normalizePath(currentPath);
            updateHeader();
            loadDirectory();
            return;
        }
        if (!selectMode) {
            String file = currentPath.equals("/") ? "/" + entry.name : currentPath + "/" + entry.name;
            FileOpener.openPathAsync(this, fs, file, error -> {
                if (error != null) Toast.makeText(this, error, Toast.LENGTH_SHORT).show();
            });
        }
    }

    private void loadDirectory() {
        final String path = currentPath;
        final int seq = ++loadSeq;

        rowLabels.clear();
        rowEntries.clear();
        adapter.notifyDataSetChanged();
        statusView.setText("正在读取目录…");

        ioExecutor.execute(() -> {
            boolean granted = fs.isGranted();
            boolean appPath = fs.isAppPath(path);
            if (!granted && !appPath) {
                final String message = "尚未授权 Shizuku。点击右上角「授权 Shizuku」后即可浏览和选择手机目录。";
                runOnUiThread(() -> applyLoadMessage(seq, message, false, false));
                return;
            }
            int offset = 0;
            int loaded = 0;
            int pageTotal = -1;
            try {
                for (int guard = 0; guard < 1000; guard++) {
                    if (seq != loadSeq) return;
                    final ShizukuManager.EntryPage page = fs.listEntriesPage(path, offset, 500);
                    if (seq != loadSeq) return;
                    pageTotal = page.total;
                    final int currentLoaded = loaded + page.entries.size();
                    final boolean hasMore = page.hasMore;
                    final List<ShizukuManager.Entry> batch = new ArrayList<>(page.entries);
                    final int totalForUi = pageTotal;
                    runOnUiThread(() -> applyLoadPage(seq, batch, currentLoaded, totalForUi, hasMore, granted));
                    loaded = currentLoaded;
                    if (!hasMore) break;
                    if (page.nextOffset <= offset) break;
                    offset = page.nextOffset;
                }
                if (seq == loadSeq && pageTotal == 0) {
                    runOnUiThread(() -> applyLoadMessage(seq, "这个文件夹是空的", granted, false));
                }
            } catch (Exception e) {
                final String message = e.getMessage() == null ? "无法读取目录" : e.getMessage();
                runOnUiThread(() -> applyLoadMessage(seq, message, granted, true));
            }
        });
    }

    private void applyLoadPage(int seq, List<ShizukuManager.Entry> batch, int loaded, int total, boolean hasMore, boolean granted) {
        if (seq != loadSeq || isFinishing() || isDestroyed()) return;
        rowEntries.addAll(batch);
        for (ShizukuManager.Entry entry : batch) {
            if (entry.dir) rowLabels.add(entry.name + "/");
            else rowLabels.add(entry.name + "  (" + formatSize(entry.size) + ")");
        }
        if (total > 0) {
            statusView.setText(hasMore
                    ? "正在读取目录… 已加载 " + loaded + " / " + total + " 项"
                    : "共 " + total + " 项" + (granted ? " · 已通过 Shizuku 访问" : ""));
            authButton.setVisibility(granted ? View.GONE : View.VISIBLE);
        }
        adapter.notifyDataSetChanged();
    }

    private void applyLoadMessage(int seq, String message, boolean granted, boolean retryable) {
        if (seq != loadSeq || isFinishing() || isDestroyed()) return;
        statusView.setText(message);
        if (granted && retryable) {
            authButton.setVisibility(View.VISIBLE);
            authButton.setText("重试");
        }
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0);
    }
}
