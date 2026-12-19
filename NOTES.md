# DgxayCode 项目注意事项

适用版本：**V2.0**\
最后更新：2026-12-19
配套文档：[README-zh.md](./README-zh.md)、[README.md](./README.md)

本文汇总开发、调试、日常使用与打包发布全过程中容易踩坑的地方。开始改代码或分发安装包前，建议先通读第 3、4、10、11 节。

---

## 1. 项目结构与技术约定

- Electron 32 + 原生 HTML / CSS / ES Modules，**没有前端构建步骤**。改完 `src/renderer` 后刷新窗口即可，不需要编译。
- 主进程（`src/main`）使用 CommonJS；渲染层是 ESM；preload 通过 `contextBridge` 暴露白名单 IPC。
- 渲染层不能直接 `require`、不能访问 Node API，也不要在 `index.html` 里写内联脚本（CSP 已禁止）。
- 新增任何 IPC 都必须同时改两处：`src/main/main.js` 注册 handler，`src/preload/preload.js` 暴露方法。只在渲染层调用会直接报 `undefined`。
- 渲染层 ESM 不能用 `node --check src/renderer/js/foo.js` 直接检查，需先复制成 `.mjs` 再检查。
- 关键文件职责：

| 路径 | 职责 |
| --- | --- |
| `src/main/main.js` | 窗口、IPC、系统提示、审查/授权、聊天循环、终端、压缩 |
| `src/main/config.js` | `~/.dcb` 路径、默认配置、原子写入 |
| `src/main/llm.js` | 三种协议的请求、SSE 解析、工具调用转换 |
| `src/main/tools.js` | 工具定义、权限矩阵、文件/命令/联网执行 |
| `src/main/oauth.js` | OAuth PKCE、回环回调、令牌存储与刷新 |
| `src/main/mcp.js` | `mcp.json`、MCP 子进程启停与日志、内置电脑操作 MCP 开关与自动启用 |
| `src/main/computer.js` | 跨平台内置 Computer Use 后端：Windows MCP / macOS 原生协议 / Linux 底层桌面通信 |
| `src/main/sandbox.js` | 沙盒模式后端与策略：Windows WSL、macOS/Linux Fedora Server 虚拟机、沙盒内文件/命令/联网、工作空间同步、/mnt /media、root、提权漏洞脚本、逃逸识别 |
| `src/main/skills.js` | 扫描 `~/.dcb/skills` |
| `src/renderer/js/chat.js` | 对话、斜杠命令、终端卡片、上下文环、思考框 |
| `src/renderer/js/settings.js` | 供应商、OAuth、MCP、快捷键、通用、数据 |
| `src/renderer/js/store.js` | 前端状态、权限元数据、会话持久化 |
| `src/renderer/js/theme.js` | 浅色 / 深色 / 跟随系统，只切 `<html data-theme>` |
| `src/renderer/js/squircle.js` | 连续曲率圆角（超椭圆 path 裁切，原生支持时自动让位） |
| `src/renderer/js/streamfx.js` | 流式增量渲染 + 逐字高斯模糊入场 |
| `src/renderer/js/typography.js` | 正文孤字保护（末尾两个字不拆行） |
| `src/renderer/assets/fonts/` | 内置 Noto Sans / Noto Sans SC 变量字体与 OFL 许可证 |

---

## 2. 环境与启动

- 需要 **Node.js 18+** 与 npm。
- 国内网络建议先设置镜像再安装：

```bash
ELECTRON_MIRROR=https://npmmirror.com/mirrors/electron/ \
ELECTRON_BUILDER_BINARIES_MIRROR=https://npmmirror.com/mirrors/electron-builder-binaries/ \
npm install
```

- **不要直接用 `npx electron .` 启动**：如果终端设置了 `ELECTRON_RUN_AS_NODE=1`，Electron 会以纯 Node 模式运行，报 `app is not defined`。项目提供的 `npm start` / `npm run dev` 会先清掉该变量：

```bash
npm start      # 正常启动
npm run dev    # 启动并打开开发者工具
```

- `npm run dev` 只影响开发环境，不会影响安装包行为。
- 当前**没有单实例锁**。重复启动会出现多个窗口同时读写 `config.json` / `chats.json`，后写入者覆盖先写入者。调试时先确认没有残留进程。
- Windows 使用无边框窗口，标题栏拖拽区由 CSS 的 `-webkit-app-region` 实现；macOS 使用原生边框并保留最小应用菜单（Cmd+Q / 复制粘贴）。改窗口样式时不要破坏 macOS 的 `frame: true` 分支。
- 以下环境变量只用于自动化测试，**不要写进正式启动方式**：

| 变量 | 作用 |
| --- | --- |
| `DCB_HOME` | 覆盖数据目录，测试隔离必备 |
| `DCB_SHOT` | 启动后截图到指定路径并退出 |
| `DCB_SHOT_JS` | 截图前执行任意 JS（仅测试） |
| `DCB_SHOT_DELAY` | 截图前等待毫秒数 |
| `DCB_SHOT_ZOOM` | 截图前设置页面缩放（小屏幕可用更大的逻辑视口预览布局） |
| `DCB_DISABLE_GPU` | 禁用硬件加速，适配无 GPU 环境 |

`DCB_SHOT_JS` 等同于远程执行代码，只能在本机测试使用。

---

## 3. 数据与配置

数据目录：`%USERPROFILE%\.dcb`（Windows）或 `~/.dcb`（macOS / Linux）。

```
.dcb/
├── config.json   # 供应商、模型、审查模型、Agent、模式、快捷键
├── chats.json    # 对话历史、技能、终端输出
├── oauth.json    # OAuth 客户端配置与账户令牌
├── mcp.json      # MCP server 配置
└── skills/       # 技能（SKILL.md 或 name.md）
```

- `config.json`、`chats.json`、`oauth.json`、`mcp.json` 均以 `0600` 原子写入；目录为 `0700`。
- **API Key 在 `config.json` 中是明文**；`chats.json` 中的对话、终端输出、文件内容也是明文。不要把这些文件直接发给别人或上传到公开仓库。
- OAuth 令牌在系统支持时用 Electron `safeStorage` 加密；更换系统账户、重装系统或钥匙串变化后可能无法解密，需要重新连接。
- 配置读取采用“默认值深合并”。旧配置缺字段会自动补默认值；不要假设用户配置一定包含新字段。
- **供应商顺序有意义**：`providers[0]` 是默认供应商，也是未配置审查模型时的回退来源。拖动/删除第一个供应商会改变默认审查模型。
- 旧版本的珊瑚色主题会在读取时自动迁移为蓝色；这是目前唯一的配置迁移逻辑。改版本号不会自动迁移其他字段。
- `ui.theme` 只保存 `system` / `light` / `dark`；实际生效的主题由 `theme.js` 解析后写到 `<html data-theme>`。跟随系统时主进程用 `nativeTheme` 推送变化，不需要刷新窗口。
- 升级/重装不会删除 `~/.dcb`；NSIS 卸载器配置了 `deleteAppDataOnUninstall: false`，需要彻底清理时手动删除该目录。
- 「设置 → 数据与关于 → 重置应用」只重置 `config.json` 与对话记录，**不会删除** `oauth.json`、`mcp.json` 和 `skills/`。OAuth 账户仍保持连接，MCP 配置与技能也仍在；彻底清理需手动删除对应文件。
- 重置不可恢复，操作前先备份 `.dcb`。
- `chats.json` 最多保留 **200 段对话**（写入时 `slice(0, 200)`），超出部分直接丢弃。重要对话需要自行导出或备份。
- 应用运行时手改 `config.json` 可能被下一次保存覆盖；改配置前先退出应用。
- 对话保存有防抖。流式生成中强制结束进程，最后一段内容可能未落盘。
- 测试一律使用临时目录：

```bash
DCB_HOME=/tmp/dcb-test npm start
# Windows: DCB_HOME=D:/tmp/dcb-test npm start
```

不要拿真实的 `~/.dcb` 做测试，尤其不要在里面跑会写文件或删文件的用例。

---

## 4. 权限与自动审查（最容易出错）

### 4.1 权限档位的实际行为

| 模式 | 能力 | 授权流程 |
| --- | --- | --- |
| `none` 无权限 | 仅只读**工作空间内**文件；禁止写、删、联网、终端 | 无 |
| `normal` 普通权限 | 全部能力（工作空间内外文件、终端、联网） | **每一次**工具调用 / 终端命令都弹窗询问 |
| `auto` 自动审查 | 全部能力 | 先由审查模型判断；放行则执行，可疑才弹窗 |
| `sandbox` 沙盒模式 | 只在隔离的 Linux 沙盒（WSL / Fedora Server 虚拟机）内执行文件、命令、联网；不提供宿主机 `computer_*` 与 `install_mcp_server` | 沙盒内普通操作直接执行；`/mnt`、`/media`、提权漏洞脚本、逃逸强制停止；root 单次请求先交自动审查，风险或无法判断再询问用户 |
| `full` 完全权限 | 全部能力，无限制 | 不审查、不询问 |

- 权限**在主进程强制执行**，渲染层只负责展示。不要试图只改前端来“绕过”权限，`tools.js` 会重新校验。
- 普通权限和自动审查都是“拥有全部能力”，区别只在授权方式；不要把它们误写成“普通权限只能改工作空间”。
- 无权限模式读取也受限：`read_file` / `list_directory` 只能访问工作空间内；未选择工作空间时直接拒绝。
- 完全权限切换时会弹风险确认；这是 UI 提示，不是安全边界。

### 4.2 自动审查的可用条件

- 每个供应商可配置 `reviewModelId`；当前供应商未配置时回退到 `providers[0]`。
- 只有当前供应商或默认供应商存在**有效的**审查模型时，权限列表才显示「自动审查」。
- 移除审查模型后，已选中的自动审查会自动回落到普通权限（写回配置）。
- 审查模型调用超时 25 秒；超时、网络失败或返回无法解析时，一律按“可疑”处理，转交用户确认。
- 普通/自动审查的审查模型输出 `{"decision":"allow|review","reason":"..."}`；沙盒 root 审查还可输出 `pause`（访问 /mnt /media）、`exploit`（网络提权漏洞脚本）、`escape`（沙盒逃逸），主进程会分别映射为暂停/停止并删除漏洞文件/停止并询问是否删除虚拟机。审查模型只是建议，**不是安全边界**，可能被提示词注入或判断错误；高风险操作仍应人工确认。

### 4.3 授权范围与边界

- 授权只对**当前这一次**操作有效，没有“本次运行始终允许”的持久授权。
- 用户拒绝后，工具返回错误，系统提示要求模型不要重试；模型仍可能尝试别的路径，需要留意。
- 普通权限下的终端命令同样先弹窗；不存在“终端绕过审查”的入口。
- `install_mcp_server` 在对话模式（非无权限）也可用，但它**只写入配置，不启动进程**。
- `delete_path` 使用 `fs.rm`，**永久删除，不进回收站**，没有撤销。
- 写入保护只拒绝“目标恰好等于根目录 / 用户主目录 / 工作空间根目录”的情况，并不会阻止删除其他重要目录。普通/自动/完全权限下都可能改到工作空间外的文件，操作前先备份。
- 新增工具时必须同步更新：
  1. `DEFINITIONS`（工具 schema）
  2. `PERMISSION_TOOLS`（哪些权限可见）
  3. `execute()` 分支
  4. 系统提示中的能力描述
  5. 审查/授权路径（普通与自动审查都必须经过）

  漏掉第 2 步会导致工具不可用；漏掉第 5 步会形成无授权的执行入口。

### 4.4 沙盒模式（V2.0）

- 入口：工作栏「权限」改为 `#permSelect` 下拉框（`app.js` 的 `openPermissionMenu` + `ui.js` 的 `openMenu`），选项由 `store.js` 的 `availablePermissions()` 提供；权限值写入 `config.ui.permission = 'sandbox'`。`settings.js` 数据页通过 `PERMISSIONS` 自动显示「沙盒模式」。
- 启用门槛：`app.js` 的 `prepareSandboxForPermission()` 先调用 `sandbox:enable`，失败时 `showSandboxPrereqDialog` 弹窗列出缺失项并**不切换**权限；`config:save` 也会在首次切到 `sandbox` 时 `ensureReady()` 兜底。启动时 `verifySandboxOnBoot()` 如发现前置条件不满足会回落普通权限。
- 前置检查（`sandbox.checkPrerequisites()`）：
  - Windows：通过 PowerShell 查询 `Win32_ComputerSystem.HypervisorPresent` / `Win32_Processor.VirtualizationFirmwareEnabled`，并执行 `wsl --status` / `wsl -l -q`；要求虚拟化已开启、WSL 功能已启用。若没有默认 WSL 发行版（或没有任何发行版），不再阻止启用，而是返回 `wsl.needsInstall: true`，由启用流程自动安装最新版 Fedora WSL 并开启自动更新。
  - macOS / Linux：macOS 查 `sysctl kern.hv_support`，Linux 查 `/dev/kvm`；另检查 `qemu-system-*`、`qemu-img`、`ssh` / `ssh-keygen` 与 cloud-init 配置盘工具（`hdiutil` / `xorriso` / `genisoimage` / `mkisofs`）。
- 后端（`src/main/sandbox.js`）：
  - Windows WSL：`probeWsl()` 的选择顺序是 ① 已存在的 `DgxayCode-Sandbox`；② 用户已设置的默认发行版（且确实已安装）；③ 两者都没有时标记 `needsInstall/needsDefault`，由 `installFedoraWsl()` 自动安装最新版 Fedora WSL 并设为默认。`wsl.ok` 在仅缺少发行版时仍为 `true`，`checkPrerequisites()` 的 detail 会说明将自动安装 Fedora。
  - Fedora WSL 自动安装（Windows 无默认 WSL 时）：`resolveLatestFedoraVersion()` 解析 `dl.fedoraproject.org` 最新版本，`resolveFedoraWslImage(version, arch)` 从 `releases/<v>/Container/<x86_64|aarch64>/images/`（兼容旧路径 `WSL/<arch>/images/`）匹配 `Fedora-WSL-Base-*.wsl`（gzip 压缩的 rootfs tar，约 170MB）；下载到 `~/.dcb/sandbox/wsl/images/`，用 Node `zlib` 解压为 tar，再 `wsl.exe --import DgxayCode-Sandbox ~/.dcb/sandbox/wsl/DgxayCode-Sandbox <tar> --version 2` 导入；成功后删除临时归档，失败时保留明确错误。
  - 导入后 `configureFedoraWsl()` 以 root 在该发行版内执行：先检查并安装缺失的 `dnf-automatic`、`tar`、`findutils`、`curl`、`shadow-utils`、`systemd`、`coreutils-single`（`rpm -q` / `command -v` 判断，`dnf` → `dnf5` → `microdnf` 依次回退），再创建 `dgxay` 用户与 `~/dgxay-workspace`，写 `/etc/dnf/automatic.conf`（`download_updates=yes`、`apply_updates=yes`），写 `/etc/wsl.conf`（`[boot] systemd=true`、`[user] default=dgxay`、`[automount] enabled=false`、`[interop] enabled=false`、`appendWindowsPath=false`）；`wsl --terminate` 后启用 `dnf-automatic.timer` 并用 `systemctl is-enabled` 校验，最后仅在 `needsDefault` 时 `wsl --set-default DgxayCode-Sandbox`。若导入成功但自动更新失败，state 保留 `autoUpdate:false`，下次启用会复用已导入发行版重试配置。安装成功后 state 写入 `wsl.fedoraVersion` / `autoUpdate:true` / `depsReady:true` / `source:'fedora'`；旧状态缺少 `depsReady` 时下次启用会重新执行 `configureFedoraWsl()` 补齐缺失工具（Fedora WSL Base 最小 rootfs 缺少 `tar`/`findutils` 曾导致工作空间同步失败、AI 无法执行 ls/pwd 或写文件）。`deleteVm()` 会 `--unregister` 该发行版并清理 `~/.dcb/sandbox/wsl/`。
  - 已选定默认 WSL 发行版（非专用 Fedora）时保持原行为：以默认/首个发行版运行，不修改其 wsl.conf 与更新策略；若默认用户是 root，会在准备阶段创建非 root 的 `dgxay` 用户。沙盒目录 `$HOME/dgxay-workspace`。命令通过 `wsl.exe -d <distro> -u <user> -- bash -lc <script>` 执行，数据通过 stdin 传递，避免进程读取 `/mnt`。默认发行版识别优先解析 `wsl --status` 文本（兼容中英文“默认发行版/默认分发版”），解析不到时用 `wsl -l -v` 的 `*` 行兜底，避免误判为“无默认 WSL”而重复安装 Fedora。
  - 依赖与自检：`ensureWsl()` 在准备目录时检查 `bash ls cat mkdir rm tar find base64 wc tr dirname chown id`，缺少时给出明确错误；`ensureReady()` 在 Windows 上执行 `pwd` + 写入/读回/删除临时文件的自检，失败会直接报“WSL 沙盒自检失败（无法执行命令或写入沙盒工作空间）”。`runCommand` 在缺少 `timeout` 时回退为直接 `bash -c`；`execInSandbox` 的常用操作超时放宽到 60 秒，避免 systemd 冷启动误判失败。
  - macOS / Linux 虚拟机：从 `dl.fedoraproject.org` 动态解析最新 Fedora Server 版本与 Cloud 镜像，下载到 `~/.dcb/sandbox/fedora-vm/disk.qcow2`，`qemu-img resize 20G`；cloud-init `user-data` 创建 `sandbox`（NOPASSWD sudo）与 SSH 公钥，安装 `curl` / `tar` / `dnf-automatic`，写入 `/etc/dnf/automatic.conf` 并启用 `dnf-automatic.timer`；QEMU（macOS `hvf` / Linux `kvm`，无头）端口转发 `127.0.0.1:22222 -> 22`，SSH 执行。AArch64 需要 `edk2-aarch64-code.fd` / `AAVMF_CODE.fd`。
  - 退出应用只停止 QEMU，不删磁盘；`sandbox:delete-vm` 才删除磁盘/配置盘或清理 WSL 沙盒目录（专用发行版存在时才注销）。
- 工具路由：`tools.js` 的 `PERMISSION_TOOLS.sandbox` 只包含 `list_directory`、`read_file`、`write_file`、`create_directory`、`delete_path`、`run_command`、`fetch_url`；`tools.execute()` 对沙盒直接走 `executeSandbox()`，文件/命令/联网全部转发到 `sandbox.js`，绝不落到宿主机。`computer_*` 在沙盒下直接抛 `escape` 事件；`install_mcp_server` 被拒绝；对话模式无工具。`!` 终端在 `main.js` 的 `runSandboxTerminal()` 中也走沙盒。系统提示 `systemPromptFor()` 会注入沙盒强制规则。
- 工作空间同步：聊天开始前 `prepareWorkspace()` 用 `tar` 管道把工作空间复制进沙盒；每次写/删/命令/终端后 `flushWorkspace()` 把沙盒内容 tar 回宿主机并清理宿主端多余文件。`sandboxTree()` 读不到沙盒目录时直接报错取消同步，避免误删宿主工作空间；未成功 prepare 的 workspace 不会被 flush。`runPipe()` 在任一端退出/出错时立即终止另一端、带 300 秒超时并汇总 stderr，同步失败会带可操作提示（检查 tar/基础命令/SSH/工作空间可读性）。所有路径由 `mapPath()` 映射到沙盒工作空间内，拒绝绝对系统路径与越界 `..`。
  - VM 依赖：cloud-init 额外安装 `findutils`；`ensureVmDeps()` 在首次 SSH 就绪后检查 `find/tar/curl`，缺失时用 `sudo -n dnf` 补装并做命令/写入自检，结果记入 `vm.depsReady`，避免旧云镜像缺少 `findutils` 时 `flushWorkspace()` 失败。
- 策略（`sandbox.classifyOperation()`，按顺序先命中先生效；`recordOperation()` 先记录跨步骤上下文）：
  1. `restricted-path`：同时检查命令、`args.path` / `args.cwd` 中的 `/mnt`、`/media`；抛出 `SandboxViolation`，`main.js` 广播 `sandbox:incident` 并中止当前请求（弹窗「任务已暂停」）。
  2. `escape`：容器/虚拟化运行时、`mount`/`nsenter`/`chroot`、内核模块、`/proc/1/root`、`/dev/kvm|mem|sd*`、WSL 共享路径、宿主机 Windows 互操作程序、`10.0.2.2` / `192.168.122.1`、`vsock`/`9p` 等；`computer_*` 也算逃逸。弹窗给出「删除可能导致数据丢失 / 不删除的风险」，按钮「保留」/「删除」，删除调用 `sandbox:delete-vm` 并在成功后把权限切回 `normal`。
  3. `exploit`：漏洞关键词 + 编译/执行，或 `EXPLOIT_SOURCE_RE`（`setuid(0)`、`execve("/bin/sh")` 等）出现在写入/命令中，或追踪到网络下载的漏洞文件后再编译/执行。`purgeExploitFiles()` 删除沙盒与宿主工作空间内被追踪/命名的漏洞文件，incident 的 `deleted` 列表随弹窗展示；跨步骤依赖 `ctx.sandboxTracker`（每次 `chat:send` 新建）。
  4. `root`：`sudo` / `doas` / `pkexec` / `su -c` / `runuser` 等单次 root 请求，交 `main.js` 的 `requestSandboxRootApproval()`：调用 `reviewOperation({ sandbox: true })`（系统提示 `REVIEW_SYSTEM_SANDBOX`），`allow` 直接执行；`review`/未配置审查模型/审查失败 → `askUserApproval` 弹窗（`permission: 'sandbox'`）；审查返回 `pause`/`exploit`/`escape` 直接抛对应 incident。批准后 Windows 以 `wsl.exe -u root` 单次执行、虚拟机用 `sudo -n`，**不进入 root shell**；执行前会剥离命令开头的 `sudo` 及选项。
  5. `switch`：`su`、`sudo -i/-s/-iu`、`sudo su`、`sudo bash|sh|zsh`、`sudo -u root bash` 等切换 root 身份/启动 root shell 的命令始终拒绝（普通错误，不执行）。
- 事件与 UI：主进程广播 `sandbox:incident`（`app.js` 的 `handleSandboxIncident()` 弹窗，逃逸弹窗含两种风险说明与删除/保留选择）、`sandbox:event`（`handleSandboxEvent()` 更新下拉框「准备沙盒中 xx%」进度）；`preload.js` 暴露 `sandboxStatus` / `sandboxEnable` / `sandboxDeleteVm` / `onSandboxEvent` / `onSandboxIncident`。root 用户确认复用 `permission:request`，`app.js` 的 `handlePermissionRequest()` 针对 `permission === 'sandbox'` 显示专门说明。
- 状态文件：`~/.dcb/sandbox/state.json`（WSL 发行版/用户/工作目录；虚拟机版本/arch/镜像 URL/端口/pid）。`~/.dcb/sandbox/fedora-vm/` 存 `disk.qcow2`、`seed.iso`、`qemu.log`；SSH 密钥 `~/.dcb/sandbox/id_ed25519`。
- 测试专用：`DCB_SANDBOX_SIMULATE=1` 使用 `~/.dcb/sandbox-sim/workspace` 与本机 `bash` 模拟沙盒（`DCB_SANDBOX_SIM_PREREQ=virt|wsl` 可模拟前置失败，`wsl-empty` / `wsl-nodefault` 可模拟“没有默认 WSL 发行版”（后者带一个未设为默认的 Ubuntu），触发模拟 Fedora WSL 安装与进度事件；`DCB_FEDORA_VERSION` 可固定版本，`DCB_SANDBOX_VM_PORT/MEMORY/CPUS` 可覆盖虚拟机参数）。**模拟模式没有任何隔离**，仅用于逻辑回归；不要当成安全特性或写进正式说明。
- 已知边界：策略识别是启发式 + 审查模型，不能替代真正的虚拟化安全边界；WSL 发行版本体共享内核，禁止 `/mnt`、`/media` 与 root 切换依赖工具调用层拦截而非内核强制（自动安装的 Fedora WSL 另外关闭了 automount/interop）；非专用默认 WSL 发行版若缺少 `tar`/`findutils`，应用不会擅自改动用户发行版，会报缺少命令的错误；Windows 默认发行版场景删除虚拟机只会清理沙盒工作空间而非注销用户发行版；Fedora 下载未做 GPG/校验和验证（仅 HTTPS）；自动安装 Fedora WSL 需要网络（镜像约 170MB）、足够的磁盘空间（解压与 ext4.vhdx）、支持 `--import --version 2` 与 `systemd` 的现代 WSL；用户已有默认 WSL 发行版时不会强制替换为 Fedora；Linux `/dev/kvm` 与 macOS 虚拟机依赖真实平台环境，Windows 上只能验证 WSL 检测/模拟安装/应拦截逻辑；本项目不含 Android 版本。

---

## 5. 模型与协议

| 协议 | 端点 | 鉴权 |
| --- | --- | --- |
| `openai` | `{base}/v1/chat/completions` | `Authorization: Bearer` |
| `anthropic` | `{base}/v1/messages` | `x-api-key` + `anthropic-version` |
| `responses` | `{base}/v1/responses` | `Authorization: Bearer` |

- `provider.protocol` 决定协议，模型继承供应商协议；缺省按 `openai` 处理。
- Base URL 可以只填域名、带 `/v1`，或直接填完整端点。已经带版本前缀的地址（如 Google 的 `/v1beta/openai`）不会再重复拼 `/v1`。
- Google 的 OpenAI 兼容地址是 `https://generativelanguage.googleapis.com/v1beta/openai`，不是 `https://generativelanguage.googleapis.com/v1`。
- Anthropic 使用 OAuth 时只发 `Authorization: Bearer` + `anthropic-beta: oauth-2025-04-20`，**不再发 `x-api-key`**；用 API Key 时才发 `x-api-key`。
- Responses 请求不发送 `temperature`（推理模型通常不接受）；`max_output_tokens` 仍会发送。
- 三种协议的工具调用会互相转换：`tool_calls` ↔ `tool_use` / `tool_result` ↔ `function_call` / `function_call_output`。改协议层后至少回归这三种工具链。
- 模型列表接口不是所有网关都支持；拉取失败时允许手动填写模型 ID，不要把它当阻断错误。
- 切换协议后原有模型 ID 可能不再存在，需要重新填写或重新拉取。
- 模型的 `contextWindow` 只影响上下文圆环的**估算**，不会改变服务端真实上限。留空时 ChatCompletions 按 128k、Anthropic / Responses 按 200k 估算。
- 模型可单独配置 `maxTokens`（最大输出）；留空或为 0 时回落到「通用 → 最大回复长度」。上下文长度与最大输出都在「编辑供应商 → 模型列表」里按模型填写，切换模型即生效。
- 上下文环按字符启发式估算（中文约 1 字符 1 token），不是真实计费 token；以响应里的 `usage` 为准。
- 对话模式最多 8 轮工具循环；工作模式最多 24 轮，并最多自动续跑 2 次。达到上限会停止，长任务需要拆分成多次对话。
- **每次请求只发送最近 24 条消息**（`slice(-24)`）。更早的内容会被静默丢弃，长对话应先 `/压缩` 或另起会话。
- 部分平台限制订阅令牌用于第三方推理（OpenAI / Anthropic / xAI 均可能返回 401/403）。遇到时在供应商里切回 API Key，不要反复重试。

---

## 6. OAuth 账户连接

| 平台 | 回调方式 | 注意事项 |
| --- | --- | --- |
| OpenAI | 固定回环 `localhost:1455/auth/callback` | 端口被 Codex CLI 或其他实例占用时授权会失败 |
| Anthropic | 手动粘贴授权码，格式 `code#state` | 授权页显示的是 `code#state`，不要只复制前半段；流程 5 分钟过期 |
| xAI | 随机回环端口 | 需要 SuperGrok / X Premium+ |
| Google | 随机回环端口 | 必须自建「桌面应用」OAuth 客户端，启用 Generative Language API，回调地址必须精确匹配 |

- OAuth 只负责拿到凭据；“用不用它推理”由供应商的 `authMode` 决定。连接账户后还要在供应商编辑里选择「OAuth 账户」。
- 每个平台同时只保留一个连接；重新授权会覆盖旧令牌。
- 令牌过期会自动刷新；刷新失败会标记为已过期，需要重新连接。
- `~/.dcb/oauth.json` 含访问令牌与刷新令牌，**绝对不要提交到 Git、发截图或贴日志**。
- 授权在系统浏览器完成；应用不会内嵌登录页，也不会把密码发给模型。
- 自动化测试可设置 `DCB_OAUTH_NO_BROWSER=1` 跳过打开浏览器，仅用于本机回环测试。
- 修改授权端点 / 令牌端点后必须确认是 `http(s)://`；OAuth state 会校验，回调 state 不匹配会被拒绝。
- Google 未启用 API 时通常表现为 403/404，不是授权失败；先检查 Cloud Console。

---

## 7. 工作模式与文件操作

- 工作模式的工具只在**已选择工作空间**时启用；未选择时系统提示会要求 AI 不要调用文件工具。
- 工作模式系统提示包含「任务执行纪律」：先拆步骤、立即调用工具、完成前不得停止、不得只输出计划、失败要换方案、结束前验证。
- 主进程有续跑保护：空回复、长度截断、或出现“接下来我会 / 下一步将”等承诺时，自动追加“继续执行”，最多两次。该判断是启发式的，可能多跑一轮；可随时点停止。
- AI 生成的文件默认写入工作空间，但普通/自动/完全权限下也能写工作空间外路径（需授权或不需授权）。不要误以为“工作空间=沙箱”。
- 文件工具上限：
  - 单次读取最多 120,000 字符，超出截断；
  - 命令 / 网页输出最多 24,000 字符，超出截断；
  - 工具内命令超时 180 秒，输出缓冲 8 MB；
  - `!` 终端命令超时 5 分钟，累计输出超过 300,000 字符截断。
- 没有内置的版本控制、回收站或撤销。让 AI 批量改文件前，先用 Git 提交或复制备份。
- 删除是永久删除；不要对包含重要资料的目录使用自动/完全权限。
- 任务被拒绝授权或工具报错后不会自动回滚已完成的步骤，可能留下半成品，需要人工检查。
- 工作模式连续执行会消耗较多 token；长任务开始前可先 `/压缩`，或拆成多个明确的小任务。

---

## 8. 输入框与快捷功能

### 8.1 斜杠命令

- 输入 `/` 打开命令菜单；`↑` `↓` 选择，`Enter` 执行，`Esc` 关闭。
- `/压缩`：
  - 调用当前模型总结对话，然后用一条摘要**替换全部历史**；
  - 有损操作，细节会丢失，且不可撤销；
  - 只压缩当前会话；需要已配置模型；流式生成或压缩进行中不能再次触发；
  - 摘要提示要求保留目标、决定、文件路径、待办，但模型仍可能漏掉内容。
- `/技能`：列出 `~/.dcb/skills` 下的技能。
- `/技能 <名称> [提示词]`：在**本次对话**启用技能，技能内容会注入系统提示；切换对话不会继承，需要重新启用。
- 技能可以是含 `SKILL.md` 的文件夹，或单个 `name.md`；支持 `name` / `description` frontmatter。
- 单个技能内容最多注入 40,000 字符，超出会截断。
- 点输入框上方的技能标签可移除。

### 8.2 终端命令

- 以 `!` 开头的输入不会发给模型，而是作为终端命令执行，例如 `!git status`。
- 同一时间只允许一个终端命令；执行期间发送按钮不可用，需先在终端卡片点「停止」。
- 命令通过 `shell: true` 执行：Windows 是 cmd（每条命令前 `chcp 65001`），macOS / Linux 是系统 shell。**不要照搬 bash 语法到 Windows**。
- 没有 PTY，不支持 `vim`、`top`、`ssh` 交互、需要密码输入或全屏 TUI 的命令；请使用非交互参数（`-y`、`--no-pager`、`CI=1`）。
- 工作目录优先工作空间，未选择时为用户主目录；命令里引用的相对路径以此为准。
- 输出会去除 ANSI 转义序列后显示，并进入 AI 上下文；大量输出会截断。
- 终端权限与工具一致：无权限拒绝，普通每次询问，自动审查先判断，完全直接执行。
- 停止按钮只终止当前命令进程树，不会回滚命令已产生的副作用。

### 8.3 上下文圆环与发送

- 圆环是估算值，不是实时计费；点击可查看已用/上限、剩余、消息数、模型与技能。
- 上下文接近上限时优先 `/压缩`，或新建对话；仅靠圆环不会自动截断历史。
- 发送按钮在输入为空、终端执行中、压缩中会禁用；流式生成时变为停止按钮。
- 回车发送受「发送方式」设置影响；输入法组合期间不会误发送。
- 发送按钮左侧的「优化提示词」只在输入框有内容时可用，点击后调用**配置列表里的第一个模型**（`providers[0].models[0]`，第一个供应商没有模型时顺延）改写当前输入。改写结果直接覆盖输入框；请求期间用户又改了输入会放弃覆盖并提示。终端命令（`!`）与斜杠命令不会被优化。

### 8.4 Agent（仅工作模式）

- Agent 是可复用的角色说明，支持多选；启用的职责会拼进系统提示的「本对话启用的 Agent」段，位置在技能之后、自定义指令之前。
- 选择与创建入口在工作栏的「Agent → 选择」；内置 Agent 不可删除，自建 Agent 写入 `config.json` 的 `agents`，可删除。
- Agent 选择随对话保存在 `chats.json`；对话模式即使保留选择也不会注入，切回工作模式后重新生效。
- 单个对话最多注入 6 个 Agent，按选择顺序；增加 Agent 会显著增加系统提示长度，长任务前先用 `/压缩` 腾出空间。

---

## 9. MCP

- 配置保存在 `~/.dcb/mcp.json`，结构：`servers`（外部进程配置：`name`、`command`、`args`、`env`、`cwd`、`enabled`）与 `builtins`（内置电脑操作 MCP 的按平台开关，如 `{ "windows": { "enabled": true, "updatedAt": "..." } }`）。
- 设置 → MCP 支持手动新增、启动、停止、查看日志、删除外部 server；最多保留 400 行日志。
- 外部 MCP 不会随应用启动自动运行；每次启动应用后需要手动点「启动」。退出应用会尝试停止所有 MCP 子进程：Windows 使用 `taskkill /T /F`，其他平台先 `SIGTERM`，3 秒后 `SIGKILL`。
- 让 AI 安装外部 MCP 时，`install_mcp_server` 只写配置并提示你去设置页启动；它不会伪造“已启动”。

### 9.1 内置电脑操作 MCP

- 实现位于 `src/main/computer.js`，不启动子进程，按 `process.platform` 选择后端：
  - `win32`：`builtin:windows-mcp`，显示名 **Windows MCP**；PowerShell + Win32 `SendInput` / `System.Drawing`（截屏、鼠标、键盘、窗口、剪贴板、打开应用、桌面信息）。
  - `darwin`：`builtin:macos-computer-use`，显示名 **macOS Computer Use**；JXA 调用 Quartz `CGEvent` / Accessibility（System Events）、`screencapture`、`pbpaste/pbcopy`、`open`。
  - `linux`：`builtin:linux-computer-use`，显示名 **Linux Desktop MCP**；X11 XTEST（`xdotool` / `wmctrl`）与 Wayland（`ydotool` / `wtype` / `grim` / `wl-copy` / `wtype` / `xdg-open`）等底层命令；缺少依赖时返回明确安装提示。
- 模型可见工具名：`computer_info`、`computer_screenshot`、`computer_mouse`、`computer_keyboard`、`computer_windows`、`computer_clipboard`、`computer_open_app`。`computer_screenshot` 默认保存到工作空间，否则 `~/.dcb/screenshots`。
- 开关：设置 → MCP 的内置卡片是真实 `checkbox`；`preload.mcpSetEnabled(id, enabled)` → `mcp:set-enabled` → `mcp.setBuiltinEnabled(id, enabled)`，写入 `mcp.json.builtins[platformKey]` 并发出 `mcp:event` status；内置 MCP 不能被删除，`mcp:start/stop` 对内置项等价于开关。
- 自动启用：`chat:send` 取最后一条用户消息调用 `mcp.ensureBuiltinForRequest(text)`；当未勾选且匹配电脑操作意图（MCP 名称、电脑/桌面操作、截屏、鼠标、键盘、窗口、剪贴板、打开应用等，正则在 `mcp.js` 的 `COMPUTER_USE_PATTERNS`）时，自动写入 `builtins.<平台>.enabled = true` 并通过 `mcp:event` 通知界面，System prompt 会说明本次已自动启用。
- 工具暴露：`tools.toolsFor(permission, { computerEnabled })` 仅在权限非 `none` 且对应内置 MCP 已启用时追加 `computer_*` 定义；对话模式（无工作空间）也会暴露 `computer_*` 与 `install_mcp_server`，工作模式与文件/终端工具并列。`tools.execute()` 对 `computer_*` 先做权限矩阵检查、`computerEnabled` 防御、普通/自动审查授权，再转 `computer.execute()`。
- 平台权限提示：macOS 首次需要用户在系统设置授予辅助功能与屏幕录制；Linux 需按 X11/Wayland 安装对应工具；Windows 以当前用户桌面会话执行，UAC 提权窗口受系统完整性级别限制。
- 当前版本**外部 MCP 仍只管理进程，未把外部 MCP 工具暴露给模型**；内置电脑操作 MCP 已接入模型工具调用。
- `spawn` 使用 `shell: true`，`command` 和 `args` 会交给系统 shell 解析；只运行可信来源的 MCP 配置。
- `env` 以明文保存在 `mcp.json`；不要把长期密钥写进不信任的配置。
- macOS 从 Finder 启动的 GUI 应用 PATH 往往不含 `npx` / `uvx` / Homebrew 路径；MCP 起不来时先改用绝对路径（如 `/opt/homebrew/bin/npx`）。
- `npx` 首次运行会联网下载包，启动慢或失败先看日志；离线环境需提前安装。
- 工作目录留空时使用 `~/.dcb`，相对路径资源可能找不到，建议显式填写。
- MCP 日志可能包含令牌或本地路径，截图/反馈前先脱敏。

---

## 10. 界面与代码约定

- 视觉基线：**ChatGPT 网页版（未登录页）的实测令牌**，单一蓝色强调色 `#3566F0`；不要引入紫色、渐变或多种高饱和强调色。尺寸也照抄参考稿：侧边栏 260px、顶栏 61px、消息列 768px、输入框圆角 28px、用户气泡 22px。
- **层级靠底色对比**：浅色画布 `#FCFCFC` + `--surface` 浮层；深色不使用纯黑，基础画布 `#191a1c`，依次用 `--surface` `#1f2124`、`--surface-2` `#1d1e21`、`--surface-muted` `#232428`、`--surface-hover` `#282a2e` 的 1%～3% 微对比色阶分层。历史对话/设置区是一块独立的圆角主面板（`.main`，底色 `--surface`，四周留 8px 画布间距），这是唯一的外层可见框；设置分组、消息内的代码/工具/终端/日志/思考块都直接铺在面板上，不再套第二层底色框。交互控件默认与面板同底色，悬停/聚焦用 `--hover` 或 `--active` 提亮；只有菜单、弹窗、输入框等必要浮层保留边界。
- **主题**：默认深色，可在设置里切换为浅色 / 跟随系统；token 定义在 `:root` 与 `:root[data-theme='dark']` 两套里。深色菜单、弹窗等浮层统一用 `--surface`（`#1f2124`），不要用白色浮层；禁止把深色画布改回 `#000000`。新增颜色必须走 token，不要写死十六进制，否则深色模式会露出亮色斑块。
- **连续曲率圆角**：`squircle.js` 用超椭圆 path 裁切 `.composer`、`.bubble`、`.card`、`.menu`、`.modal` 等大圆角容器。被裁切元素的 `box-shadow` 会一起被裁掉，浮层阴影要放到父级 `filter: drop-shadow()`（`.menu-layer`、`.toast-layer`、`.modal-shell`、`.ob-wrap`）。可聚焦控件不做裁切，保留原生 outline。
- **字体**：所有可见文字（含代码块、路径、计时、键盘提示）统一使用内置 `Noto Sans`；`--font-ui` 与 `--font-mono` 都映射到 `'Noto Sans'`，数字用 `tabular-nums` 对齐。界面 14px、正文（`.md`）16px/26px、输入框 17px。
- 字体资源位于 `src/renderer/assets/fonts/`：`NotoSans-Variable.ttf`（拉丁）与 `NotoSansSC-Variable.ttf`（中文）以 `unicode-range` 分区声明，`font-weight: 100 900`、`font-display: block`，附 `OFL-*.txt` 许可证。全部本地加载，不依赖系统安装或网络；不要改成 Google Fonts 等远程字体（CSP 也会拦截）。
- CSP 为 `default-src 'self'`，禁止内联脚本与远程脚本；新增资源必须是本地文件。注意：CSP 的 `style-src` 允许内联样式，`squircle.js` 依赖这一点写 `clip-path`。
- **壳层结构**：`.titlebar`（36px 拖拽条）→ `.workspace`（`padding: 0 8px 8px 0; gap: 8px`，左侧 `.sidebar` + 右侧 `.main` 圆角主面板）→ `.chat-view`（绝对定位的 `.topbar` + `.messages` + `.composer-zone`）。顶栏、输入区、设置页背景都跟随主面板 `--surface`，不要再写成画布 `--bg`；`.messages` 用 `padding-top: 61px` 给浮层顶栏让位；空状态给 `.chat-view` 加 `.is-empty`，靠 `justify-content: center` 把「标题 + 输入框 + 建议胶囊」整体居中。
- **设置入口与原地切换**：设置按钮 `#btnSettings` 固定在侧栏左下角 `.side-foot` 底部。点击后 `.main` 内隐藏 `#chatView`、显示 `#settingsView`（同一区域原地切换，不弹窗、不加第二列设置侧栏）；`#settingsView` 自身是滚动容器，顶部为返回按钮、标题、说明和横向 `#setNav`，下方为 `#setBody`。`closeSettings()` 恢复对话并清除按钮 `.active` / `aria-pressed`；`chat-changed` 会关闭设置。
- **模式切换**：左上角 `#btnMode`（Chat / Work 下拉）是唯一入口；输入框工具条里的 `#modeHintBtn` 复用同一个菜单，只是锚点不同。菜单项带 `desc` 时由 `openMenu` 渲染成两行，不要再写第二套下拉。
- 参考稿里没有对应功能的入口（图像、购物、插件、套餐、帮助、深度研究、登录）已删除，不要加回来。
- 没有前端构建，也没有热更新；改完 HTML/CSS/JS 需要重新加载窗口（开发时可用开发者工具刷新）。
- HTML 的 `id` 与渲染层强耦合；重命名 `#input`、`#sendBtn`、`#permSelect`、`#setBody` 等会导致功能静默失效，改结构后全局搜索引用。
- 新增按钮/菜单优先复用现有 `btn`、`menu`、`modal` 组件类，避免出现第二套视觉语言。弹窗结构是 `.modal-shell`（持有投影与宽度）包 `.modal`（被裁切的本体），改弹窗时两者都要顾到。
- 工作栏权限模式是下拉框 `#permSelect`（`chat.js` 的 `refreshPermissionSelect()` 更新文案/忙碌态，`.is-sandbox` 显示绿点），不要改回按钮组；新增权限档位需同时更新 `store.js` 的 `PERMISSIONS`/`availablePermissions()`、`app.js` 的 `setPermission()` 与 `main.js` 的系统提示/权限校验。
- Markdown 渲染使用本地实现；不要直接把未转义的用户内容插入 `innerHTML`，新增渲染逻辑时保持转义。
- 流式输出走 `streamfx.js`：按 Markdown 顶层块做增量更新，只给新增字符包 `.fx-ch`。不要改回“每帧重建整段 innerHTML”，那样每个字都会重复触发模糊动画，整段文字会一直发抖。
- 思考框用 `.reasoning-fold` 的 `grid-template-rows: 0fr → 1fr` 展开，不要用 JS 量高度；计时数字用 `.rs-time`（Noto Sans + tabular-nums）。
- 正文孤字保护由 `typography.js` 完成：把末尾两个字包进 `.nw`（`white-space: nowrap`）。它假设元素内部是文本，不要在 `.nw` 里塞块级元素。
- 窗口拖拽区与按钮区要区分 `-webkit-app-region: drag / no-drag`，否则按钮点不动或窗口拖不动。

### 10.1 图标与品牌标记

- **来源唯一**：所有图标由 `scripts/make_icons.py` 从 `build/icon-master.png`（256×256、纯黑方形底 + 白色几何字标）派生。原始素材留在 `build/icon-source.ico`，母版缺失时脚本取其最大 PNG 帧补齐并把导出时的半透明边压成实色。换标只替换这两者之一后重跑脚本，不要手改产物。
- **界面用法**：引导页用 `assets/logo-mark.png`（`.logo`，24×24 占位），关于卡片用 `assets/logo-wordmark.png`（高 32px、宽度自适应）。标题栏不再放品牌标记——左上角是 Chat / Work 下拉按钮。两者都是脚本从母版抠出的「透明底 + 纯黑字标」，`[data-theme='dark']` 下由 `.logo { filter: invert(1) }` 统一反相；不要为深色单独切图，也不要用 `filter` 之外的染色方案。
- **系统图标**：`build/icon.{png,ico,icns}` 与 `assets/icon.png` 是黑底白字标的整块图，边缘按 `TILE_RADIUS`（默认 0.18）做圆角遮罩抗锯齿；改 0 即回到源文件的直角方块。母版自带深色底，不再需要旧版的浅色底板（`OS_PLATE` 已移除）。
- **尺寸阶梯**：16–256 直接取 `build/icon-source.ico` 里的原生帧（作者已按小尺寸调过笔画），512/1024 由 256 帧放大后做对比增强重建，避免灰边发糊。新增或替换源 ICO 时保持这套尺寸梯队，缺帧会退回放大路径。
- **可访问性**：三处品牌标记都是装饰性图片，保持 `alt=""` 与 `aria-hidden="true"`，产品名由相邻文本承担，避免读屏重复朗读；功能图标（`icons.js`）继续使用 24×24、`currentColor`、1.7 描边，品牌替换不改动它们的语义与标签。
- **布局约束**：`.logo` 在引导页固定 24×24；关于卡片只约束高度（32px），宽度随字标比例自适应，避免撑破卡片。`.brand-word` 的字号与字重由左上角按钮统一控制，换文案不要改字号。

---

## 11. 打包与发布

### 11.1 版本号要改全

版本号不是单一来源，至少检查以下位置（可直接全局搜索 `V2.0` / `DgxayCode/2.0.0`）：

- `package.json` → `version`
- `package-lock.json` → 根 `version` 与 `packages[""].version`
- `src/renderer/index.html` → 侧栏 `#sideVersion`
- `src/renderer/js/app.js` → `sideVer.textContent`
- `src/renderer/js/settings.js` → 数据页版本行
- `src/main/llm.js`、`src/main/oauth.js`、`src/main/tools.js` → `User-Agent`
- `README.md`、`README-zh.md` → 标题与版本章节
- `scripts/make-deb.py` → 文档字符串中的示例文件名（实际文件名从 `package.json` 读取）

改完执行 `npm run dist` 前先确认 `package.json` 版本，否则产物文件名与界面显示会不一致。

### 11.2 构建命令

```bash
npm run dist         # Windows x64 NSIS 安装包
npm run dist:mac     # macOS arm64 DMG（必须在 macOS 上运行）
npm run dist:linux   # Debian / Ubuntu deb（建议在 Linux 上运行）
```

产物在 `dist/`，不要提交到 Git。

### 11.3 Windows

- 产物：`dist/DgxayCode-<version>-Setup.exe`，NSIS，可选安装目录，创建桌面/开始菜单快捷方式。
- **未做代码签名**，SmartScreen 会提示“未知发布者”；需要用户点“更多信息 → 仍要运行”。正式分发建议购买代码签名证书。
- 安装包不包含 `README`、`LICENSE` 等根目录文件（`build.files` 只打包 `src` 与 `package.json`）；如需随包分发，要显式加入 `files`。
- 卸载不会删除 `~/.dcb`。

### 11.4 macOS

- electron-builder **拒绝在非 macOS 上构建 macOS 产物**，DMG 还依赖 `hdiutil`。Windows 上只能生成便携 zip。
- 当前 Windows 构建流程：
  1. `@electron/packager` 生成 arm64 `.app`；
  2. `scripts/make-mac-zip.py` 补图标、改 `Info.plist`、加入 `Install-DgxayCode.command`；
  3. 输出 `DgxayCode-<version>-arm64-mac.zip`。
- 便携包**不是 DMG**，只支持 Apple Silicon（arm64），未签名/未公证。
- 首次打开若提示“已损坏”或“无法验证开发者”，右键打开，或执行：

```bash
xattr -cr /Applications/DgxayCode.app
```

- 安装脚本会在本机做 ad-hoc 签名；没有 Apple Developer ID，无法彻底避免 Gatekeeper 提示。
- 正式 DMG 需在 macOS 上运行 `npm run dist:mac`。
- electron-packager 可能提示找不到 `build/icon.icns`（因为工作目录不是项目根）；`make-mac-zip.py` 会把图标写入 `Contents/Resources` 并设置 `CFBundleIconFile`，打包后应确认 zip 内含 `icon.icns`。

### 11.5 Linux

- Windows 上没有 `fpm`，`electron-builder --linux deb` 会失败；改用：

```bash
npx electron-builder --linux dir --x64
python scripts/make-deb.py
```

- 产物：`dist/DgxayCode-<version>-amd64.deb`，仅验证 Debian / Ubuntu x64。
- `scripts/make-deb.py` 会保留 `chrome-sandbox` 的 setuid 权限；丢失会导致 Chromium 沙箱启动失败。
- 安装：`sudo apt install ./DgxayCode-<version>-amd64.deb`；依赖缺失时 `sudo apt -f install`。
- 不要用 `dpkg -i` 跳过依赖解析，除非明确知道缺什么。

### 11.6 图标与打包清理

- 图标由 `scripts/make_icons.py` 从 `build/icon-master.png` 生成 `build/icon.png`、`icon.ico`、`icon.icns` 与 `src/renderer/assets/` 下的 `icon.png`、`icon.ico`、`logo-mark.png`、`logo-wordmark.png`。母版缺失时脚本会自动从 `build/icon-source.ico` 的最大 PNG 帧提取；换标后必须重跑，否则安装包仍是旧图标。
- ICO 固定 7 帧（16/24/32/48/64/128/256），ICNS 覆盖 16～1024；小尺寸直接复用源 ICO 的原生帧，大尺寸由 256 帧放大重建，规则见 §10.1。
- 在非 Windows 主机上校验 ICO 时，不要直接用系统图片查看器判断 16px 效果，它可能隐藏真实像素；用脚本导出单帧再放大看。
- 打包前建议 `npm ci` 并确认 `dist/`、`.test/`、`.tmp-*` 已清理，避免把测试文件带进 asar。

---

## 12. 测试与调试

- 所有 UI/权限测试使用 `DCB_HOME` 指向临时目录，结束后删除；不要污染真实 `~/.dcb`。
- 模型调用优先用本地 mock server 验证流式、工具调用、错误码；真实 API 只做最后确认，避免费用与密钥泄露。
- 权限改动至少覆盖矩阵：`none` 写/删/联网/终端全部拒绝；`normal` 每次询问且拒绝后不执行；`auto` 放行与转人工两条路径；`full` 直接执行；`sandbox` 走 `DCB_SANDBOX_SIMULATE=1` 验证工具只落到模拟沙盒、`/mnt` `/media` 暂停、root 审查放行/转人工/拒绝、漏洞脚本停止并删文件、逃逸弹窗与删除环境、前置失败阻止启用。
- 协议改动至少覆盖三种协议的文本流、工具调用、工具结果回传、非流式请求。
- OAuth 改动至少覆盖：回环回调、手动授权码、state 不匹配、令牌刷新、断开连接。
- 打包后必须实际启动一次安装版，确认资源路径、图标、版本号与开发环境一致；只测 `npm start` 不够。
- 截图测试结束会退出应用；如果端口被占用或进程残留，先清理再重跑。
- 渲染层语法检查：

```bash
for f in src/renderer/js/*.js; do
  cp "$f" "/tmp/$(basename "$f" .js).mjs"
  node --check "/tmp/$(basename "$f" .js).mjs" || echo "FAIL $f"
done
```

- 主进程 / preload / 脚本可直接 `node --check`。
- 测试用 mock 服务不要监听 `0.0.0.0`，只绑定 `127.0.0.1`。

---

## 13. 已知限制

- 外部 MCP 仅支持进程管理，**尚未把外部 MCP 工具接入模型调用**；内置电脑操作 MCP（Windows MCP / macOS Computer Use / Linux Desktop MCP）已接入模型工具调用，但依赖各平台系统权限或底层桌面工具。
- 终端没有 PTY，不支持交互式命令。
- 上下文用量是估算值；历史只发送最近 24 条消息。
- `/压缩` 有损且不可撤销。
- 没有单实例锁、自动更新、崩溃恢复、对话导出；对话最多保存 200 段。
- 主题只有浅色 / 深色两套，没有更多分区主题；深色下阴影对比更弱，浮层主要靠底色分层。
- Windows / macOS 产物未签名；macOS 仅 arm64 便携包（非 DMG）。
- Linux 仅提供 x64 `.deb`，未提供 rpm / AppImage。
- 配置与对话明文存储；OAuth 令牌在支持时加密。
- 审查模型是 LLM，判断可能出错，不能替代人工审查。
- OAuth 订阅令牌能否用于推理取决于平台策略，可能被拒绝。
- 沙盒模式依赖 Windows 虚拟化 + WSL 发行版或 macOS/Linux 虚拟化 + QEMU/SSH/cloud-init 工具；Fedora 镜像下载、首次 cloud-init 启动与自动更新需要网络与时间。策略检查为启发式 + 审查模型，不是内核级隔离；项目不包含 Android 版本。

---

## 14. 发布前安全检查清单

- [ ] `~/.dcb` 未被打包进产物，仓库中没有 `config.json` / `oauth.json` / `mcp.json`
- [ ] 截图、日志、README 中没有真实 API Key、OAuth 令牌、本地隐私路径
- [ ] 版本号在 `package.json`、界面、README、产物文件名中一致
- [ ] 各权限档位（含沙盒模式）的人工测试全部通过，拒绝路径确实不执行
- [ ] 沙盒模式真机前台条件检查、root 审查、/mnt /media 暂停、漏洞文件删除、逃逸删除弹窗均已验证（未验证平台需在发布说明注明）
- [ ] 自动审查未配置时不会显示该模式，且会回落到普通权限
- [ ] 三种协议至少各跑通一次工具调用
- [ ] `npm start` 与打包版都能启动，无 CSP/资源 404
- [ ] Windows SmartScreen、macOS Gatekeeper 的提示已在发布说明中告知用户
- [ ] 卸载/重置行为与数据保留策略已说明（重置不会清除 OAuth / MCP / 技能）
- [ ] 已提醒用户：完全权限等同于允许 AI 执行任意本机代码

---

## 15. 常见问题速查

| 现象 | 优先排查 |
| --- | --- |
| 启动报 `app is not defined` | 终端有 `ELECTRON_RUN_AS_NODE`，改用 `npm start` |
| 每次启动都进欢迎页 | `~/.dcb` 不存在/不可写，或 `DCB_HOME` 指错 |
| 模型 401 / 403 | API Key 是否有效；OAuth 是否过期；平台是否限制订阅令牌 |
| Anthropic 请求失败 | Base URL 是否多写/少写 `/v1`；OAuth 是否误发 `x-api-key` |
| Google 404 | Base URL 必须是 `.../v1beta/openai`，且已启用 Generative Language API |
| 权限列表没有“自动审查” | 当前/默认供应商未配置有效的 `reviewModelId` |
| 普通权限没有弹窗 | 是否误改前端；授权逻辑在主进程，检查 `requestOperationApproval` |
| 终端命令无输出/卡住 | 是否交互式命令；Windows 是否用了 bash 语法；是否超过 5 分钟 |
| MCP 启动失败 | 命令是否在 PATH；macOS 改用绝对路径；查看 MCP 日志 |
| MCP 启动了但 AI 不会用 | 当前版本未把 MCP 工具暴露给模型，属于已知限制 |
| macOS 提示应用已损坏 | `xattr -cr /Applications/DgxayCode.app`，或右键打开 |
| deb 安装缺依赖 | `sudo apt install ./xxx.deb` 或 `sudo apt -f install` |
| 打包后界面是旧样式 | 改完未重新打包；安装包不会热更新源码 |

---

如新增功能涉及权限、协议、OAuth 或打包流程，请同步更新本文对应章节，避免文档与实现脱节。
