# DgxayCode v2.1.0
A clean, local-first multi-model AI desktop workspace built with Electron. Chat with any supported provider, hand file and terminal work to the model under a reviewed permission system, and keep full control over what runs on your machine.

## New in v2.1.0

Work mode resolves JS/TS imports and call sites via `code_graph`, maintains per-workspace Markdown activity under `~/.dcb/memory/`, and runs project checks after edits. Failures go back to the model for correction. The app reopens the last conversation and marks interrupted work. Place UTF-8 rules in `~/.dcb.system_prompt.md`. Rules and a compact memory index are included in model requests.

The Windows setup wizard optionally downloads and verifies esptool. In Settings → ESP32, identify the target board before specifying firmware binaries and offsets. Flashing writes to physical hardware. Normal mode requires confirmation, read-only mode blocks flashing, and full, auto-review and sandbox modes allow the dedicated tool without a prompt. The component does not include a build SDK or USB drivers.

## Highlights

- **Three API protocols** — OpenAI ChatCompletions, Anthropic Messages and OpenAI Responses.
- **Normal and auto-review are separate** — Normal asks you before every operation; Auto-review asks a safety model first and only escalates suspicious actions. Auto-review appears only when a reviewer is configured.
- **Sandbox mode** — the permission dropdown in the Work bar adds a Sandbox mode. Enabling it first verifies virtualization and WSL; Windows runs inside WSL, while macOS / Linux automatically create and boot the latest Fedora Server VM with automatic updates enabled. File and command tools run inside the isolated Linux sandbox — see “Sandbox mode” below.
- **Context ring** — a light-grey ring beside the model picker fills with dark grey as the context window is consumed. Click it for a detailed token breakdown.
- **Slash commands** — `/压缩` compresses the conversation into a compact summary; `/技能` lists installed skills and `/技能 <name>` enables one for the current chat.
- **Terminal commands** — type `!` followed by a shell command. A terminal card appears in the conversation and streams stdout/stderr back inline.
- **MCP management** — a Settings → MCP page to add, start, stop and inspect MCP servers. The model can install a server configuration for you with the `install_mcp_server` tool.
- **Built-in Computer Use MCP** — Windows ships **Windows MCP** (PowerShell / Win32 SendInput / System.Drawing); macOS implements **Computer Use** through native Quartz CGEvent, Accessibility and `screencapture`; Linux operates the desktop through X11 XTEST (`xdotool`) and Wayland tools (`ydotool`/`wtype`/`grim`/`wl-copy`) plus WM/clipboard backends. Check it in Settings → MCP to enable model tool calls; if unchecked but the user explicitly asks for its functionality, the app auto-enables and persists it.
- **Per-provider review model** — each provider can nominate its own safety reviewer; providers without one fall back to the first (default) provider's reviewer.
- **OAuth account connections** — Settings → Accounts connects OpenAI, Anthropic, xAI and Google with PKCE (manual code where required).
- **Interface and motion** — a ChatGPT-web layout (260px sidebar, 61px top bar, 768px message column, 28px composer radius) with a Chat / Work dropdown at the top-left of the sidebar; all visible text uses bundled Noto Sans fonts; the Settings entry stays fixed at the bottom-left and switches the conversation area in place to settings options; light, dark or follow-system themes; dark avoids pure black and separates layers with 1–3% micro-contrast steps; streamed characters resolve out of a gaussian blur, and the thinking panel opens with a self-sizing grid transition.
- **Local-first** — configuration, conversations, OAuth tokens and MCP definitions stay in `~/.dcb`.

## Protocols

| Protocol | Endpoint | Auth | Notes |
| --- | --- | --- | --- |
| `openai` | `POST {base}/v1/chat/completions` | `Authorization: Bearer` | OpenAI, DeepSeek, Moonshot, Qwen, Ollama and compatible gateways |
| `anthropic` | `POST {base}/v1/messages` | `x-api-key` + `anthropic-version` | Claude and Anthropic-compatible gateways |
| `responses` | `POST {base}/v1/responses` | `Authorization: Bearer` | OpenAI Responses API with function calling |

Base URL can be a bare host (`https://api.anthropic.com`), a versioned root (`https://api.openai.com/v1`) or a full endpoint. Tool calls are converted per protocol, so Work mode behaves the same across all three.

## Permission model (V2.0)

| Capability | None | Normal | Auto-review | Full |
| --- | --- | --- | --- | --- |
| Read workspace files | ✅ | ✅ | ✅ | ✅ |
| Write / delete files | ❌ | ✅ (ask each time) | ✅ (reviewed) | ✅ |
| Access files outside workspace | ❌ | ✅ (ask each time) | ✅ (reviewed) | ✅ |
| Run terminal commands | ❌ | ✅ (ask each time) | ✅ (reviewed) | ✅ |
| Network tools | ❌ | ✅ (ask each time) | ✅ (reviewed) | ✅ |
| Approval flow | — | User approves every operation | Reviewer allows, user decides suspicious ones | None |

**Normal permission** has every capability, but each tool call and `!` terminal command opens an approval dialog.

**Auto-review** also has every capability, but goes through the safety model first:

1. The configured **auto-review model** receives the operation, arguments, workspace and command, and returns `allow` or `review`.
2. `allow` → the operation runs immediately and the UI shows an “自动审查 / Auto-reviewed” badge.
3. `review` → a modal shows the operation and the reviewer's reason; you can allow once or reject.

Configure the reviewer in **Settings → Providers → Edit provider → 自动审查模型**. Auto-review is only listed when at least one reviewer exists. A provider without its own reviewer uses the first provider's reviewer.

### Sandbox mode

The permission selector in the Work bar is now a dropdown with a fifth option, **Sandbox mode**. Before enabling it the app verifies the platform prerequisites and refuses to switch when they are missing:

- **Windows**: hardware virtualization and WSL must be enabled. When the user has no default WSL distribution selected (or none is installed), the app downloads and imports the latest official Fedora WSL image as `DgxayCode-Sandbox`, sets it as the default WSL distribution, installs the required sandbox tools (`tar`, `findutils`, `curl`, `shadow-utils`, `systemd`, `dnf-automatic`), enables `dnf-automatic.timer` (existing installs are re-checked and missing tools are added on next enable); commands then run in WSL as a non-root user in the sandbox workspace, with a command/IO self-test at enable time.
- **macOS / Linux**: virtualization (Hypervisor.framework / `/dev/kvm`) and QEMU are required. The app resolves the latest Fedora Server Cloud image, creates and boots a cloud-init VM, creates a `sandbox` user and enables `dnf-automatic.timer` for automatic updates.

Once enabled, all AI file, command, network and `!` terminal operations run only inside the sandbox. The host workspace is synced into the sandbox before work starts and synced back afterwards. Enforced rules:

- `/mnt` and `/media` access is forbidden (including redirects, symlinks and scripts); violations force-pause the current task and show a modal.
- Switching to root (`su`, `sudo -i`, `sudo -s`, `sudo su`, …) is forbidden. Single root-command requests go to the configured auto-review model: safe requests are allowed, risky or unreviewable ones are handed to you for confirmation.
- Compiling or running network-sourced privilege-escalation exploits is forbidden; violations force-stop the task, notify you and delete the related exploit files.
- Sandbox escape attempts (host programs/network/shared mounts, container or virtualization runtimes, kernel devices, …) force-stop the task, show a modal and ask whether to delete the VM/sandbox environment, explaining the risk of data loss when deleting and the risk of keeping it.
- Host computer-use MCP tools and `install_mcp_server` are unavailable in Sandbox mode; `computer_*` calls are rejected.
- The auto-installed Fedora WSL distribution writes `/etc/wsl.conf` to disable automount (`/mnt`) and Windows interop and enables systemd for `dnf-automatic.timer`; an existing default WSL distribution chosen by the user is left untouched.
- Sandbox state and VM disks live in `~/.dcb/sandbox/`. `DCB_SANDBOX_SIMULATE=1` is a development/test-only local-directory simulation and is not real isolation.

## OAuth accounts

**Settings → Accounts** connects four providers:

| Provider | Callback | Notes |
| --- | --- | --- |
| OpenAI | loopback `localhost:1455` | ChatGPT / Codex subscription accounts |
| Anthropic | manual code paste | Claude accounts; subscription tokens may be restricted for third-party apps |
| xAI | loopback, random port | SuperGrok / X Premium+ |
| Google | loopback, random port | requires your own Desktop OAuth client and the Generative Language API |

Authorization happens in the system browser with PKCE. Tokens are stored in `~/.dcb/oauth.json` (mode `0600`, encrypted with Electron safeStorage when available) and refreshed automatically. A provider can then choose the account under **Authentication**; switch back to an API key at any time if the platform rejects subscription tokens.

## Context ring

The ring sits left of the model picker:

- Light grey track = 100% of the model context window.
- Dark grey arc = estimated usage, growing with each message.
- Click it for used / total tokens, remaining space, message count, current model and active skill.
- Context window per model can be set in the provider editor; otherwise defaults are used (128k for ChatCompletions, 200k for Anthropic / Responses).

Usage is estimated from characters (CJK counts as one token); the model's returned `usage` remains authoritative.

## Slash commands

Type `/` at the start of the composer:

| Command | Behaviour |
| --- | --- |
| `/压缩` (or `/compress`) | Calls the active model to summarise the conversation, then replaces history with the summary. Keeps goals, decisions, paths and pending work. |
| `/技能` (or `/skill`) | Lists skills installed in `~/.dcb/skills`. |
| `/技能 <name> [prompt]` | Enables the skill for this conversation and optionally sends `prompt`. |

**Skills** can be a folder containing `SKILL.md` or a single `name.md` file, with optional frontmatter:

```markdown
---
name: report-writer
description: Writes weekly reports in a fixed format
---

Instructions the model should follow in this conversation…
```

The enabled skill is shown as a chip in the composer and persisted with the chat.

## Terminal commands

Start a message with `!`:

```
!git status
!npm test
```

The app creates a terminal card in the conversation, runs the command in the current workspace (or the home directory), and streams stdout/stderr live with the exit code. Normal asks every time, Auto-review checks first, Full runs directly, and None rejects. Terminal output is also added to the AI context.

## Work-mode continuity

Work mode injects a task discipline into the system prompt: split the task into steps, start calling tools immediately, never stop before the task is actually complete, and never substitute a plan or “I'll now…” for action. Each tool result continues the loop; the model verifies key output and only then summarises.

The main process also guards against premature stops: an empty reply, a length cutoff, or a future-tense promise (“I'll now… / 接下来我会…”) triggers an automatic “continue until complete” nudge, at most twice.

## MCP

**Settings → MCP** lists MCP servers from `~/.dcb/mcp.json`, with start/stop, live logs, PID, working directory and delete. You can add a server manually (name, command, args, env, cwd) or ask the model to install one:

> 帮我安装 filesystem MCP，允许访问我的项目目录

The model calls `install_mcp_server`; once installed, open Settings → MCP and press **启动**.

MCP configurations are stored in `~/.dcb/mcp.json`. Servers are stopped when the app quits.

### Built-in Computer Use MCP

| Platform | Built-in entry | Backend | Requirements |
| --- | --- | --- | --- |
| Windows | **Windows MCP** | PowerShell + Win32 `SendInput` / `System.Drawing` | Bundled PowerShell; elevated (UAC) windows may be out of reach |
| macOS | **macOS Computer Use** | Native Quartz `CGEvent`, Accessibility, `screencapture`, `pbpaste/pbcopy` | Grant Accessibility and Screen Recording in System Settings |
| Linux | **Linux Desktop MCP** | X11 XTEST (`xdotool`) / Wayland (`ydotool`, `wtype`, `grim`, `wl-copy`, `wmctrl`) | Install tools for your session: `xdotool`, `wmctrl`, `scrot`/`grim`, `xclip`/`wl-clipboard` |

- Checking the built-in entry in Settings → MCP exposes `computer_info`, `computer_screenshot`, `computer_mouse`, `computer_keyboard`, `computer_windows`, `computer_clipboard` and `computer_open_app` to the model.
- If unchecked but the user explicitly requests that MCP's functionality (for example “use Windows MCP to open Notepad”, “operate my computer”, “take a screenshot”, mouse/keyboard/window/clipboard tasks), the app automatically checks/enables it and persists the choice under `builtins` in `~/.dcb/mcp.json`.
- Built-in tools obey the same permission modes: None hides and rejects them, Normal asks per call, Auto-review checks first, Full runs directly. Platform toggle states are stored independently under `builtins.windows`, `builtins.macos` and `builtins.linux`.

## Data

```
%USERPROFILE%\.dcb\
├── config.json   # providers, models, review models, modes, shortcuts
├── chats.json    # conversation history, skills and terminal output
├── mcp.json      # MCP server definitions
└── skills/       # installed skills (SKILL.md or name.md)
```

`config.json` is written with mode `0600` where supported. Set `DCB_HOME` to use another directory during development.

## Development

Requirements: Node.js 18+ and npm.

```bash
npm install
npm start        # launch
npm run dev      # launch with DevTools
```

The renderer is plain HTML/CSS/ES Modules — there is no frontend build step.

Project conventions, permission boundaries, OAuth and packaging caveats are collected in [NOTES.md](./NOTES.md) (Chinese).

## Packaging

```bash
npm run dist         # Windows x64 installer (NSIS)
npm run dist:mac     # macOS arm64 DMG (Apple Silicon, must run on macOS)
npm run dist:linux   # Debian / Ubuntu .deb (x64, run on Linux)
```

Outputs go to `dist/`. Notes:

- macOS packaging is blocked on non-macOS hosts by electron-builder; DMG creation also needs `hdiutil`. Use a Mac, or build the portable `.app` zip described below.
- On Windows, `npx electron-builder --linux dir --x64` plus `python scripts/make-deb.py` produces a valid Debian package without `fpm`.
- On Windows, a portable arm64 `.app` zip can be assembled with `@electron/packager` and `python scripts/make-mac-zip.py`; it is not a DMG and is unsigned.
- The repository ships no CI configuration; build each platform locally with the commands above.

## Project layout

```
src/
├── main/        # window, config, protocol clients, approval & review, tools, MCP, skills
├── preload/     # contextBridge IPC surface
└── renderer/    # chat, context ring, slash commands, terminal UI, settings, onboarding
```

## License

GNU General Public License v3.0 — see [LICENSE](LICENSE).
