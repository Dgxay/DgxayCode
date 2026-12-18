'use strict';

/**
 * 内置 Computer Use / MCP 工具实现。
 *
 * - win32：内置 Windows MCP，通过 PowerShell + Win32 SendInput / System.Drawing 操作桌面。
 * - darwin：macOS Computer Use，通过原生 Quartz CGEvent / Accessibility / screencapture 操作。
 * - linux：Linux 桌面桥，通过 X11 XTEST（xdotool）/ Wayland 工具（ydotool、wtype、grim、wl-copy）操作。
 *
 * 这些工具不直接检查权限；调用前统一由 tools.js 做权限矩阵与用户授权/自动审查。
 */

const fs = require('fs');
const fsp = require('fs/promises');
const path = require('path');
const os = require('os');
const { spawn, spawnSync } = require('child_process');
const { DCB_DIR } = require('./config');

const MAX_OUTPUT = 24000;
const TOOL_NAMES = [
  'computer_info',
  'computer_screenshot',
  'computer_mouse',
  'computer_keyboard',
  'computer_windows',
  'computer_clipboard',
  'computer_open_app'
];

const PLATFORM_META = {
  win32: {
    key: 'windows',
    id: 'builtin:windows-mcp',
    name: 'Windows MCP',
    description: 'Windows 内置桌面操作能力：截屏、鼠标、键盘、窗口、剪贴板与应用启动。',
    implementation: 'Windows 原生协议：PowerShell · Win32 SendInput · System.Drawing',
    backend: 'windows'
  },
  darwin: {
    key: 'macos',
    id: 'builtin:macos-computer-use',
    name: 'macOS Computer Use',
    description: 'macOS 原生 Computer Use：Quartz CGEvent、Accessibility、screencapture 与剪贴板。',
    implementation: 'macOS 原生协议：Quartz CGEvent · Accessibility · screencapture',
    backend: 'macos'
  },
  linux: {
    key: 'linux',
    id: 'builtin:linux-computer-use',
    name: 'Linux Desktop MCP',
    description: 'Linux 桌面操作能力：X11 XTEST / Wayland 虚拟输入、屏幕捕获、剪贴板与窗口管理。',
    implementation: 'Linux 底层通信：X11 XTEST（xdotool）· Wayland（ydotool/wtype/grim/wl-copy）· D-Bus/WM',
    backend: 'linux'
  }
};

function platformDescriptor(platform = process.platform) {
  return PLATFORM_META[platform] || {
    key: 'generic',
    id: 'builtin:computer-use',
    name: 'Computer Use',
    description: '当前平台暂未提供内置桌面操作后端。',
    implementation: 'unsupported',
    backend: 'unsupported'
  };
}

function builtinForKey(key) {
  return Object.values(PLATFORM_META).find((item) => item.key === key) || null;
}

function platformOfId(id) {
  return Object.values(PLATFORM_META).find((item) => item.id === id) || null;
}

function isComputerTool(name) {
  return TOOL_NAMES.includes(name);
}

const TOOL_DEFS = {
  computer_info: {
    type: 'function',
    function: {
      name: 'computer_info',
      description:
        'Get desktop state from the built-in Computer Use MCP: platform, implementation, screen size, cursor position and active window. Call it before coordinate-based mouse actions when coordinates are unknown.',
      parameters: { type: 'object', properties: {}, additionalProperties: false }
    }
  },
  computer_screenshot: {
    type: 'function',
    function: {
      name: 'computer_screenshot',
      description:
        'Capture the current desktop or a screen region to a PNG/JPEG file and return its absolute path and dimensions. Use the screenshot path in your answer when the user needs to inspect it.',
      parameters: {
        type: 'object',
        properties: {
          path: { type: 'string', description: 'Optional output file path (png or jpeg). Defaults to the workspace or ~/.dcb/screenshots.' },
          region: {
            type: 'object',
            description: 'Optional screen region in absolute desktop pixels.',
            properties: {
              x: { type: 'integer' },
              y: { type: 'integer' },
              width: { type: 'integer' },
              height: { type: 'integer' }
            },
            required: ['x', 'y', 'width', 'height'],
            additionalProperties: false
          },
          format: { type: 'string', enum: ['png', 'jpeg'], description: 'Image format, default png.' }
        },
        additionalProperties: false
      }
    }
  },
  computer_mouse: {
    type: 'function',
    function: {
      name: 'computer_mouse',
      description:
        'Control the desktop mouse: move, click, double_click, right_click, middle_click, drag or scroll. Coordinates are absolute desktop pixels.',
      parameters: {
        type: 'object',
        properties: {
          action: {
            type: 'string',
            enum: ['move', 'click', 'double_click', 'right_click', 'middle_click', 'drag', 'scroll'],
            description: 'Mouse action to perform.'
          },
          x: { type: 'integer', description: 'Target x coordinate.' },
          y: { type: 'integer', description: 'Target y coordinate.' },
          toX: { type: 'integer', description: 'Drag end x coordinate.' },
          toY: { type: 'integer', description: 'Drag end y coordinate.' },
          button: { type: 'string', enum: ['left', 'right', 'middle'], description: 'Button for click/drag, default left.' },
          amount: { type: 'integer', description: 'Scroll wheel steps; positive scrolls up, negative scrolls down.' }
        },
        required: ['action'],
        additionalProperties: false
      }
    }
  },
  computer_keyboard: {
    type: 'function',
    function: {
      name: 'computer_keyboard',
      description:
        'Control the keyboard. action=type enters text (supports Unicode); action=key presses one key such as enter, tab, esc, f5 or a single character; action=hotkey presses a key combination such as ["ctrl","shift","s"] or ["cmd","space"].',
      parameters: {
        type: 'object',
        properties: {
          action: { type: 'string', enum: ['type', 'key', 'hotkey'], description: 'Keyboard action.' },
          text: { type: 'string', description: 'Text to type when action=type.' },
          key: { type: 'string', description: 'Single key name or character when action=key.' },
          keys: {
            type: 'array',
            items: { type: 'string' },
            description: 'Key combination for action=hotkey, e.g. ["ctrl","c"].'
          }
        },
        required: ['action'],
        additionalProperties: false
      }
    }
  },
  computer_windows: {
    type: 'function',
    function: {
      name: 'computer_windows',
      description:
        'Inspect or control desktop windows: list open windows, or focus, minimize, maximize or close a window matched by title substring and/or process name.',
      parameters: {
        type: 'object',
        properties: {
          action: { type: 'string', enum: ['list', 'focus', 'minimize', 'maximize', 'close'], description: 'Window action.' },
          title: { type: 'string', description: 'Window title substring for focus/minimize/maximize/close.' },
          process: { type: 'string', description: 'Optional process name filter for focus/minimize/maximize/close.' }
        },
        required: ['action'],
        additionalProperties: false
      }
    }
  },
  computer_clipboard: {
    type: 'function',
    function: {
      name: 'computer_clipboard',
      description: 'Read the system clipboard as text, or write text into the system clipboard.',
      parameters: {
        type: 'object',
        properties: {
          action: { type: 'string', enum: ['read', 'write'], description: 'Clipboard action.' },
          text: { type: 'string', description: 'Text to place in the clipboard when action=write.' }
        },
        required: ['action'],
        additionalProperties: false
      }
    }
  },
  computer_open_app: {
    type: 'function',
    function: {
      name: 'computer_open_app',
      description: 'Launch an installed application, open a file, folder or URL using the operating system default handler.',
      parameters: {
        type: 'object',
        properties: {
          target: { type: 'string', description: 'App name, executable path, file path or URL.' },
          args: { type: 'array', items: { type: 'string' }, description: 'Optional arguments passed to the application.' }
        },
        required: ['target'],
        additionalProperties: false
      }
    }
  }
};

function definitions() {
  return TOOL_NAMES.map((name) => TOOL_DEFS[name]);
}

/* ------------------------------ 通用进程工具 ------------------------------ */

function runProcess(command, args, { input = null, timeout = 30000, winHide = true, env = process.env } = {}) {
  return new Promise((resolve, reject) => {
    let child;
    try {
      child = spawn(command, args, {
        env,
        windowsHide: winHide,
        stdio: [input == null ? 'ignore' : 'pipe', 'pipe', 'pipe']
      });
    } catch (err) {
      reject(new Error(`无法启动 ${command}：${err.message}`));
      return;
    }
    let stdout = '';
    let stderr = '';
    let settled = false;
    const timer = setTimeout(() => {
      if (settled) return;
      settled = true;
      try {
        child.kill();
      } catch {
        /* ignore */
      }
      reject(new Error(`执行超时：${command}`));
    }, timeout);
    child.stdout.on('data', (chunk) => {
      stdout += chunk.toString('utf8');
      if (stdout.length > MAX_OUTPUT * 4) stdout = stdout.slice(-MAX_OUTPUT * 4);
    });
    child.stderr.on('data', (chunk) => {
      stderr += chunk.toString('utf8');
      if (stderr.length > MAX_OUTPUT) stderr = stderr.slice(-MAX_OUTPUT);
    });
    child.on('error', (err) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      const msg = err.code === 'ENOENT' ? `找不到命令 ${command}` : `${command} 启动失败：${err.message}`;
      reject(new Error(msg));
    });
    child.on('close', (code) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      const out = stdout.replace(/^\uFEFF/, '').trim();
      const errText = stderr.replace(/^\uFEFF/, '').trim();
      if (code === 0) resolve({ stdout: out, stderr: errText });
      else reject(new Error(errText || out || `${command} 退出，code=${code}`));
    });
    if (input != null) {
      child.stdin.end(String(input));
    }
  });
}

async function runText(command, args, options) {
  const { stdout } = await runProcess(command, args, options);
  return stdout;
}

function parseJson(text) {
  const raw = String(text || '').trim();
  if (!raw) return null;
  try {
    return JSON.parse(raw);
  } catch {
    const start = raw.search(/[\[{]/);
    if (start === -1) return null;
    try {
      return JSON.parse(raw.slice(start));
    } catch {
      return null;
    }
  }
}

function hasCommand(command) {
  if (process.platform === 'win32') return false;
  try {
    const res = spawnSync('sh', ['-c', `command -v ${command} >/dev/null 2>&1`], { stdio: 'ignore' });
    return res.status === 0;
  } catch {
    return false;
  }
}

function b64(value) {
  return Buffer.from(String(value), 'utf8').toString('base64');
}

function requireInt(value, name) {
  const num = Number(value);
  if (!Number.isFinite(num)) throw new Error(`${name} 必须是数字`);
  return Math.round(num);
}

function optionalCoord(value, name) {
  if (value === undefined || value === null || value === '') return null;
  return requireInt(value, name);
}

function clipText(text, limit = MAX_OUTPUT) {
  const str = String(text ?? '');
  return str.length > limit ? `${str.slice(0, limit)}\n…（已截断，共 ${str.length} 字符）` : str;
}

async function ensureShotPath(ctx, args) {
  const format = String(args.format || '').toLowerCase() === 'jpeg' || /\.jpe?g$/i.test(args.path || '') ? 'jpeg' : 'png';
  let target;
  if (args.path) {
    const raw = String(args.path).trim();
    target = path.isAbsolute(raw) ? raw : path.resolve(ctx.workspace || os.homedir(), raw);
    if (!path.extname(target)) target += format === 'jpeg' ? '.jpg' : '.png';
  } else {
    const dir = ctx.workspace || path.join(DCB_DIR, 'screenshots');
    const ext = format === 'jpeg' ? 'jpg' : 'png';
    target = path.join(dir, `screenshot-${new Date().toISOString().replace(/[:.]/g, '-')}.${ext}`);
  }
  await fsp.mkdir(path.dirname(target), { recursive: true });
  return { path: target, format: format === 'jpeg' || /\.jpe?g$/i.test(target) ? 'jpeg' : 'png' };
}

function parseRegion(raw) {
  if (!raw) return null;
  if (typeof raw !== 'object') throw new Error('region 必须是 {x,y,width,height}');
  const region = {
    x: requireInt(raw.x, 'region.x'),
    y: requireInt(raw.y, 'region.y'),
    width: requireInt(raw.width, 'region.width'),
    height: requireInt(raw.height, 'region.height')
  };
  if (region.width <= 0 || region.height <= 0) throw new Error('region 宽高必须大于 0');
  return region;
}

/* ------------------------------ Windows MCP 后端 ------------------------------ */

const WIN_VK = {
  backspace: 0x08,
  tab: 0x09,
  enter: 0x0d,
  return: 0x0d,
  shift: 0x10,
  ctrl: 0x11,
  control: 0x11,
  alt: 0x12,
  pause: 0x13,
  capslock: 0x14,
  esc: 0x1b,
  escape: 0x1b,
  space: 0x20,
  pageup: 0x21,
  pagedown: 0x22,
  end: 0x23,
  home: 0x24,
  left: 0x25,
  up: 0x26,
  right: 0x27,
  down: 0x28,
  insert: 0x2d,
  delete: 0x2e,
  win: 0x5b,
  cmd: 0x5b,
  meta: 0x5b,
  f1: 0x70,
  f2: 0x71,
  f3: 0x72,
  f4: 0x73,
  f5: 0x74,
  f6: 0x75,
  f7: 0x76,
  f8: 0x77,
  f9: 0x78,
  f10: 0x79,
  f11: 0x7a,
  f12: 0x7b,
  '-': 0xbd,
  '=': 0xbb,
  '[': 0xdb,
  ']': 0xdd,
  '\\': 0xdc,
  ';': 0xba,
  "'": 0xde,
  ',': 0xbc,
  '.': 0xbe,
  '/': 0xbf,
  '`': 0xc0
};

function winVk(name) {
  const raw = String(name || '').trim();
  if (!raw) throw new Error('缺少按键名称');
  const lower = raw.toLowerCase();
  if (WIN_VK[lower] !== undefined) return WIN_VK[lower];
  if (lower.length === 1) {
    const code = lower.toUpperCase().charCodeAt(0);
    if ((code >= 48 && code <= 57) || (code >= 65 && code <= 90)) return code;
    if (WIN_VK[lower] !== undefined) return WIN_VK[lower];
  }
  throw new Error(`不支持的按键：${raw}`);
}

function winKeyList(args) {
  let list = [];
  if (args.action === 'hotkey') {
    if (Array.isArray(args.keys)) list = args.keys;
    else if (typeof args.keys === 'string') list = args.keys.split('+');
    else if (typeof args.key === 'string') list = args.key.split('+');
  } else if (args.action === 'key') {
    list = [args.key];
  }
  const codes = list.map((item) => String(item).trim()).filter(Boolean).map(winVk);
  if (!codes.length) throw new Error(args.action === 'hotkey' ? '缺少组合键 keys' : '缺少 key');
  return codes;
}

async function runPS(script, timeout = 30000) {
  const prefix =
    "$ErrorActionPreference='Stop'; [Console]::OutputEncoding=[System.Text.Encoding]::UTF8; $OutputEncoding=[System.Text.Encoding]::UTF8; ";
  return runText('powershell.exe', ['-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-Command', `${prefix}${script}`], {
    timeout
  });
}

const WIN_NATIVE = `
Add-Type @"
using System;
using System.Runtime.InteropServices;
public class DgxayNative {
  [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
  [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr hWnd);
  [DllImport("user32.dll")] public static extern bool ShowWindowAsync(IntPtr hWnd, int nCmdShow);
  [DllImport("user32.dll")] public static extern bool PostMessage(IntPtr hWnd, uint Msg, IntPtr wParam, IntPtr lParam);
}
"@
`;

async function winInfo() {
  const script = `
Add-Type -AssemblyName System.Windows.Forms
${WIN_NATIVE}
$vs = [System.Windows.Forms.SystemInformation]::VirtualScreen
$ps = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds
$cur = [System.Windows.Forms.Cursor]::Position
$fg = [DgxayNative]::GetForegroundWindow()
$title = ''
try { $p = Get-Process | Where-Object { $_.MainWindowHandle -eq $fg } | Select-Object -First 1; if ($p) { $title = $p.MainWindowTitle } } catch {}
$out = @{
  platform = 'win32'
  implementation = 'windows-mcp'
  backend = 'PowerShell/Win32 SendInput'
  screen = @{
    primary = @{ width = [int]$ps.Width; height = [int]$ps.Height }
    virtual = @{ x = [int]$vs.X; y = [int]$vs.Y; width = [int]$vs.Width; height = [int]$vs.Height }
  }
  cursor = @{ x = [int]$cur.X; y = [int]$cur.Y }
  activeWindow = [string]$title
}
$out | ConvertTo-Json -Depth 6 -Compress
`;
  const text = await runPS(script, 15000);
  return clipText(text);
}

async function winScreenshot(args, ctx) {
  const { path: outPath, format } = await ensureShotPath(ctx, args);
  const region = parseRegion(args.region);
  const xs = region ? region.x : '$null';
  const ys = region ? region.y : '$null';
  const ws = region ? region.width : '$null';
  const hs = region ? region.height : '$null';
  const script = `
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
$outPath = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('${b64(outPath)}'))
$fmtName = '${format}'
$x = ${xs}; $y = ${ys}; $w = ${ws}; $h = ${hs}
if ($null -eq $w -or $w -le 0) {
  $b = [System.Windows.Forms.SystemInformation]::VirtualScreen
  $x = $b.X; $y = $b.Y; $w = $b.Width; $h = $b.Height
}
$bmp = New-Object System.Drawing.Bitmap($w, $h, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
$g = [System.Drawing.Graphics]::FromImage($bmp)
try {
  $g.CopyFromScreen([int]$x, [int]$y, 0, 0, (New-Object System.Drawing.Size([int]$w, [int]$h)), [System.Drawing.CopyPixelOperation]::SourceCopy)
} finally { $g.Dispose() }
$imgFmt = if ($fmtName -eq 'jpeg') { [System.Drawing.Imaging.ImageFormat]::Jpeg } else { [System.Drawing.Imaging.ImageFormat]::Png }
$bmp.Save($outPath, $imgFmt)
$bmp.Dispose()
@{ path = $outPath; width = [int]$w; height = [int]$h; format = $fmtName } | ConvertTo-Json -Compress
`;
  const text = await runPS(script, 30000);
  const parsed = parseJson(text);
  return parsed ? JSON.stringify(parsed) : `截图已保存：${outPath}`;
}

async function winMouse(args) {
  const action = String(args.action || '');
  const x = optionalCoord(args.x, 'x');
  const y = optionalCoord(args.y, 'y');
  const toX = optionalCoord(args.toX, 'toX');
  const toY = optionalCoord(args.toY, 'toY');
  const button = ['left', 'right', 'middle'].includes(args.button) ? args.button : 'left';
  const amount = requireInt(args.amount || 0, 'amount');
  if (['click', 'double_click', 'right_click', 'middle_click'].includes(action) && (x === null || y === null)) {
    throw new Error('单击/双击操作需要 x、y 坐标');
  }
  if (action === 'move' && (x === null || y === null)) throw new Error('move 需要 x、y 坐标');
  if (action === 'drag' && (x === null || y === null || toX === null || toY === null)) {
    throw new Error('drag 需要 x、y、toX、toY 坐标');
  }
  const targetButton =
    action === 'right_click' ? 'right' : action === 'middle_click' ? 'middle' : button;
  const clickCount = action === 'double_click' ? 2 : 1;
  const script = `
Add-Type @"
using System;
using System.Runtime.InteropServices;
using System.Threading;
public class DgxayMouse {
  [DllImport("user32.dll")] public static extern bool SetCursorPos(int X, int Y);
  [DllImport("user32.dll")] public static extern bool SetProcessDPIAware();
  [DllImport("user32.dll")] static extern void mouse_event(uint flags, uint dx, uint dy, uint data, UIntPtr extraInfo);
  static uint DownFlag(string b) { return b == "right" ? 0x0008u : b == "middle" ? 0x0020u : 0x0002u; }
  static uint UpFlag(string b) { return b == "right" ? 0x0010u : b == "middle" ? 0x0040u : 0x0004u; }
  public static void MoveTo(int x, int y) { SetCursorPos(x, y); Thread.Sleep(40); }
  public static void Click(string b, int count) {
    uint down = DownFlag(b), up = UpFlag(b);
    for (int i = 0; i < count; i++) { mouse_event(down, 0, 0, 0, UIntPtr.Zero); Thread.Sleep(25); mouse_event(up, 0, 0, 0, UIntPtr.Zero); Thread.Sleep(60); }
  }
  public static void Drag(string b, int x1, int y1, int x2, int y2) {
    uint down = DownFlag(b), up = UpFlag(b);
    SetCursorPos(x1, y1); Thread.Sleep(50); mouse_event(down, 0, 0, 0, UIntPtr.Zero); Thread.Sleep(60);
    int steps = 24;
    for (int i = 1; i <= steps; i++) { SetCursorPos(x1 + (x2 - x1) * i / steps, y1 + (y2 - y1) * i / steps); Thread.Sleep(12); }
    Thread.Sleep(50); mouse_event(up, 0, 0, 0, UIntPtr.Zero);
  }
  public static void Scroll(int amount) { mouse_event(0x0800u, 0, 0, unchecked((uint)(amount * 120)), UIntPtr.Zero); }
}
"@
[DgxayMouse]::SetProcessDPIAware() | Out-Null
${action === 'move' || ['click', 'double_click', 'right_click', 'middle_click', 'drag'].includes(action) ? `[DgxayMouse]::MoveTo(${x}, ${y})` : ''}
${['click', 'double_click', 'right_click', 'middle_click'].includes(action) ? `[DgxayMouse]::Click('${targetButton}', ${clickCount})` : ''}
${action === 'drag' ? `[DgxayMouse]::Drag('${targetButton}', ${x}, ${y}, ${toX}, ${toY})` : ''}
${action === 'scroll' ? `[DgxayMouse]::Scroll(${amount})` : ''}
@{ ok = $true; action = '${action}' } | ConvertTo-Json -Compress
`;
  const text = await runPS(script, 20000);
  return clipText(text || JSON.stringify({ ok: true, action }));
}

async function winKeyboard(args) {
  const action = String(args.action || '');
  if (action === 'type') {
    const text = String(args.text ?? '');
    if (!text) throw new Error('type 需要 text');
    const script = `
Add-Type @"
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
public class DgxayKeys {
  [StructLayout(LayoutKind.Sequential)] struct KEYBDINPUT { public ushort wVk; public ushort wScan; public uint dwFlags; public uint time; public IntPtr dwExtraInfo; }
  [StructLayout(LayoutKind.Sequential)] struct MOUSEINPUT { public int dx; public int dy; public uint mouseData; public uint dwFlags; public uint time; public IntPtr dwExtraInfo; }
  [StructLayout(LayoutKind.Explicit)] struct INPUTUNION { [FieldOffset(0)] public MOUSEINPUT mi; [FieldOffset(0)] public KEYBDINPUT ki; }
  [StructLayout(LayoutKind.Sequential)] struct INPUT { public uint type; public INPUTUNION U; }
  [DllImport("user32.dll", SetLastError=true)] static extern uint SendInput(uint nInputs, INPUT[] pInputs, int cbSize);
  static INPUT KeyInput(ushort vk, ushort scan, uint flags) {
    INPUT i = new INPUT(); i.type = 1; i.U.ki = new KEYBDINPUT { wVk = vk, wScan = scan, dwFlags = flags, time = 0, dwExtraInfo = IntPtr.Zero }; return i;
  }
  public static uint TypeText(string text) {
    var list = new List<INPUT>();
    foreach (char c in text) {
      if (c == '\\r') continue;
      if (c == '\\n') { list.Add(KeyInput(0x0D, 0, 0)); list.Add(KeyInput(0x0D, 0, 2)); }
      else if (c == '\\t') { list.Add(KeyInput(0x09, 0, 0)); list.Add(KeyInput(0x09, 0, 2)); }
      else { list.Add(KeyInput(0, c, 0x0004)); list.Add(KeyInput(0, c, 0x0006)); }
    }
    if (list.Count == 0) return 0;
    return SendInput((uint)list.Count, list.ToArray(), Marshal.SizeOf(typeof(INPUT)));
  }
  public static uint Combo(int[] vks) {
    var list = new List<INPUT>();
    foreach (int vk in vks) list.Add(KeyInput((ushort)vk, 0, 0));
    for (int i = vks.Length - 1; i >= 0; i--) list.Add(KeyInput((ushort)vks[i], 0, 2));
    return SendInput((uint)list.Count, list.ToArray(), Marshal.SizeOf(typeof(INPUT)));
  }
}
"@
$text = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('${b64(text)}'))
$sent = [DgxayKeys]::TypeText($text)
if ($sent -eq 0) { throw 'SendInput 未发送任何键盘输入' }
@{ ok = $true; action = 'type'; characters = $text.Length } | ConvertTo-Json -Compress
`;
    const out = await runPS(script, 30000);
    return clipText(out);
  }
  const codes = winKeyList(args);
  const script = `
Add-Type @"
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
public class DgxayKeys {
  [StructLayout(LayoutKind.Sequential)] struct KEYBDINPUT { public ushort wVk; public ushort wScan; public uint dwFlags; public uint time; public IntPtr dwExtraInfo; }
  [StructLayout(LayoutKind.Sequential)] struct MOUSEINPUT { public int dx; public int dy; public uint mouseData; public uint dwFlags; public uint time; public IntPtr dwExtraInfo; }
  [StructLayout(LayoutKind.Explicit)] struct INPUTUNION { [FieldOffset(0)] public MOUSEINPUT mi; [FieldOffset(0)] public KEYBDINPUT ki; }
  [StructLayout(LayoutKind.Sequential)] struct INPUT { public uint type; public INPUTUNION U; }
  [DllImport("user32.dll", SetLastError=true)] static extern uint SendInput(uint nInputs, INPUT[] pInputs, int cbSize);
  static INPUT KeyInput(ushort vk, uint flags) { INPUT i = new INPUT(); i.type = 1; i.U.ki = new KEYBDINPUT { wVk = vk, wScan = 0, dwFlags = flags, time = 0, dwExtraInfo = IntPtr.Zero }; return i; }
  public static uint Combo(int[] vks) {
    var list = new List<INPUT>();
    foreach (int vk in vks) list.Add(KeyInput((ushort)vk, 0));
    for (int i = vks.Length - 1; i >= 0; i--) list.Add(KeyInput((ushort)vks[i], 2));
    return SendInput((uint)list.Count, list.ToArray(), Marshal.SizeOf(typeof(INPUT)));
  }
}
"@
$codes = @(${codes.join(',')})
$sent = [DgxayKeys]::Combo([int[]]$codes)
if ($sent -eq 0) { throw 'SendInput 未发送任何键盘输入' }
@{ ok = $true; action = '${action}' } | ConvertTo-Json -Compress
`;
  const out = await runPS(script, 20000);
  return clipText(out);
}

async function winWindows(args) {
  const action = String(args.action || 'list');
  const title = String(args.title || '').trim();
  const processName = String(args.process || '').trim();
  if (action !== 'list' && !title && !processName) throw new Error(`${action} 需要 title 或 process`);
  const filterTitle = b64(title);
  const filterProcess = b64(processName);
  const script = `
${WIN_NATIVE}
$action = '${action}'
$title = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('${filterTitle}'))
$procFilter = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('${filterProcess}'))
if ($action -eq 'list') {
  $items = @(Get-Process | Where-Object { $_.MainWindowHandle -ne 0 -and $_.MainWindowTitle } | Sort-Object ProcessName | ForEach-Object {
    @{ id = $_.Id; process = $_.ProcessName; title = $_.MainWindowTitle; handle = $_.MainWindowHandle.ToInt64() }
  })
  if ($items.Count -eq 0) { '[]' } else { ConvertTo-Json -InputObject $items -Depth 4 -Compress }
  exit 0
}
$target = Get-Process | Where-Object {
  $_.MainWindowHandle -ne 0 -and $_.MainWindowTitle -and
  ((-not $title) -or ($_.MainWindowTitle -like "*$title*")) -and
  ((-not $procFilter) -or ($_.ProcessName -like "*$procFilter*"))
} | Select-Object -First 1
if (-not $target) { throw '没有找到匹配的窗口' }
$hwnd = [IntPtr]$target.MainWindowHandle
switch ($action) {
  'focus' { [DgxayNative]::ShowWindowAsync($hwnd, 9) | Out-Null; [DgxayNative]::SetForegroundWindow($hwnd) | Out-Null }
  'minimize' { [DgxayNative]::ShowWindowAsync($hwnd, 6) | Out-Null }
  'maximize' { [DgxayNative]::ShowWindowAsync($hwnd, 3) | Out-Null }
  'close' { [DgxayNative]::PostMessage($hwnd, 0x0010, [IntPtr]::Zero, [IntPtr]::Zero) | Out-Null }
  default { throw '不支持的窗口操作' }
}
@{ ok = $true; action = $action; process = $target.ProcessName; title = $target.MainWindowTitle; id = $target.Id } | ConvertTo-Json -Compress
`;
  const out = await runPS(script, 20000);
  if (action === 'list') {
    const parsed = parseJson(out);
    if (parsed) return clipText(JSON.stringify(Array.isArray(parsed) ? parsed : [parsed], null, 2));
  }
  return clipText(out);
}

async function winClipboard(args) {
  const action = String(args.action || 'read');
  if (action === 'write') {
    const text = String(args.text ?? '');
    const script = `
Add-Type -AssemblyName System.Windows.Forms
$text = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('${b64(text)}'))
Set-Clipboard -Value $text
@{ ok = $true; action = 'write'; length = $text.Length } | ConvertTo-Json -Compress
`;
    return clipText(await runPS(script, 15000));
  }
  const script = `
Add-Type -AssemblyName System.Windows.Forms
$text = Get-Clipboard -Raw
if ($null -eq $text) { $text = '' }
@{ ok = $true; action = 'read'; text = [string]$text } | ConvertTo-Json -Compress
`;
  const out = await runPS(script, 15000);
  const parsed = parseJson(out);
  return parsed && typeof parsed.text === 'string' ? parsed.text : out;
}

async function winOpenApp(args) {
  const target = String(args.target || '').trim();
  if (!target) throw new Error('缺少 target');
  const extra = Array.isArray(args.args) ? args.args.map((item) => String(item)) : [];
  const script = `
$target = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('${b64(target)}'))
$argList = @(${extra.map((item) => `'${String(item).replace(/'/g, "''")}'`).join(',')})
if ($argList.Count -gt 0) {
  Start-Process -FilePath $target -ArgumentList $argList | Out-Null
} elseif (Test-Path -LiteralPath $target) {
  Start-Process -FilePath $target | Out-Null
} else {
  Start-Process -FilePath $target | Out-Null
}
@{ ok = $true; action = 'open'; target = $target } | ConvertTo-Json -Compress
`;
  const out = await runPS(script, 15000);
  return clipText(out);
}

/* ------------------------------ macOS 原生协议后端 ------------------------------ */

async function runJxa(script, timeout = 20000) {
  return runText('/usr/bin/osascript', ['-l', 'JavaScript', '-e', script], { timeout });
}

function jxaJson(value) {
  return JSON.stringify(value);
}

const MAC_KEY_CODES = {
  enter: 36,
  return: 36,
  tab: 48,
  space: 49,
  backspace: 51,
  delete: 51,
  escape: 53,
  esc: 53,
  forwarddelete: 117,
  left: 123,
  right: 124,
  down: 125,
  up: 126,
  home: 115,
  end: 119,
  pageup: 116,
  pagedown: 121,
  f1: 122,
  f2: 120,
  f3: 99,
  f4: 118,
  f5: 96,
  f6: 97,
  f7: 98,
  f8: 100,
  f9: 101,
  f10: 109,
  f11: 103,
  f12: 111
};

function macModifier(name) {
  const lower = String(name || '').toLowerCase();
  if (['cmd', 'command', 'meta', 'win'].includes(lower)) return 'command down';
  if (['ctrl', 'control'].includes(lower)) return 'control down';
  if (['alt', 'option'].includes(lower)) return 'option down';
  if (lower === 'shift') return 'shift down';
  return null;
}

async function macInfo() {
  const script = `
ObjC.import('AppKit');
ObjC.import('CoreGraphics');
function run(argv) {
  const f = $.NSScreen.mainScreen.frame;
  const p = $.CGEventGetLocation($.CGEventCreate(null));
  let active = '';
  try {
    const se = Application('System Events');
    const procs = se.processes.whose({ frontmost: true })();
    if (procs.length) active = String(procs[0].name());
  } catch (e) {}
  return JSON.stringify({
    platform: 'darwin',
    implementation: 'macos-computer-use',
    backend: 'Quartz CGEvent / Accessibility / screencapture',
    screen: { primary: { width: Math.round(f.size.width), height: Math.round(f.size.height) } },
    cursor: { x: Math.round(p.x), y: Math.round(p.y) },
    activeWindow: active
  });
}
run();
`;
  return clipText(await runJxa(script, 15000));
}

async function macScreenshot(args, ctx) {
  const { path: outPath, format } = await ensureShotPath(ctx, args);
  const region = parseRegion(args.region);
  const cmdArgs = ['-x'];
  if (region) cmdArgs.push('-R', `${region.x},${region.y},${region.width},${region.height}`);
  if (format === 'jpeg') cmdArgs.push('-t', 'jpg');
  cmdArgs.push(outPath);
  await runText('/usr/sbin/screencapture', cmdArgs, { timeout: 30000 });
  let width = region?.width || 0;
  let height = region?.height || 0;
  if (!region) {
    try {
      const info = parseJson(await macInfo());
      width = info?.screen?.primary?.width || 0;
      height = info?.screen?.primary?.height || 0;
    } catch {
      /* ignore */
    }
  }
  return JSON.stringify({ path: outPath, width, height, format });
}

async function macMouse(args) {
  const action = String(args.action || '');
  const x = optionalCoord(args.x, 'x');
  const y = optionalCoord(args.y, 'y');
  const toX = optionalCoord(args.toX, 'toX');
  const toY = optionalCoord(args.toY, 'toY');
  const button = ['left', 'right', 'middle'].includes(args.button) ? args.button : 'left';
  const amount = requireInt(args.amount || 0, 'amount');
  if (['move', 'click', 'double_click', 'right_click', 'middle_click'].includes(action) && (x === null || y === null)) {
    throw new Error(`${action} 需要 x、y 坐标`);
  }
  if (action === 'drag' && (x === null || y === null || toX === null || toY === null)) {
    throw new Error('drag 需要 x、y、toX、toY 坐标');
  }
  const btn = action === 'right_click' ? 'right' : action === 'middle_click' ? 'middle' : button;
  const script = `
ObjC.import('CoreGraphics');
ObjC.import('Foundation');
function run() {
  const wait = (seconds) => $.NSThread.sleepForTimeInterval(seconds);
  const tap = $.kCGHIDEventTap;
  const types = {
    left: [$.kCGEventLeftMouseDown, $.kCGEventLeftMouseUp, 0, $.kCGEventLeftMouseDragged],
    right: [$.kCGEventRightMouseDown, $.kCGEventRightMouseUp, 1, $.kCGEventRightMouseDragged],
    middle: [$.kCGEventOtherMouseDown, $.kCGEventOtherMouseUp, 2, $.kCGEventOtherMouseDragged]
  };
  const action = ${jxaJson(action)};
  const button = ${jxaJson(btn)};
  const t = types[button];
  const post = (type, x, y, b) => {
    const ev = $.CGEventCreateMouseEvent(null, type, $.CGPointMake(x, y), b);
    $.CGEventPost(tap, ev);
  };
  const postAtCurrent = (type, b) => {
    const loc = $.CGEventGetLocation($.CGEventCreate(null));
    post(type, Math.round(loc.x), Math.round(loc.y), b);
  };
  if (action === 'move') { post($.kCGEventMouseMoved, ${x ?? 0}, ${y ?? 0}, 0); }
  else if (action === 'click' || action === 'double_click' || action === 'right_click' || action === 'middle_click') {
    const px = ${x ?? 0}, py = ${y ?? 0};
    post($.kCGEventMouseMoved, px, py, 0);
    const count = action === 'double_click' ? 2 : 1;
    for (let i = 0; i < count; i++) { post(t[0], px, py, t[2]); wait(0.04); post(t[1], px, py, t[2]); wait(0.08); }
  } else if (action === 'drag') {
    post(t[0], ${x ?? 0}, ${y ?? 0}, t[2]);
    for (let i = 1; i <= 18; i++) {
      post(t[3], Math.round(${x ?? 0} + (${toX ?? 0} - ${x ?? 0}) * i / 18), Math.round(${y ?? 0} + (${toY ?? 0} - ${y ?? 0}) * i / 18), t[2]);
      wait(0.015);
    }
    post(t[1], ${toX ?? 0}, ${toY ?? 0}, t[2]);
  } else if (action === 'scroll') {
    const amount = ${amount};
    const ev = $.CGEventCreateScrollWheelEvent(null, $.kCGScrollEventUnitLine, 1, amount);
    $.CGEventPost(tap, ev);
  } else {
    throw new Error('不支持的鼠标操作');
  }
  return JSON.stringify({ ok: true, action: action });
}
run();
`;
  return clipText(await runJxa(script, 20000));
}

async function macKeyboard(args) {
  const action = String(args.action || '');
  if (action === 'type') {
    const text = String(args.text ?? '');
    if (!text) throw new Error('type 需要 text');
    const lines = text.split(/\r?\n/);
    const statements = lines
      .map((line, index) => {
        const parts = [];
        if (line) parts.push(`se.keystroke(${jxaJson(line)});`);
        if (index < lines.length - 1) parts.push('se.keyCode(36);');
        return parts.join('\n    ');
      })
      .filter(Boolean)
      .join('\n    ');
    const script = `
function run() {
  const se = Application('System Events');
  ${statements}
  return JSON.stringify({ ok: true, action: 'type', characters: ${text.length} });
}
run();
`;
    return clipText(await runJxa(script, 30000));
  }
  let combo = [];
  if (action === 'hotkey') {
    if (Array.isArray(args.keys)) combo = args.keys.map((item) => String(item));
    else if (typeof args.keys === 'string') combo = args.keys.split('+');
    else if (typeof args.key === 'string') combo = args.key.split('+');
  } else if (action === 'key') {
    combo = [String(args.key || '')];
  }
  combo = combo.map((item) => item.trim()).filter(Boolean);
  if (!combo.length) throw new Error(action === 'hotkey' ? '缺少组合键 keys' : '缺少 key');
  const modifiers = [];
  let mainKey = null;
  for (const item of combo) {
    const mod = macModifier(item);
    if (mod) modifiers.push(mod);
    else mainKey = item;
  }
  if (!mainKey) throw new Error('组合键中缺少主键');
  const lower = mainKey.toLowerCase();
  const keyCode = MAC_KEY_CODES[lower];
  const isChar = mainKey.length === 1;
  if (keyCode === undefined && !isChar) throw new Error(`不支持的按键：${mainKey}`);
  const using = modifiers.length ? `{ using: ${jxaJson(modifiers)} }` : '';
  const press = keyCode !== undefined ? `se.keyCode(${keyCode}${using ? `, ${using}` : ''});` : `se.keystroke(${jxaJson(mainKey)}${using ? `, ${using}` : ''});`;
  const script = `
function run() {
  const se = Application('System Events');
  ${press}
  return JSON.stringify({ ok: true, action: ${jxaJson(action)} });
}
run();
`;
  return clipText(await runJxa(script, 20000));
}

async function macWindows(args) {
  const action = String(args.action || 'list');
  const title = String(args.title || '').trim().toLowerCase();
  const processName = String(args.process || '').trim().toLowerCase();
  if (action !== 'list' && !title && !processName) throw new Error(`${action} 需要 title 或 process`);
  const script = `
function run() {
  const se = Application('System Events');
  const procs = se.processes.whose({ backgroundOnly: false })();
  const list = procs.map((p) => {
    let name = '';
    try { name = String(p.name()); } catch (e) {}
    let pid = 0;
    try { pid = Number(p.unixId()); } catch (e) {}
    let front = false;
    try { front = Boolean(p.frontmost()); } catch (e) {}
    return { name: name, process: name, id: pid, frontmost: front };
  });
  const action = ${jxaJson(action)};
  if (action === 'list') return JSON.stringify(list);
  const target = list.find((p) => {
    const n = p.name.toLowerCase();
    return (!${jxaJson(processName)} || n.includes(${jxaJson(processName)})) && (!${jxaJson(title)} || n.includes(${jxaJson(title)}));
  });
  if (!target) throw new Error('没有找到匹配的应用窗口');
  const proc = se.processes.byName(target.name);
  proc.frontmost = true;
  if (action === 'focus') return JSON.stringify({ ok: true, action: action, process: target.name });
  if (action === 'minimize') { se.keystroke('m', { using: ['command down'] }); return JSON.stringify({ ok: true, action: action, process: target.name }); }
  if (action === 'close') { se.keystroke('w', { using: ['command down'] }); return JSON.stringify({ ok: true, action: action, process: target.name }); }
  throw new Error('macOS 窗口最大化请使用系统全屏快捷键或手动操作');
}
run();
`;
  return clipText(await runJxa(script, 20000));
}

async function macClipboard(args) {
  const action = String(args.action || 'read');
  if (action === 'write') {
    const text = String(args.text ?? '');
    await runProcess('/usr/bin/pbcopy', [], { input: text, timeout: 10000 });
    return JSON.stringify({ ok: true, action: 'write', length: text.length });
  }
  const text = await runText('/usr/bin/pbpaste', [], { timeout: 10000 });
  return clipText(text);
}

async function macOpenApp(args) {
  const target = String(args.target || '').trim();
  if (!target) throw new Error('缺少 target');
  const extra = Array.isArray(args.args) ? args.args.map((item) => String(item)) : [];
  const cmdArgs = ['-a', target];
  if (extra.length) cmdArgs.push('--args', ...extra);
  const expanded = target.startsWith('~') ? path.join(os.homedir(), target.slice(1)) : target;
  if (/^https?:\/\//i.test(target) || target.startsWith('/') || target.startsWith('~')) {
    await runText('/usr/bin/open', [expanded, ...extra], { timeout: 10000 });
  } else {
    await runText('/usr/bin/open', cmdArgs, { timeout: 10000 });
  }
  return JSON.stringify({ ok: true, action: 'open', target });
}

/* ------------------------------ Linux 桌面桥后端 ------------------------------ */

function linuxSession() {
  const explicit = String(process.env.XDG_SESSION_TYPE || '').toLowerCase();
  if (explicit === 'wayland' || process.env.WAYLAND_DISPLAY) return 'wayland';
  return 'x11';
}

function linuxHas(cmd) {
  return hasCommand(cmd);
}

async function linuxFirst(candidates, argsBuilder, options) {
  for (const candidate of candidates) {
    if (!linuxHas(candidate.cmd)) continue;
    try {
      const args = typeof argsBuilder === 'function' ? argsBuilder(candidate) : argsBuilder;
      const out = await runText(candidate.cmd, args, options);
      return { cmd: candidate.cmd, out };
    } catch (err) {
      if (candidate.last) throw err;
      // 尝试下一个可用候选实现
    }
  }
  throw new Error(`Linux 缺少可用底层工具：${candidates.map((item) => item.cmd).join(' / ')}。请安装 xdotool / wmctrl / grim / wl-clipboard 等桌面工具`);
}

async function linuxInfo() {
  const session = linuxSession();
  const data = { platform: 'linux', implementation: 'linux-computer-use', backend: session === 'wayland' ? 'Wayland / uinput' : 'X11 XTEST', session };
  try {
    if (linuxHas('xdotool')) {
      const geom = (await runText('xdotool', ['getdisplaygeometry'], { timeout: 5000 })).trim().split(/\s+/).map(Number);
      if (geom.length >= 2) data.screen = { primary: { width: geom[0], height: geom[1] } };
      const ml = await runText('xdotool', ['getmouselocation', '--shell'], { timeout: 5000 });
      const x = /X=(\d+)/.exec(ml);
      const y = /Y=(\d+)/.exec(ml);
      if (x && y) data.cursor = { x: Number(x[1]), y: Number(y[1]) };
      try {
        data.activeWindow = (await runText('xdotool', ['getactivewindow', 'getwindowname'], { timeout: 3000 })).trim();
      } catch {
        data.activeWindow = '';
      }
    } else if (linuxHas('wlr-randr')) {
      const out = await runText('wlr-randr', ['--json'], { timeout: 5000 });
      const parsed = parseJson(out);
      const mode = parsed?.[0]?.modes?.[0] || parsed?.[0]?.current_mode;
      if (parsed?.[0]?.width && parsed?.[0]?.height) data.screen = { primary: { width: parsed[0].width, height: parsed[0].height } };
      else if (mode?.width) data.screen = { primary: { width: mode.width, height: mode.height } };
    }
  } catch (err) {
    data.note = err.message;
  }
  return JSON.stringify(data);
}

async function linuxScreenshot(args, ctx) {
  const { path: outPath, format } = await ensureShotPath(ctx, args);
  const region = parseRegion(args.region);
  const session = linuxSession();
  const candidates = [];
  if (region) candidates.push({ cmd: 'grim', args: ['-g', `${region.x},${region.y} ${region.width}x${region.height}`, outPath] });
  else candidates.push({ cmd: 'grim', args: [outPath] });
  if (region) candidates.push({ cmd: 'scrot', args: ['-a', `${region.x},${region.y},${region.width},${region.height}`, outPath] });
  else candidates.push({ cmd: 'scrot', args: [outPath] });
  if (format === 'png') {
    if (region) candidates.push({ cmd: 'import', args: ['-window', 'root', '-crop', `${region.width}x${region.height}+${region.x}+${region.y}`, outPath] });
    else candidates.push({ cmd: 'import', args: ['-window', 'root', outPath] });
  }
  if (session === 'wayland') candidates.push({ cmd: 'gnome-screenshot', args: ['-f', outPath] });
  let used = '';
  let lastError = null;
  for (const c of candidates) {
    if (!linuxHas(c.cmd)) continue;
    try {
      await runText(c.cmd, c.args, { timeout: 30000 });
      used = c.cmd;
      break;
    } catch (err) {
      lastError = err;
    }
  }
  if (!used) throw lastError || new Error('Linux 截图需要 grim / scrot / ImageMagick import / gnome-screenshot 之一');
  const info = parseJson(await linuxInfo().catch(() => '{}')) || {};
  const width = region?.width || info?.screen?.primary?.width || 0;
  const height = region?.height || info?.screen?.primary?.height || 0;
  return JSON.stringify({ path: outPath, width, height, format, tool: used });
}

async function linuxMouse(args) {
  const action = String(args.action || '');
  const x = optionalCoord(args.x, 'x');
  const y = optionalCoord(args.y, 'y');
  const toX = optionalCoord(args.toX, 'toX');
  const toY = optionalCoord(args.toY, 'toY');
  const button = ['left', 'right', 'middle'].includes(args.button) ? args.button : 'left';
  const amount = requireInt(args.amount || 0, 'amount');
  if (['move', 'click', 'double_click', 'right_click', 'middle_click'].includes(action) && (x === null || y === null)) {
    throw new Error(`${action} 需要 x、y 坐标`);
  }
  if (action === 'drag' && (x === null || y === null || toX === null || toY === null)) {
    throw new Error('drag 需要 x、y、toX、toY 坐标');
  }
  const btn = action === 'right_click' ? 'right' : action === 'middle_click' ? 'middle' : button;
  const btnNum = btn === 'right' ? 3 : btn === 'middle' ? 2 : 1;
  if (linuxHas('xdotool')) {
    const a = [];
    if (['move', 'click', 'double_click', 'right_click', 'middle_click', 'drag'].includes(action)) a.push('mousemove', String(x), String(y));
    if (action === 'click' || action === 'right_click' || action === 'middle_click') a.push('click', String(btnNum));
    if (action === 'double_click') a.push('click', '--repeat', '2', '--delay', '80', String(btnNum));
    if (action === 'drag') a.push('mousedown', String(btnNum), 'mousemove', String(toX), String(toY), 'mouseup', String(btnNum));
    if (action === 'scroll') a.push('click', '--repeat', String(Math.abs(amount) || 1), amount >= 0 ? '4' : '5');
    await runText('xdotool', a, { timeout: 20000 });
    return JSON.stringify({ ok: true, action, backend: 'xdotool' });
  }
  if (linuxSession() === 'wayland' && linuxHas('ydotool')) {
    const a = [];
    if (['move', 'click', 'double_click', 'right_click', 'middle_click', 'drag'].includes(action)) a.push('mousemove', String(x), String(y));
    const code = { left: 0xc0, right: 0xc1, middle: 0xc2 }[btn] || 0xc0;
    if (action === 'click' || action === 'right_click' || action === 'middle_click') a.push('click', String(code));
    if (action === 'double_click') a.push('click', String(code), 'click', String(code));
    if (action === 'scroll') {
      const codeScroll = amount >= 0 ? 0xc4 : 0xc5;
      for (let i = 0; i < Math.max(1, Math.abs(amount)); i += 1) a.push('click', String(codeScroll));
    }
    if (action === 'drag') {
      throw new Error('Wayland ydotool 拖拽需要后者支持 click 组合，请安装 xdotool（XWayland）或改用点击分步操作');
    }
    await runText('ydotool', a, { timeout: 20000 });
    return JSON.stringify({ ok: true, action, backend: 'ydotool' });
  }
  throw new Error('Linux 鼠标操作需要 X11 的 xdotool 或 Wayland 的 ydotool');
}

async function linuxKeyboard(args) {
  const action = String(args.action || '');
  if (action === 'type') {
    const text = String(args.text ?? '');
    if (!text) throw new Error('type 需要 text');
    if (linuxHas('wtype')) {
      await runText('wtype', ['--', text], { timeout: 30000 });
      return JSON.stringify({ ok: true, action: 'type', backend: 'wtype' });
    }
    if (linuxHas('ydotool')) {
      await runText('ydotool', ['type', '--', text], { timeout: 30000 });
      return JSON.stringify({ ok: true, action: 'type', backend: 'ydotool' });
    }
    if (linuxHas('xdotool')) {
      await runText('xdotool', ['type', '--delay', '12', '--', text], { timeout: 30000 });
      return JSON.stringify({ ok: true, action: 'type', backend: 'xdotool' });
    }
    throw new Error('Linux 键盘输入需要 wtype、ydotool 或 xdotool');
  }
  let combo = [];
  if (action === 'hotkey') {
    if (Array.isArray(args.keys)) combo = args.keys.map((item) => String(item));
    else if (typeof args.keys === 'string') combo = args.keys.split('+');
    else if (typeof args.key === 'string') combo = args.key.split('+');
  } else if (action === 'key') combo = [String(args.key || '')];
  combo = combo.map((item) => item.trim()).filter(Boolean);
  if (!combo.length) throw new Error(action === 'hotkey' ? '缺少组合键 keys' : '缺少 key');
  const keySpec = combo.join('+');
  if (linuxHas('xdotool')) {
    if (action === 'hotkey') await runText('xdotool', ['key', '--clearmodifiers', keySpec], { timeout: 10000 });
    else await runText('xdotool', ['key', '--clearmodifiers', combo[0]], { timeout: 10000 });
    return JSON.stringify({ ok: true, action, backend: 'xdotool' });
  }
  if (linuxHas('wtype')) {
    const argsList = ['-k', keySpec];
    await runText('wtype', argsList, { timeout: 10000 });
    return JSON.stringify({ ok: true, action, backend: 'wtype' });
  }
  if (linuxHas('ydotool')) {
    await runText('ydotool', ['key', ...combo], { timeout: 10000 });
    return JSON.stringify({ ok: true, action, backend: 'ydotool' });
  }
  throw new Error('Linux 按键操作需要 xdotool、wtype 或 ydotool');
}

async function linuxWindows(args) {
  const action = String(args.action || 'list');
  const title = String(args.title || '').trim();
  const processName = String(args.process || '').trim();
  if (action !== 'list' && !title && !processName) throw new Error(`${action} 需要 title 或 process`);
  if (linuxHas('wmctrl')) {
    if (action === 'list') {
      const out = await runText('wmctrl', ['-lp'], { timeout: 10000 });
      const list = out
        .split(/\r?\n/)
        .map((line) => line.trim())
        .filter(Boolean)
        .map((line) => {
          const parts = line.split(/\s+/);
          const pid = parts[2] || '';
          const titleText = parts.slice(4).join(' ');
          let proc = '';
          if (pid) {
            try {
              proc = spawnSync('ps', ['-p', pid, '-o', 'comm='], { encoding: 'utf8', timeout: 1000 }).stdout.trim();
            } catch {
              proc = '';
            }
          }
          return { id: parts[0], pid: Number(pid) || 0, process: proc, title: titleText };
        });
      return clipText(JSON.stringify(list, null, 2));
    }
    const targetMatch = (line) => {
      const parts = line.trim().split(/\s+/);
      const titleText = parts.slice(4).join(' ');
      return (!title || titleText.toLowerCase().includes(title.toLowerCase())) && (!processName || titleText.toLowerCase().includes(processName.toLowerCase()));
    };
    const listing = (await runText('wmctrl', ['-l'], { timeout: 10000 })).split(/\r?\n/).filter(Boolean);
    const matched = listing.find(targetMatch);
    if (!matched) throw new Error('没有找到匹配的窗口');
    const id = matched.trim().split(/\s+/)[0];
    if (action === 'focus') await runText('wmctrl', ['-i', '-a', id], { timeout: 10000 });
    else if (action === 'minimize') await runText('wmctrl', ['-i', '-r', id, '-b', 'add,hidden'], { timeout: 10000 });
    else if (action === 'maximize') await runText('wmctrl', ['-i', '-r', id, '-b', 'add,maximized_vert,maximized_horz'], { timeout: 10000 });
    else if (action === 'close') await runText('wmctrl', ['-i', '-c', id], { timeout: 10000 });
    else throw new Error('不支持的窗口操作');
    return JSON.stringify({ ok: true, action, id, title: matched.trim().split(/\s+/).slice(4).join(' '), backend: 'wmctrl' });
  }
  if (linuxHas('xdotool')) {
    if (action === 'list') {
      const ids = (await runText('xdotool', ['search', '--onlyvisible', '--name', '.+'], { timeout: 10000 })).split(/\s+/).filter(Boolean);
      const list = [];
      for (const id of ids) {
        let titleText = '';
        try {
          titleText = await runText('xdotool', ['getwindowname', id], { timeout: 2000 });
        } catch {
          continue;
        }
        list.push({ id, title: titleText, process: '' });
      }
      return clipText(JSON.stringify(list, null, 2));
    }
    const query = title || processName;
    const ids = (await runText('xdotool', ['search', '--onlyvisible', '--name', query], { timeout: 10000 })).split(/\s+/).filter(Boolean);
    if (!ids.length) throw new Error('没有找到匹配的窗口');
    const id = ids[0];
    if (action === 'focus') await runText('xdotool', ['windowactivate', '--sync', id], { timeout: 10000 });
    else if (action === 'minimize') await runText('xdotool', ['windowminimize', id], { timeout: 10000 });
    else if (action === 'maximize') await runText('xdotool', ['windowsize', id, '100%', '100%', 'windowmove', id, '0', '0'], { timeout: 10000 });
    else if (action === 'close') await runText('xdotool', ['windowclose', id], { timeout: 10000 });
    else throw new Error('不支持的窗口操作');
    return JSON.stringify({ ok: true, action, id, backend: 'xdotool' });
  }
  throw new Error('Linux 窗口管理需要 wmctrl 或 xdotool');
}

async function linuxClipboard(args) {
  const action = String(args.action || 'read');
  if (action === 'write') {
    const text = String(args.text ?? '');
    if (linuxHas('wl-copy')) await runProcess('wl-copy', [], { input: text, timeout: 10000 });
    else if (linuxHas('xclip')) await runProcess('xclip', ['-selection', 'clipboard'], { input: text, timeout: 10000 });
    else if (linuxHas('xsel')) await runProcess('xsel', ['--clipboard', '--input'], { input: text, timeout: 10000 });
    else throw new Error('Linux 剪贴板写入需要 wl-copy、xclip 或 xsel');
    return JSON.stringify({ ok: true, action: 'write', length: text.length });
  }
  if (linuxHas('wl-paste')) {
    const out = await runText('wl-paste', ['--no-newline'], { timeout: 10000 });
    return clipText(out);
  }
  if (linuxHas('xclip')) {
    const out = await runText('xclip', ['-selection', 'clipboard', '-o'], { timeout: 10000 });
    return clipText(out);
  }
  if (linuxHas('xsel')) {
    const out = await runText('xsel', ['--clipboard', '--output'], { timeout: 10000 });
    return clipText(out);
  }
  throw new Error('Linux 剪贴板读取需要 wl-paste、xclip 或 xsel');
}

function spawnDetached(command, args) {
  try {
    const child = spawn(command, args, { detached: true, stdio: 'ignore' });
    child.on('error', () => {});
    child.unref();
    return true;
  } catch {
    return false;
  }
}

async function linuxOpenApp(args) {
  const target = String(args.target || '').trim();
  if (!target) throw new Error('缺少 target');
  const extra = Array.isArray(args.args) ? args.args.map((item) => String(item)) : [];
  if (extra.length) {
    if (!spawnDetached(target, extra)) throw new Error(`无法启动 ${target}`);
    return JSON.stringify({ ok: true, action: 'open', target });
  }
  if (target.endsWith('.desktop') && linuxHas('gtk-launch')) {
    await runText('gtk-launch', [path.basename(target, '.desktop')], { timeout: 10000 });
    return JSON.stringify({ ok: true, action: 'open', target, backend: 'gtk-launch' });
  }
  if (linuxHas('xdg-open')) {
    if (!spawnDetached('xdg-open', [target])) throw new Error('无法调用 xdg-open');
    return JSON.stringify({ ok: true, action: 'open', target, backend: 'xdg-open' });
  }
  if (!spawnDetached(target, [])) throw new Error(`无法启动 ${target}`);
  return JSON.stringify({ ok: true, action: 'open', target });
}

/* ------------------------------ 统一执行入口 ------------------------------ */

async function execute(name, args = {}, ctx = {}) {
  const platform = process.platform;
  const input = args && typeof args === 'object' ? args : {};
  if (platform === 'win32') {
    switch (name) {
      case 'computer_info':
        return winInfo();
      case 'computer_screenshot':
        return winScreenshot(input, ctx);
      case 'computer_mouse':
        return winMouse(input);
      case 'computer_keyboard':
        return winKeyboard(input);
      case 'computer_windows':
        return winWindows(input);
      case 'computer_clipboard':
        return winClipboard(input);
      case 'computer_open_app':
        return winOpenApp(input);
      default:
        throw new Error(`未知的 Windows MCP 工具：${name}`);
    }
  }
  if (platform === 'darwin') {
    switch (name) {
      case 'computer_info':
        return macInfo();
      case 'computer_screenshot':
        return macScreenshot(input, ctx);
      case 'computer_mouse':
        return macMouse(input);
      case 'computer_keyboard':
        return macKeyboard(input);
      case 'computer_windows':
        return macWindows(input);
      case 'computer_clipboard':
        return macClipboard(input);
      case 'computer_open_app':
        return macOpenApp(input);
      default:
        throw new Error(`未知的 macOS Computer Use 工具：${name}`);
    }
  }
  if (platform === 'linux') {
    switch (name) {
      case 'computer_info':
        return linuxInfo();
      case 'computer_screenshot':
        return linuxScreenshot(input, ctx);
      case 'computer_mouse':
        return linuxMouse(input);
      case 'computer_keyboard':
        return linuxKeyboard(input);
      case 'computer_windows':
        return linuxWindows(input);
      case 'computer_clipboard':
        return linuxClipboard(input);
      case 'computer_open_app':
        return linuxOpenApp(input);
      default:
        throw new Error(`未知的 Linux 工具：${name}`);
    }
  }
  throw new Error(`当前平台 ${platform} 暂不支持 Computer Use`);
}

module.exports = {
  TOOL_NAMES,
  PLATFORM_META,
  platformDescriptor,
  builtinForKey,
  platformOfId,
  isComputerTool,
  definitions,
  execute
};
