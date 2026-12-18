'use strict';

const fs = require('fs');
const path = require('path');
const { spawn, execFile } = require('child_process');
const { DCB_DIR, MCP_PATH } = require('./config');
const computer = require('./computer');

const MAX_LOGS = 400;

/** id -> { child, status, logs, exitCode, startedAt, error } */
const processes = new Map();
let notifier = null;

function setNotifier(fn) {
  notifier = typeof fn === 'function' ? fn : null;
}

function notify(payload) {
  try {
    notifier?.(payload);
  } catch {
    /* ignore */
  }
}

function readConfig() {
  try {
    if (!fs.existsSync(MCP_PATH)) return { servers: [], builtins: {} };
    const parsed = JSON.parse(fs.readFileSync(MCP_PATH, 'utf8'));
    return {
      servers: Array.isArray(parsed.servers) ? parsed.servers : [],
      builtins: parsed.builtins && typeof parsed.builtins === 'object' && !Array.isArray(parsed.builtins) ? parsed.builtins : {}
    };
  } catch {
    return { servers: [], builtins: {} };
  }
}

function writeConfig(data) {
  fs.mkdirSync(DCB_DIR, { recursive: true });
  const tmp = `${MCP_PATH}.${process.pid}.tmp`;
  const payload = { servers: data.servers || [], builtins: data.builtins || {} };
  fs.writeFileSync(tmp, `${JSON.stringify(payload, null, 2)}\n`, {
    encoding: 'utf8',
    mode: 0o600
  });
  fs.renameSync(tmp, MCP_PATH);
}

/* ------------------------------ 内置电脑操作 MCP ------------------------------ */

const BUILTIN_ALIASES = {
  windows: ['windows mcp', 'windows-mcp', 'win mcp', 'window mcp'],
  macos: ['macos computer use', 'mac computer use', 'computer use', 'macos mcp'],
  linux: ['linux desktop mcp', 'linux computer use', 'linux mcp', 'desktop mcp']
};

const COMPUTER_USE_PATTERNS = [
  /windows\s*mcp|windows-mcp|\bwin\s*mcp\b/i,
  /computer[\s-]?use/i,
  /macos\s*mcp|linux\s*(?:desktop\s*mcp|computer\s*use)|linux\s*mcp/i,
  /电脑操作|操作电脑|控制电脑|接管电脑|桌面操作|桌面自动化|控制桌面/,
  /(?:截屏|截图|屏幕截图|抓屏|屏幕捕获|screenshot)/i,
  /(?:鼠标|mouse).{0,8}(?:点击|移动|双击|右键|拖动|滚动)|(?:点击|移动|双击|拖动|滚动).{0,8}(?:鼠标|屏幕)/i,
  /(?:键盘|按键|快捷键).{0,8}(?:输入|敲击|按下|操作)|(?:输入|键入|打字).{0,6}(?:文字|文本|内容)/,
  /模拟.{0,4}(?:按键|键盘|鼠标)/,
  /(?:打开|启动|切换|关闭|最小化|最大化).{0,8}(?:应用|程序|软件|窗口|app)/i,
  /(?:打开|启动).{0,8}(?:浏览器|记事本|计算器|文件管理器|资源管理器|终端)/,
  /(?:点击|双击|右键|拖动|滚动).{0,10}(?:按钮|图标|窗口|屏幕|桌面|输入框)/,
  /(?:读取|写入|复制到|粘贴到).{0,6}剪贴板|剪贴板.{0,6}(?:内容|文字)|clipboard/i
];

function builtinEntry(meta, data = readConfig()) {
  const state = data.builtins?.[meta.key] || {};
  const enabled = Boolean(state.enabled);
  return {
    id: meta.id,
    builtin: true,
    key: meta.key,
    platformKey: meta.key,
    name: meta.name,
    description: meta.description,
    implementation: meta.implementation,
    backend: meta.backend,
    command: '内置',
    args: [],
    cwd: '',
    enabled,
    status: enabled ? 'running' : 'stopped',
    updatedAt: state.updatedAt || null,
    tools: computer.TOOL_NAMES.slice(),
    logs: []
  };
}

function builtinServers(platform = process.platform, data = readConfig()) {
  const meta = computer.platformDescriptor(platform);
  if (!meta || meta.backend === 'unsupported') return [];
  return [builtinEntry(meta, data)];
}

function findBuiltin(id) {
  return computer.platformOfId(id);
}

function setBuiltinEnabled(id, enabled, options = {}) {
  const meta = findBuiltin(id);
  if (!meta) throw new Error('找不到该内置 MCP');
  const data = readConfig();
  const nextEnabled = Boolean(enabled);
  const updatedAt = new Date().toISOString();
  data.builtins = { ...data.builtins, [meta.key]: { enabled: nextEnabled, updatedAt } };
  writeConfig(data);
  const entry = builtinEntry(meta, data);
  notify({
    type: 'status',
    id: meta.id,
    builtin: true,
    enabled: nextEnabled,
    status: nextEnabled ? 'running' : 'stopped',
    auto: Boolean(options.auto)
  });
  return entry;
}

function isBuiltinEnabled(id, platform = process.platform) {
  const meta = findBuiltin(id) || computer.platformDescriptor(platform);
  if (!meta || meta.id !== id) return false;
  const data = readConfig();
  return Boolean(data.builtins?.[meta.key]?.enabled);
}

function looksLikeComputerUseRequest(text) {
  const value = String(text || '').trim();
  if (!value) return false;
  return COMPUTER_USE_PATTERNS.some((pattern) => pattern.test(value));
}

function ensureBuiltinForRequest(text, platform = process.platform) {
  const meta = computer.platformDescriptor(platform);
  if (!meta || meta.backend === 'unsupported') return { enabled: false, auto: false, descriptor: meta };
  const already = isBuiltinEnabled(meta.id, platform);
  if (already) return { enabled: true, auto: false, descriptor: meta };
  if (!looksLikeComputerUseRequest(text)) return { enabled: false, auto: false, descriptor: meta };
  setBuiltinEnabled(meta.id, true, { auto: true });
  return { enabled: true, auto: true, descriptor: meta };
}

function normalizeArgs(raw) {
  if (Array.isArray(raw)) return raw.map((item) => String(item));
  if (typeof raw === 'string' && raw.trim()) {
    const trimmed = raw.trim();
    if (trimmed.startsWith('[')) {
      try {
        const parsed = JSON.parse(trimmed);
        if (Array.isArray(parsed)) return parsed.map((item) => String(item));
      } catch {
        /* fall through */
      }
    }
    return trimmed.split(/\s+/).filter(Boolean);
  }
  return [];
}

function normalizeEnv(raw) {
  if (!raw) return {};
  if (typeof raw === 'string') {
    const env = {};
    raw
      .split('\n')
      .map((line) => line.trim())
      .filter((line) => line && !line.startsWith('#'))
      .forEach((line) => {
        const idx = line.indexOf('=');
        if (idx > 0) env[line.slice(0, idx).trim()] = line.slice(idx + 1).trim();
      });
    return env;
  }
  if (typeof raw === 'object') {
    return Object.fromEntries(Object.entries(raw).map(([k, v]) => [String(k), String(v)]));
  }
  return {};
}

function addServer(input) {
  const name = String(input?.name || '').trim();
  const command = String(input?.command || '').trim();
  if (!name) throw new Error('MCP 名称不能为空');
  if (!command) throw new Error('MCP 启动命令不能为空');

  const data = readConfig();
  const record = {
    name,
    command,
    args: normalizeArgs(input.args),
    env: normalizeEnv(input.env),
    cwd: String(input.cwd || '').trim(),
    enabled: true,
    updatedAt: new Date().toISOString()
  };

  const existing = data.servers.find((server) => server.name.toLowerCase() === name.toLowerCase());
  if (existing) {
    Object.assign(existing, record);
    writeConfig(data);
    return existing;
  }

  const server = {
    id: `mcp_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 6)}`,
    ...record,
    createdAt: record.updatedAt
  };
  data.servers.push(server);
  writeConfig(data);
  return server;
}

function removeServer(id) {
  if (findBuiltin(id)) throw new Error('内置 MCP 不能删除，只能取消勾选');
  stopServer(id);
  const data = readConfig();
  data.servers = data.servers.filter((server) => server.id !== id);
  writeConfig(data);
  processes.delete(id);
  return true;
}

function statusOf(id, platform = process.platform) {
  const meta = findBuiltin(id);
  if (meta) {
    const data = readConfig();
    const enabled = Boolean(data.builtins?.[meta.key]?.enabled);
    return {
      status: enabled ? 'running' : 'stopped',
      builtin: true,
      enabled,
      logs: []
    };
  }
  const entry = processes.get(id);
  if (!entry) return { status: 'stopped', logs: [] };
  return {
    status: entry.status,
    pid: entry.child?.pid || null,
    startedAt: entry.startedAt || null,
    exitCode: entry.exitCode ?? null,
    error: entry.error || '',
    logs: entry.logs.slice(-120)
  };
}

function listServers(platform = process.platform) {
  const data = readConfig();
  const builtins = builtinServers(platform, data);
  return [...builtins, ...data.servers.map((server) => ({ ...server, ...statusOf(server.id, platform) }))];
}

function pushLog(entry, stream, text) {
  const lines = String(text).split(/\r?\n/).filter((line, index, arr) => line || index < arr.length - 1);
  for (const line of lines) {
    entry.logs.push({ stream, text: line, at: Date.now() });
  }
  if (entry.logs.length > MAX_LOGS) entry.logs.splice(0, entry.logs.length - MAX_LOGS);
  notify({ type: 'log', id: entry.id, stream, text: String(text) });
}

function startServer(id) {
  if (findBuiltin(id)) {
    const entry = setBuiltinEnabled(id, true);
    return { ok: true, status: 'running', builtin: true, enabled: entry.enabled };
  }
  const data = readConfig();
  const server = data.servers.find((item) => item.id === id);
  if (!server) throw new Error('找不到该 MCP server');

  const existing = processes.get(id);
  if (existing?.status === 'running' && existing.child && !existing.child.killed) {
    return { ok: true, status: 'running', pid: existing.child.pid };
  }

  const env = { ...process.env, ...(server.env || {}) };
  let child;
  try {
    child = spawn(server.command, server.args || [], {
      cwd: server.cwd || DCB_DIR,
      env,
      shell: true,
      windowsHide: true,
      stdio: ['pipe', 'pipe', 'pipe']
    });
  } catch (err) {
    throw new Error(`无法启动 MCP server：${err.message}`);
  }

  const entry = {
    id,
    child,
    status: 'running',
    logs: [],
    startedAt: Date.now(),
    exitCode: null,
    error: ''
  };
  processes.set(id, entry);
  child.stdout?.on('data', (chunk) => pushLog(entry, 'stdout', chunk.toString('utf8')));
  child.stderr?.on('data', (chunk) => pushLog(entry, 'stderr', chunk.toString('utf8')));
  child.on('error', (err) => {
    entry.status = 'error';
    entry.error = err.message;
    notify({ type: 'status', id, status: 'error', error: err.message });
  });
  child.on('exit', (code, signal) => {
    const wasStopping = entry.status === 'stopping';
    entry.status = wasStopping || code === 0 ? 'stopped' : 'error';
    entry.exitCode = code;
    if (!wasStopping && code !== 0 && code !== null) {
      entry.error = `进程退出，code=${code}${signal ? `, signal=${signal}` : ''}`;
    }
    notify({ type: 'status', id, status: entry.status, code, signal });
  });

  notify({ type: 'status', id, status: 'running', pid: child.pid });
  return { ok: true, status: 'running', pid: child.pid };
}

function stopServer(id) {
  if (findBuiltin(id)) {
    setBuiltinEnabled(id, false);
    return true;
  }
  const entry = processes.get(id);
  if (!entry?.child) return false;
  const pid = entry.child.pid;
  entry.status = 'stopping';
  notify({ type: 'status', id, status: 'stopping' });

  if (process.platform === 'win32' && pid) {
    execFile('taskkill', ['/pid', String(pid), '/T', '/F'], () => {});
  } else {
    try {
      entry.child.kill('SIGTERM');
    } catch {
      /* ignore */
    }
    setTimeout(() => {
      try {
        if (entry.child && !entry.child.killed) entry.child.kill('SIGKILL');
      } catch {
        /* ignore */
      }
    }, 3000).unref?.();
  }
  return true;
}

function killAll() {
  for (const id of processes.keys()) stopServer(id);
}

module.exports = {
  MCP_PATH,
  readConfig,
  addServer,
  removeServer,
  listServers,
  startServer,
  stopServer,
  setNotifier,
  killAll,
  statusOf,
  setBuiltinEnabled,
  isBuiltinEnabled,
  looksLikeComputerUseRequest,
  ensureBuiltinForRequest,
  builtinEntry,
  BUILTIN_ALIASES
};
