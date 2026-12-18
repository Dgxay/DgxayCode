# DgxayCode for Android V1.8.1

DgxayCode 的 Android 版本，基于同仓库 Desktop 版（Electron + 原生 HTML/CSS/ES Modules）V1.8.1 实现。Android 版在保留 Desktop 版视觉语言、布局结构与全部功能的前提下，针对手机屏幕、触控操作和移动端交互习惯做了适配，并通过 **Shizuku（ADB 权限）** 完成手机文件与终端操作。

> 本目录是 `D:\DgxayCode` Git 仓库的 worktree，分支为 `androidapp`；代码不依赖 Desktop 版的 Node/Electron 运行时，渲染层资源从 Desktop 复制并做移动端覆盖。

---

## 1. 技术架构

```
┌──────────────────────────────────────────────────────────────┐
│ WebView（https://appassets.androidplatform.net/renderer/）   │
│  Desktop 版渲染层（index.html/styles.css/js/*、内置字体）      │
│  + mobile.css / mobile.js（抽屉、安全区、触控、返回键、Shizuku）│
│  + bridge.js（window.dcb，对应 Desktop preload.js API）       │
└───────────────────────────┬──────────────────────────────────┘
                            │ @JavascriptInterface AndroidBridge.invoke
┌───────────────────────────▼──────────────────────────────────┐
│ Java 原生层（com.dgxay.code）                                 │
│  Bridge           方法分发、Promise 回调、事件推送             │
│  ChatEngine       系统提示、聊天循环、自动审查、审批、压缩/优化 │
│  LlmClient        三协议 SSE/非流式、工具调用、模型列表         │
│  Tools            8 个工具定义、权限矩阵、文件/命令/联网执行     │
│  OAuthManager     PKCE、本机回环回调、手动授权码、令牌刷新       │
│  McpManager       MCP 配置与子进程管理                          │
│  Skills           skills 目录扫描（SKILL.md / name.md）        │
│  DcbStore         应用私有目录 .dcb 配置/对话/MCP/OAuth 持久化   │
│  FileOpener / DirectoryPickerActivity / DcbFileProvider       │
└───────────────────────────┬──────────────────────────────────┘
                            │ Shizuku bindUserService + AIDL
┌───────────────────────────▼──────────────────────────────────┐
│ ShellUserService（Shizuku UserService，shell/ADB UID 进程）    │
│  文件读写（分块）、目录列表、stat、mkdir、删除、              │
│  同步命令 execJson、流式命令 startStream/pollStream/abort      │
└──────────────────────────────────────────────────────────────┘
```

- 渲染层不需要重新实现：`app/src/main/assets/renderer/` 直接复用 Desktop 版 `src/renderer/`，仅新增 `bridge.js`、`mobile.css`、`mobile.js` 并做了少量 Android 文案/路径本地化。
- 渲染层通过自定义 `WebViewClient.shouldInterceptRequest` 从 assets 提供 `https://appassets.androidplatform.net/renderer/...`，保证 ES Modules、CSP 和字体加载与桌面版一致。
- `preload.js` 中的 IPC 在 Android 上由 `bridge.js` + `Bridge.java` 等价实现，方法名和事件通道一一对应。
- 所有模型/审查/模型列表/OAuth/MCP 网络请求在原生 Java 层执行，不受 WebView CSP 限制。

---

## 2. 目录结构

```
D:/DgxayCodeForAndroid
├── settings.gradle / build.gradle / gradle.properties
├── gradlew / gradlew.bat / gradle/wrapper/        # Gradle 8.7 Wrapper
├── local.properties                               # 本机 SDK 路径（已 gitignore）
├── LICENSE                                        # GPL-3.0-only
├── dist/DgxayCode-Android-1.8.1-debug.apk         # 已构建的 debug APK
└── app
    ├── build.gradle                               # AGP 8.5.2；minSdk 26 / targetSdk 34
    └── src/main
        ├── AndroidManifest.xml
        ├── aidl/com/dgxay/code/IDcbShell.aidl     # UserService AIDL 接口
        ├── java/com/dgxay/code/
        │   ├── DgxayApp.java                      # Application：初始化 store/fs/mcp/oauth/skills
        │   ├── MainActivity.java                  # WebView 容器、资源拦截、系统栏、返回键、选择器回调
        │   ├── Bridge.java                        # JS <-> 原生桥（对应 preload.js/IPC）
        │   ├── DcbStore.java                      # 默认配置、深合并、原子写入、chats/mcp/oauth 存储
        │   ├── ShizukuManager.java                # Shizuku 状态/授权/UserService 绑定/文件与命令封装
        │   ├── ShellUserService.java              # 运行在 shell UID 的文件与命令服务
        │   ├── ChatEngine.java                    # 聊天主循环、审查、审批、终端、压缩、提示词优化
        │   ├── ApprovalManager.java               # 权限确认挂起/响应（180s 超时）
        │   ├── LlmClient.java                     # openai / anthropic / responses 三协议 + SSE
        │   ├── Tools.java                         # 8 个工具 schema、权限矩阵、执行
        │   ├── OAuthManager.java                  # 4 家 OAuth PKCE、回环 ServerSocket、Keystore 加密
        │   ├── McpManager.java                    # MCP 配置与进程启停/日志
        │   ├── Skills.java                        # 技能扫描
        │   ├── DirectoryPickerActivity.java       # 原生文件夹选择/浏览（Shizuku 或应用目录）
        │   ├── FileOpener.java                    # 通过 Shizuku 读文件并交给系统查看器
        │   └── DcbFileProvider.java               # 仅暴露 cache/share 的只读 ContentProvider
        ├── assets/renderer/                       # 复用的 Desktop 渲染层 + Android 适配
        │   ├── index.html / styles.css / js/* / assets/*
        │   ├── bridge.js                          # window.dcb 实现
        │   ├── mobile.css                         # 移动端布局/触控覆盖
        │   └── mobile.js                          # 抽屉/返回/键盘/Shizuku UI/技能导入
        └── res/                                   # 图标、主题（浅色/深色 values-night）
```

---

## 3. 构建

环境要求：**JDK 17**、**Android SDK Platform 34**、**Build-Tools 34.0.0**、Gradle 8.7（或 Android Studio）。

```bash
# 方式一：命令行使用 Gradle Wrapper（首次会下载 Gradle 8.7）
./gradlew assembleDebug
./gradlew assembleRelease

# 方式二：本机已有 Gradle 8.7
gradle assembleDebug
gradle assembleRelease

# 产物
app/build/outputs/apk/debug/app-debug.apk
app/build/outputs/apk/release/app-release.apk   # 使用 signing/ 下证书签名，可直接安装
```

- 本机 `local.properties` 当前指向临时工具链 `D:\android-toolchain\sdk`；在其他机器上请改为自己的 Android SDK 路径，或使用 Android Studio 打开本目录。
- 已在 `D:/DgxayCodeForAndroid` 下用 JDK 17 + Android SDK 34 + Gradle 8.7 实际执行 `assembleDebug` 与 `assembleRelease` 成功，APK 均约 13 MB。
- Release 签名：`app/build.gradle` 会读取 `signing/keystore.properties`（字段 `storeFile/storePassword/keyAlias/keyPassword`），证书为本地生成的 `signing/dgxaycode-release.jks`（RSA 2048，别名 `dgxaycode`，有效期 10000 天，APK 采用 v2 签名方案）；`signing/` 已加入 `.gitignore`，**请妥善备份该 jks 与密码，后续升级必须使用同一证书**，正式对外分发建议替换为你自己的正式证书。缺少 `signing/keystore.properties` 时 release 产物为未签名包。
- Debug 装包：`adb install -r dist/DgxayCode-Android-1.8.1-debug.apk`；Release 装包：`adb install -r dist/DgxayCode-Android-1.8.1-release.apk`（与 debug 签名不同，从 debug 切换需先卸载 debug 版；卸载会清除应用私有 `.dcb` 数据）。

---

## 4. Shizuku 使用流程（手机文件 / 终端）

1. 自行下载并安装 **Shizuku**（应用内提供 GitHub Releases 下载入口）。
2. 打开 Shizuku，按官方引导通过无线调试或 ADB 启动服务。
3. 回到 DgxayCode：首次启动会显示「Shizuku 文件权限」引导卡片，点击「授权 Shizuku」，在系统弹窗中允许一次即可（也可从「设置 → 数据与关于 → Shizuku 权限」或 Work 栏的「授权 Shizuku」进入）。
4. 授权完成后再无需任何额外确认：应用自动绑定 Shizuku UserService，所有文件浏览、读写、删除、目录选择、终端命令都通过 shell(ADB) UID 直接执行，不弹 SAF / 存储权限对话框，也不会反复请求 Shizuku 授权。授权状态被记住，重启应用无需重新授权。
5. 「稍后（仅对话）」可跳过授权仅使用对话模式；需要时再从设置或 Work 栏授权即可。

实现要点：
- `ShizukuManager` 只请求一次权限，双通道执行：
  1. **UserService 通道**：`Shizuku.bindUserService` 启动 `ShellUserService`（`daemon(false)`、进程后缀 `shell`），通过 AIDL 调用，延迟最低；
  2. **直连通道（兜底/主力）**：当 UserService 未绑定、被系统回收，或 Android 15/16 定制系统（HyperOS / MagicOS / XOS 等）上 Shizuku `app_process` 拉起 UserService 失败/卡住时，直接通过 `Shizuku.getBinder()` → `IShizukuService.newProcess` 以 shell(ADB) 身份执行文件与终端操作，**完全不依赖 UserService 握手**，也不再出现“Shizuku 正在运行且已授权却提示服务超时”。
- `DgxayApp.onCreate()` 通过进程名判断只在主进程初始化；Shizuku 在 UserService 的 `app_process` 进程中创建 Application 时直接跳过，避免因无沙箱/无 UI 环境或厂商 ROM 限制导致 UserService 启动崩溃。
- 目录浏览：UserService 可用时走 AIDL 分页（每页 ≤1000 条，无 4000 条截断）；不可用时走直连 `sh` 一次性遍历（含隐藏文件、NUL 分隔、支持特殊字符文件名），Java 侧排序分页并缓存，避免大目录重复遍历；目录选择页后台加载并显示已加载数量，失败可点「重试」。
- 文件读写分块（256KB/次）通过 binder 传输，单文件支持 Desktop 版同样的 2MB 读取上限；写文件按块 `truncateBefore/truncateAfter` 保证覆盖语义；直连通道用 `cat` 原始字节流读写。
- 终端通过 `startStream/pollStream/abortStream` 持续读取 stdout/stderr，支持 5 分钟超时与停止；UserService 不可用时自动改用直连 `IRemoteProcess` 流式读取。
- Shizuku 授权是**系统级一次性 ADB 权限**；Desktop 版自带的四档 AI 操作权限（无权限 / 普通 / 自动审查 / 完全权限）仍原样保留。若希望 AI 操作也完全不询问，可在 Work 栏将权限切到「完全权限」（会保留风险确认弹窗，与 Desktop 一致）。

**Android 15/16 与厂商系统提示**：Shizuku 13.6.0 在部分 Android 16 定制系统上存在已知的 UserService 兼容问题（`LoadedApk.makeApplicationInner` NPE、跨进程握手被拦等），应用已通过直连通道绕过；如 `bindUserService` 失败不影响文件浏览与终端。若直连也失败，请确认 Shizuku 服务处于运行状态并在 Shizuku 中已授权本应用，然后点目录页「重试」或重启 Shizuku 服务。目录选择页已按系统栏 insets 预留安全区，适配 Android 15/16 边到边显示。

---

## 5. 功能对照（Desktop → Android）

| Desktop 功能 | Android 实现 | 状态 |
| --- | --- | --- |
| 三种协议（OpenAI ChatCompletions / Anthropic Messages / OpenAI Responses），流式/非流式、reasoning、工具调用 | `LlmClient` 逐协议实现 SSE 解析、工具调用转换、usage 汇总 | ✅ |
| 模型列表拉取 `models:fetch`（含 OAuth 令牌、20s 超时） | `ChatEngine.fetchModels` + `LlmClient.listModels` | ✅ |
| Chat / Work 双模式、Agent（规划者/工程师/审查者/文档写手 + 新建）、自定义系统提示词、技能注入 | `ChatEngine.systemPromptFor` + 渲染层原有菜单/工作栏 | ✅ |
| 任务连续性：最多 24 步工具循环、未完成自动续跑 2 次 | `ChatEngine.chatSend` | ✅ |
| 四档权限 none/normal/auto/full；普通权限逐次审批；自动审查模型（每供应商可配，回退默认供应商，25s 超时，失败按可疑） | `ChatEngine.requestOperationApproval` / `reviewOperation` + `ApprovalManager` + 原审批弹窗 | ✅ |
| 8 个工具：`list_directory` `read_file` `write_file` `create_directory` `delete_path` `run_command` `install_mcp_server` `fetch_url` | `Tools` + `ShizukuManager`/`ShellUserService`；文件类工具使用 Shizuku，联网/安装 MCP 使用原生 HTTP/配置 | ✅ |
| 终端 `!命令`：流式 stdout/stderr、退出码、停止、审查/授权卡片 | `ChatEngine.terminalRun/terminalAbort` + `ShellUserService` 流式命令 | ✅ |
| 斜杠命令 `/压缩` `/技能` `/技能 <name> [prompt]` | `ChatEngine.compressContext` + `Skills` + 渲染层 | ✅ |
| 上下文圆环与 token 拆分详情、用量估算 | 渲染层原有逻辑 + `usage` 回传 | ✅ |
| 提示词优化（主模型） | `ChatEngine.optimizePrompt` | ✅ |
| 数据目录 `config.json` / `chats.json` / `mcp.json` / `oauth.json` / `skills/` | `DcbStore` → 应用私有目录 `/data/user/0/com.dgxay.code/files/.dcb`；对话上限 200 段、原子写入、配置损坏备份 | ✅ |
| OAuth 账户连接：OpenAI（回环 1455）、Anthropic（手动授权码）、xAI/Google（回环随机端口），PKCE、令牌刷新、账户信息 | `OAuthManager`（本机 `ServerSocket` 回环 + 系统浏览器 + 手动码）；令牌 Android Keystore AES-GCM 加密 | ✅ |
| MCP：设置 → MCP 新增/启动/停止/删除/实时日志；`install_mcp_server` 工具 | `McpManager`（ProcessBuilder 启停、日志推送 `mcp:event`、400 行日志缓存） | ✅（受设备可执行程序限制，见 §7） |
| Skills：`~/.dcb/skills` 扫描（文件夹 `SKILL.md` 或 `name.md`、frontmatter） | `Skills`；Android 额外提供「设置 → 数据与关于 → 技能 → 导入技能文件」从手机选择 `.md` 导入 | ✅＋导入 |
| 设置 6 个页签：供应商与模型 / 账户连接 / 快捷键 / MCP / 通用 / 数据与关于 | 渲染层 `settings.js` 原样复用；数据页显示真实应用私有路径 | ✅ |
| 模型/供应商编辑、删除、默认与审查模型、认证方式（API Key / OAuth）、拉取模型 | 渲染层表单 + `saveConfig` 深合并 | ✅ |
| 主题（浅色/深色/跟随系统）、深色非纯黑令牌、内置 Noto Sans / Noto Sans SC、流式模糊入场、思考框、连续曲率圆角 | 渲染层 CSS/JS + `mobile.css`；系统状态栏/导航栏随主题同步 | ✅ |
| 首次引导（协议选择/预设/模型列表/保存） | 渲染层 `onboarding.js` + 移动端样式 + Shizuku 权限卡片 | ✅ |
| 工作空间选择/最近工作空间/打开工作空间/文件卡片打开与定位 | `DirectoryPickerActivity`（Shizuku 列目录、返回绝对路径）；`openPath`/`showItem` 走系统查看器或目录浏览 | ✅ |
| 打开数据目录、清空对话、重置应用 | `openConfigFolder` → 原生目录浏览；重置逻辑与 Desktop 一致（不删 oauth/mcp/skills） | ✅ |
| 键盘快捷键、全局快捷键、录制 | 设置页保留并可查看/录制（硬件键盘可用）；`shortcut:status` 返回未注册；移动端 Enter 改为换行、按钮发送 | ✅（移动端调整） |

---

## 6. 移动端适配说明

- **布局**：保留 Desktop 的 260px 侧栏、61px 顶栏、768px 消息列、28px 输入框圆角与全部设计 token；手机宽度（≤760px）下侧栏变为可滑出的抽屉（遮罩 + 左缘右滑打开、左滑/点遮罩关闭），主面板全宽无圆角，消息列 100%，弹窗/菜单改为底部浮层并全宽适配。
- **触控**：按钮/输入/列表项最小触控高度 36–44px；对话删除按钮常显；侧栏、菜单、斜杠菜单、设置页签均支持触控滚动；弹窗按钮在底部易于拇指点击。
- **输入**：`textarea` 字号固定 16px 防止 WebView 自动缩放；手机端 Enter 仅换行，发送由右侧发送按钮触发；外接键盘选择「Ctrl + Enter 发送」仍生效；输入框聚焦时通过 `visualViewport` 同步 `--app-height`，软键盘不遮挡输入区。
- **系统返回键**：依次关闭抽屉 → 菜单/弹窗 → 设置 → 斜杠菜单；无覆盖层时退出应用。
- **安全区与系统栏**：`viewport-fit=cover` + `env(safe-area-inset-*)` 处理刘海/手势条；状态栏、导航栏颜色随浅色/深色主题切换（Android 原生同步）。
- **设置页**：页签横向滚动并自动滚动到当前项；供应商模型列表行在手机上重排为 2 列卡片式；OAuth 卡片单列；Shizuku 权限卡片与技能导入卡片置于「数据与关于」顶部。
- **工作栏**：Agent / 工作空间 / 权限分组自适应换行；Shizuku 未授权时显示「授权 Shizuku」快捷入口，授权后自动隐藏，不再打扰。

---

## 7. 已知限制与 Android 差异

- **MCP 进程**：与 Desktop 一致只做配置、启停、日志管理且暂未把 MCP 工具接入模型调用；Android 设备通常没有 `npx`/`node`，只能启停设备上确实存在且当前进程可执行/可访问的命令，启动失败会在 MCP 卡片显示错误与日志。
- **终端**：通过 Shizuku shell（`/system/bin/sh`，无 PTY）执行，不支持交互式命令；仅具备 ADB shell 权限（非 root 时无法访问其他应用私有数据与 `/data` 受限目录）；单条命令 5 分钟超时，输出 30 万字符截断。
- **OAuth**：授权在系统浏览器完成，回环回调依赖本机 `localhost/127.0.0.1` 端口；Google 仍需自建「桌面应用」OAuth 客户端并启用 Generative Language API；订阅令牌是否可用于推理由平台策略决定。
- **通知/后台**：没有前台服务与通知；应用退到后台时进行中的模型流式请求依赖系统保活，回到前台可继续查看已生成内容；未做开机自启、自动更新、崩溃恢复。
- **签名**：`dist/` 中为 debug APK；正式分发需配置 release 签名。`usesCleartextTraffic=true` 以兼容自建 HTTP 网关/Ollama，正式发布可按需收紧为 HTTPS。
- **文件打开**：`openPath` 通过缓存副本 + `FileProvider` 交给系统查看器，超大文件（>30MB）会提示无法打开；工作空间内文件仍可由终端/工具处理。
- **技能**：从手机导入的 `.md` 保存到应用私有 `skills/` 目录；Desktop 版原本手工放置的文件夹形式 `SKILL.md` 同样支持扫描。
- **数据备份**：`android:allowBackup="false"`；卸载会清除应用私有 `.dcb` 数据（Desktop 的 NSIS 卸载默认保留 `~/.dcb`，这点不同）。配置与对话为明文（应用私有目录），OAuth 令牌使用 Android Keystore AES-GCM 加密；API Key 仍明文存于 `config.json`。
- **未做真机自动化**：本机无 Android 设备/模拟器，验证方式为 Gradle 编译、APK 检查、全部 JS 语法检查，以及 390×844 移动视口下的 Chromium 预览截图回归（引导页、Shizuku 引导、主界面、Work 栏、抽屉、各设置页、供应商编辑弹窗、权限弹窗、Agent 选择器、斜杠菜单等）；Shizuku/真机路径需安装到设备后按 §4 实测。

---

## 8. 与 Desktop 仓库的关系

- 两个目录同属 `D:/DgxayCode/.git` 仓库：`D:/DgxayCode` 为 `main`（Desktop Electron 版），`D:/DgxayCodeForAndroid` 为 `androidapp` 分支 worktree（本 Android 工程）。
- 渲染层文件来自 Desktop `src/renderer` 的复制，并做了 Android 文案/路径调整；协议实现、系统提示、工具 schema、权限矩阵、审查提示词从 `src/main/*.js` 逐项移植。
- 不要删除或移动 `D:/DgxayCode/.git`；清理本 worktree 请用 `git worktree remove D:/DgxayCodeForAndroid`（会删除目录，先确认改动已提交/备份）。
