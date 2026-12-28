# DgxayCode v2.1.0
一个简洁、明快的多模型 AI 桌面工作台，基于 Electron 构建。支持三种主流模型协议，在对话模式与工作模式之间切换，并让 AI 在分级权限与自动审查的保护下直接处理本地文件与终端命令。

## v2.1.0 使用指南

- **代码上下文** 在工作模式中询问“谁调用了这个函数”或“改这个模块会影响哪些文件”。`code_graph` 在独立线程解析 JS、TS、JSX、TSX，返回文件、行号、导入和调用关系。完全权限下，消息中出现源码文件名时自动附上简图。动态调用或未解析目标以 `?` 标记。每次扫描最多 600 个文件、8 MB，跳过隐藏目录和常见产物目录。
- **本地记忆** 工作区的观察记录位于 `~/.dcb/memory/<工作区散列>.md`。每次工作请求附上最近任务和至多六条操作索引，Agent 可通过 `recall_memory` 分页展开。无权限模式不注入记忆。记录包含任务短摘要、文件名、操作和命令类别、退出码，命令参数与完整输出不写入记忆。命令变更检测限工作区前 300 个目录和 3000 个非隐藏文件，直接文件操作单独记录。清理记忆可删除对应的 Markdown 文件。
- **自定义规则** 新建 `~/.dcb.system_prompt.md`，Windows 对应 `%USERPROFILE%\.dcb.system_prompt.md`。使用 UTF-8，前 32 KiB 随每次对话请求读取并与设置中的提示词合并。规则、记忆索引和按需查询结果会发给所选模型，请避免写入密钥。
- **断点恢复** 启动后自动回到最近会话。工具结束时保存进度，文字生成期间每五秒保存一次。中断任务会保留记录，由用户发送“继续”后接着做，避免重复执行外部操作。
- **自动验证** Agent 修改工作区后，按项目选择 typecheck、lint、测试、编译或语法检查。命令走现有权限流程，失败信息返回模型，连续三次检查失败会暂停。需本机或沙盒已安装相应工具。完全权限可能运行项目自带脚本，仅用于可信项目。

### Windows ESP32 可选组件

安装时在目录页后勾选 ESP32 支持。安装程序从 [Espressif](https://github.com/espressif/esptool/releases/tag/v5.7.0) 下载 Windows x64 独立版 esptool，验证 SHA-256 后放入安装目录的 `esp32` 子目录。该组件用于烧录，ESP-IDF 编译环境、板卡驱动需另备。

在「设置 → ESP32」刷新当前串口及历史记录，点「识别并设为目标」会复位并读取芯片。工作模式自动附上型号、端口和匿名设备标识。给出工作区内的 `.bin` 路径及构建产物指定的十六进制地址，可用 `flash_esp32` 一次写入多个段。请核对固件和分区表，写入会覆盖设备数据。

| 专用烧录工具 | 行为 |
| --- | --- |
| 无权限 | 禁用 |
| 普通权限 | 每次显示设备、地址、路径和摘要，请用户确认 |
| 完全权限、自动审查、沙盒 | 直接写入所选实体设备，不再次询问 |

沙盒只通过专用烧录接口接触所选开发板。普通终端命令仍走原有权限流程。

## 核心功能

- **三种接口协议**：OpenAI ChatCompletions、Anthropic Messages、OpenAI Responses。
- **普通权限与自动审查分离**：普通权限每次操作都询问你；自动审查先由审查模型判断，可疑操作再转交你确认。只有配置了审查模型时，权限列表才显示「自动审查」。
- **沙盒模式**：工作栏权限下拉框新增「沙盒模式」。启用前检查虚拟化与 WSL；Windows 通过 WSL 运行，macOS / Linux 自动创建并启动最新版 Fedora Server 虚拟机并启用自动更新。文件和命令在隔离的 Linux 环境中执行，专用烧录接口可写入真实设备，详见下方「沙盒模式」。
- **上下文圆环**：模型选择器左侧的浅灰圆环随上下文占用增长填充深灰；点击可查看 token 用量详情。
- **斜杠命令**：`/压缩` 保留重要上下文并压缩历史；`/技能` 查看已安装 skills，`/技能 名称` 在本次对话中启用。
- **终端命令**：输入 `!` 开头的命令，对话中生成终端卡片，实时回显 stdout / stderr 与退出码。
- **MCP 管理**：设置 → MCP 可新增、启动、停止、查看日志；AI 也可通过 `install_mcp_server` 工具安装配置。
- **内置电脑操作 MCP**：Windows 内置 **Windows MCP**（PowerShell / Win32 SendInput / System.Drawing）；macOS 通过原生 Quartz CGEvent、Accessibility 与 `screencapture` 实现 **Computer Use**；Linux 通过 X11 XTEST（xdotool）与 Wayland 工具（ydotool/wtype/grim/wl-copy）等底层通信操作桌面。在 设置 → MCP 勾选即启用并供模型调用；未勾选但用户在消息中明确要求使用该 MCP 的功能时，会自动启用并持久化。
- **每个供应商独立审查模型**：未配置时自动回退到第一个（默认）供应商的审查模型。
- **OAuth 账户连接**：设置 → 账户连接，支持 OpenAI、Anthropic、xAI 与 Google 账户（PKCE，可选手动授权码）。
- **界面与动效**：ChatGPT 网页版式（260px 侧边栏、61px 顶栏、768px 消息列与 28px 圆角输入框），左上角 Chat / Work 下拉切换模式；全部可见文字使用随应用内置的 Noto Sans 字体；设置入口固定在左下角，点击后在对话区域原地切换为设置选项；浅色 / 深色 / 跟随系统三档主题，深色模式不使用纯黑底色，而是通过 1%～3% 的微对比色阶拉开层级；模型输出逐字从高斯模糊中浮现，思考框用自适应网格撑开。
- **本地优先**：配置、对话、OAuth 令牌、MCP 与技能都在本机 `~/.dcb`。

## 协议支持

| 协议 | 请求地址 | 鉴权 | 适用场景 |
| --- | --- | --- | --- |
| `openai` | `POST {base}/v1/chat/completions` | `Authorization: Bearer` | OpenAI、DeepSeek、Moonshot、Qwen、Ollama 及兼容网关 |
| `anthropic` | `POST {base}/v1/messages` | `x-api-key` + `anthropic-version` | Claude 官方与 Anthropic 兼容网关 |
| `responses` | `POST {base}/v1/responses` | `Authorization: Bearer` | OpenAI Responses API，支持函数调用 |

Base URL 可只填域名（`https://api.anthropic.com`）、带版本前缀（`https://api.openai.com/v1`）或完整端点。工具调用会按协议转换为 `tool_calls` / `tool_use` / `function_call`，三种协议下工作模式行为一致。

## 分级权限（V2.0）

| 能力 | 无权限 | 普通权限 | 自动审查 | 完全权限 |
| --- | --- | --- | --- | --- |
| 读取工作空间文件 | ✅ | ✅ | ✅ | ✅ |
| 写入 / 删除文件 | ❌ | ✅（每次询问） | ✅（先审查） | ✅ |
| 访问工作空间外文件 | ❌ | ✅（每次询问） | ✅（先审查） | ✅ |
| 执行终端命令 | ❌ | ✅（每次询问） | ✅（先审查） | ✅ |
| 联网工具 | ❌ | ✅（每次询问） | ✅（先审查） | ✅ |
| 授权流程 | — | 每次都询问用户 | 审查模型放行，可疑时询问用户 | 无 |

**普通权限**拥有全部能力，但每次工具调用与 `!` 终端命令都会弹出授权窗口，由你选择「允许一次」或「拒绝」。

**自动审查**同样拥有全部能力，但先由审查模型判断：

1. 审查模型接收操作、参数、工作空间与命令，返回 `allow` 或 `review`；
2. `allow`：直接执行，界面显示「自动审查」标记；
3. `review`：弹窗展示操作详情与审查理由，由你选择「允许一次」或「拒绝」。

在 **设置 → 供应商 → 编辑** 中配置「自动审查模型」。只有至少一个供应商配置了审查模型时，权限列表才显示「自动审查」；若当前供应商未配置，则使用列表第一个（默认）供应商的审查模型。

### 沙盒模式

工作栏的权限模式已改为下拉框，并新增「沙盒模式」。启用前会检查前置条件，不满足时不会切换权限：

- **Windows**：必须已开启硬件虚拟化且 WSL 已启用。若用户没有选择默认 WSL 发行版或尚未安装任何发行版，应用会自动从 Fedora 官方源下载并导入最新版 Fedora WSL 镜像（`DgxayCode-Sandbox`），将其设为默认 WSL 发行版，并在其中安装 `tar`、`findutils`、`curl`、`shadow-utils`、`systemd`、`dnf-automatic` 等沙盒必需工具、开启 `dnf-automatic.timer` 自动更新（缺什么补什么，旧版本自动安装的环境会在下次启用时补齐依赖）；随后在 WSL 中以非 root 用户在沙盒工作目录中操作，并在启用时自检命令执行与写入。
- **macOS / Linux**：需要已开启虚拟化（Hypervisor.framework / `/dev/kvm`）并安装 QEMU；应用自动获取最新版 Fedora Server Cloud 镜像，创建并启动 cloud-init 虚拟机，创建 `sandbox` 用户并启用 `dnf-automatic.timer` 自动更新。

启用后，AI 的文件、命令、联网工具以及 `!` 终端命令都只在沙盒内执行；宿主机工作空间会在开始前同步进沙盒，改动再同步回工作空间。强制规则：

- 禁止访问 `/mnt` 与 `/media`（包括命令、重定向、符号链接、脚本等间接方式）；触发后强制暂停当前任务并弹窗告知。
- 禁止切换 root 身份（`su`、`sudo -i`、`sudo -s`、`sudo su` 等）。涉及 root 权限的单次命令请求交已配置的自动审查模型判断：无风险自动放行，有风险或未配置审查模型时转交用户确认。
- 禁止编译或执行来自网络的提权至 root 的漏洞脚本；触发后强制停止任务、弹窗提示并删除相关漏洞文件。
- 禁止逃逸沙盒（宿主机程序 / 网络 / 共享目录、容器与虚拟化运行时、内核设备等）；触发后强制停止任务、弹窗告知，并让你选择是否删除该虚拟机/沙盒环境，同时说明删除可能导致数据丢失、不删除可能存在的风险。
- 沙盒内不提供宿主机电脑操作 MCP 与 `install_mcp_server`，`computer_*` 调用会被拒绝。
- 自动安装的 Fedora WSL 发行版会写入 `/etc/wsl.conf`：关闭自动挂载（`/mnt`）与 Windows 互操作，启用 systemd 以运行 `dnf-automatic.timer`；用户已有的默认 WSL 发行版不会被改动。
- 沙盒环境与虚拟机磁盘保存在 `~/.dcb/sandbox/`。`DCB_SANDBOX_SIMULATE=1` 仅用于开发测试时以本机目录模拟，不是真实隔离。

## OAuth 账户

**设置 → 账户连接** 支持四个平台：

| 平台 | 回调方式 | 说明 |
| --- | --- | --- |
| OpenAI | 回环 `localhost:1455` | ChatGPT / Codex 订阅账户 |
| Anthropic | 手动粘贴授权码 | Claude 账户；官方可能限制订阅令牌用于第三方应用 |
| xAI | 回环随机端口 | SuperGrok / X Premium+ |
| Google | 回环随机端口 | 需自建「桌面应用」OAuth 客户端并启用 Generative Language API |

授权在系统浏览器中完成，使用 PKCE；令牌写入 `~/.dcb/oauth.json`（`0600`，系统支持时用 Electron safeStorage 加密），过期自动刷新。连接后可在供应商的「认证方式」中选择该账户；若平台限制订阅令牌推理，可随时切回 API Key。

## 上下文圆环

模型选择器左侧的圆环：

- 浅灰轨道代表模型完整上下文窗口；
- 深灰圆弧代表估算占用，随消息增长；
- 点击查看已用 / 上限 token、剩余空间、消息数、当前模型与技能；
- 可在供应商编辑中为每个模型填写上下文窗口，留空时按协议默认（ChatCompletions 128k，Anthropic / Responses 200k）。

用量按字符启发式估算（中文按 1 token），实际以模型返回的 `usage` 为准。

## 斜杠命令

在输入框开头输入 `/`：

| 命令 | 行为 |
| --- | --- |
| `/压缩`（或 `/compress`） | 调用当前模型总结对话，只保留目标、决定、文件路径与待办，替换历史以降低上下文占用。 |
| `/技能`（或 `/skill`） | 展示 `~/.dcb/skills` 中已安装的技能。 |
| `/技能 <名称> [提示词]` | 在本次对话启用技能，并可同时发送提示词。 |

技能可以是包含 `SKILL.md` 的文件夹，或单个 `name.md` 文件，支持 frontmatter：

```markdown
---
name: report-writer
description: 按固定格式生成周报
---

技能启用后要求模型遵循的指令……
```

启用的技能会显示为输入框中的标签，并随对话持久化。

## 终端命令

以 `!` 开头发送：

```
!git status
!npm test
```

应用会在对话中创建终端卡片，在当前工作空间（未选择时为用户目录）执行命令，实时显示 stdout / stderr 与退出码。普通权限每次询问，自动审查先判断，完全权限直接执行，无权限直接拒绝。终端输出也会进入 AI 上下文。

## 工作模式连续性

工作模式会在系统提示中加入「任务执行纪律」：模型必须先拆解步骤、立即调用工具，在任务真正完成前不得停止，也不能只输出计划或「接下来我会…」。每次工具返回后自动继续下一步，完成前做一次验证，最后再汇总。

主进程另有续跑保护：如果工作模式在任务未完成时提前收尾（空回复、达到长度上限，或出现「接下来我会 / 下一步将」等承诺），会自动追加一次「继续执行」提示，最多两次，避免任务只做一半。

## MCP

**设置 → MCP** 会读取 `~/.dcb/mcp.json`，支持启动、停止、实时日志、PID、工作目录与删除；也可手动新增（名称、命令、参数、环境变量、工作目录），或让 AI 安装：

> 帮我安装 filesystem MCP，允许访问我的项目目录

模型会调用 `install_mcp_server` 保存配置，随后到 设置 → MCP 点击「启动」即可。应用退出时会自动停止所有 MCP 进程。

### 内置电脑操作 MCP

| 平台 | 内置项 | 实现 | 可选依赖 / 系统权限 |
| --- | --- | --- | --- |
| Windows | **Windows MCP** | PowerShell + Win32 `SendInput` / `System.Drawing` | 系统自带 PowerShell；UAC 提权窗口可能受权限限制 |
| macOS | **macOS Computer Use** | 原生 Quartz `CGEvent`、Accessibility、`screencapture`、`pbpaste/pbcopy` | 系统设置 → 隐私与安全性中授予辅助功能与屏幕录制 |
| Linux | **Linux Desktop MCP** | X11 XTEST（`xdotool`）/ Wayland（`ydotool`、`wtype`、`grim`、`wl-copy`、`wmctrl`） | 按会话安装 `xdotool`、`wmctrl`、`scrot`/`grim`、`xclip`/`wl-clipboard` 等 |

- 勾选设置 → MCP 中的内置项后，模型可使用 `computer_info`、`computer_screenshot`、`computer_mouse`、`computer_keyboard`、`computer_windows`、`computer_clipboard`、`computer_open_app`。
- 未勾选时，如果用户消息明确要求使用对应 MCP 或电脑操作（如“用 Windows MCP 打开记事本”“操作电脑”“截屏”“鼠标点击”“键盘输入”“读取剪贴板”等），应用会自动勾选启用并写入 `~/.dcb/mcp.json` 的 `builtins` 字段。
- 内置 MCP 工具与其他工具一样受四档权限约束：无权限不暴露且拒绝执行；普通权限每次授权；自动审查先判断；完全权限直接执行。
- 平台勾选状态相互独立地保存在 `mcp.json` 的 `builtins.windows` / `builtins.macos` / `builtins.linux` 中。

## 数据目录

```
%USERPROFILE%\.dcb\
├── config.json   # 供应商、模型、审查模型、模式、快捷键
├── chats.json    # 对话历史、技能、终端输出
├── oauth.json    # OAuth 客户端配置与账户令牌
├── mcp.json      # MCP server 配置
└── skills/       # 已安装技能（SKILL.md 或 name.md）
```

`config.json` 在支持 POSIX 权限的平台上以 `0600` 写入。开发时可用 `DCB_HOME` 指定其他目录。

## 开发

需要 Node.js 18+ 与 npm。

```bash
npm install
npm start        # 启动
npm run dev      # 启动并打开开发者工具
```

界面使用原生 HTML / CSS / ES Modules，没有前端构建步骤。版式与配色取自 ChatGPT 未登录页的实测值，单一蓝色强调色 `#3566F0`，明暗两套令牌集中在 `styles.css` 顶部。

开发约定、权限边界、OAuth 与三平台打包的注意事项，统一整理在 [NOTES.md](./NOTES.md)。

## 打包

```bash
npm run dist         # Windows x64 安装包（NSIS）
npm run dist:mac     # macOS arm64 DMG（M 系列，需在 macOS 上运行）
npm run dist:linux   # Debian / Ubuntu .deb（x64，需在 Linux 上运行）
```

产物输出到 `dist/`。说明：

- electron-builder 禁止在非 macOS 上构建 macOS 产物，DMG 还依赖 `hdiutil`；请在 Mac 上运行，或使用下文的便携 zip 流程。
- 在 Windows 上可执行 `npx electron-builder --linux dir --x64`，再运行 `python scripts/make-deb.py`，无需 `fpm` 也能生成合法的 Debian 包。
- 在 Windows 上可用 `@electron/packager` 生成 arm64 `.app`，再用 `python scripts/make-mac-zip.py` 打成便携 zip；它不是 DMG，且未签名。
- 仓库未包含 CI 配置，三个平台的产物需要在对应系统上按上面的命令本地构建。

## 目录结构

```
src/
├── main/        # 窗口、配置、三协议客户端、审查与工具沙箱、MCP、技能、OAuth
├── preload/     # contextBridge IPC 白名单
└── renderer/    # 对话、上下文圆环、斜杠命令、终端、设置、引导
```

## 许可证

GNU General Public License v3.0，详见 [LICENSE](LICENSE)。
