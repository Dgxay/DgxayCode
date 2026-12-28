'use strict';

const fs = require('fs');
const fsp = require('fs/promises');
const path = require('path');
const os = require('os');
const { exec } = require('child_process');
const { productName, version } = require('../../package.json');
const computer = require('./computer');
const sandbox = require('./sandbox');

const MAX_READ = 120000;
const MAX_OUTPUT = 24000;

function define(name, description, properties, required = []) {
  return { type:'function', function:{ name, description,
    parameters:{type:'object', properties, required, additionalProperties:false} } };
}

const DEFINITIONS = {
  code_graph: define('code_graph','Analyze JS/TS AST for imports, functions and call edges by symbol or file.',{query:{type:'string'}}),
  recall_memory: define('recall_memory','Expand workspace activity, newest page is 0.',{page:{type:'integer',minimum:0}}),
  flash_esp32: define('flash_esp32','Write binary segments to selected physical ESP32 only on explicit request.', {
    images:{type:'array',items:{type:'object',properties:{path:{type:'string'},offset:{type:'string'}},required:['path','offset'],additionalProperties:false}}
  },['images']),
  list_directory: {
    type: 'function',
    function: {
      name: 'list_directory',
      description:
        'List files and folders inside a directory. Use it to understand the workspace before reading or editing files.',
      parameters: {
        type: 'object',
        properties: {
          path: { type: 'string', description: 'Directory path, absolute or relative to the workspace. Defaults to workspace root.' },
          depth: { type: 'integer', description: 'How deep to recurse, 1-3. Default 1.' }
        },
        additionalProperties: false
      }
    }
  },
  read_file: {
    type: 'function',
    function: {
      name: 'read_file',
      description: 'Read the text content of a file. Always read a file before modifying it.',
      parameters: {
        type: 'object',
        properties: {
          path: { type: 'string', description: 'File path, absolute or relative to the workspace.' }
        },
        required: ['path'],
        additionalProperties: false
      }
    }
  },
  write_file: {
    type: 'function',
    function: {
      name: 'write_file',
      description:
        'Create or overwrite a file with the given content. Parent folders are created automatically. Generated files must stay inside the workspace.',
      parameters: {
        type: 'object',
        properties: {
          path: { type: 'string', description: 'Target file path, preferably relative to the workspace.' },
          content: { type: 'string', description: 'Full file content to write.' }
        },
        required: ['path', 'content'],
        additionalProperties: false
      }
    }
  },
  create_directory: {
    type: 'function',
    function: {
      name: 'create_directory',
      description: 'Create a folder (including missing parents) inside the workspace.',
      parameters: {
        type: 'object',
        properties: { path: { type: 'string', description: 'Folder path.' } },
        required: ['path'],
        additionalProperties: false
      }
    }
  },
  delete_path: {
    type: 'function',
    function: {
      name: 'delete_path',
      description: 'Delete a file or folder. Use with care and only when the user asked for it.',
      parameters: {
        type: 'object',
        properties: { path: { type: 'string', description: 'Path to delete.' } },
        required: ['path'],
        additionalProperties: false
      }
    }
  },
  run_command: {
    type: 'function',
    function: {
      name: 'run_command',
      description:
        'Run a shell command and return stdout/stderr. In sandbox permission it runs inside the isolated Linux sandbox (WSL / Fedora VM) work directory; in normal and auto-review modes it runs on the user machine and must be approved first.',
      parameters: {
        type: 'object',
        properties: {
          command: { type: 'string', description: 'Command line to execute.' },
          cwd: { type: 'string', description: 'Working directory, defaults to the workspace.' }
        },
        required: ['command'],
        additionalProperties: false
      }
    }
  },
  install_mcp_server: {
    type: 'function',
    function: {
      name: 'install_mcp_server',
      description:
        'Install an MCP server into DgxayCode by saving its startup command to ~/.dcb/mcp.json. The user can start it later from Settings → MCP.',
      parameters: {
        type: 'object',
        properties: {
          name: { type: 'string', description: 'Display name for the MCP server.' },
          command: { type: 'string', description: 'Executable used to start the server, e.g. npx or uvx.' },
          args: { type: 'array', items: { type: 'string' }, description: 'Command arguments.' },
          env: { type: 'object', additionalProperties: { type: 'string' }, description: 'Extra environment variables.' },
          cwd: { type: 'string', description: 'Optional working directory.' }
        },
        required: ['name', 'command'],
        additionalProperties: false
      }
    }
  },
  fetch_url: {
    type: 'function',
    function: {
      name: 'fetch_url',
      description:
        'Fetch a URL over HTTP(S) and return the response body as text. In normal mode the user reviews the request before it runs.',
      parameters: {
        type: 'object',
        properties: {
          url: { type: 'string', description: 'Absolute http(s) URL.' },
          method: { type: 'string', enum: ['GET', 'POST', 'PUT', 'PATCH', 'DELETE'], description: 'HTTP method, default GET.' },
          body: { type: 'string', description: 'Optional request body (JSON or raw text).' }
        },
        required: ['url'],
        additionalProperties: false
      }
    }
  }
};

const COMPUTER_DEFS = Object.fromEntries(computer.definitions().map((item) => [item.function.name, item]));
const COMPUTER_TOOLS = new Set(computer.TOOL_NAMES);
const ALL_BASE_TOOLS = Object.keys(DEFINITIONS);
const ALL_TOOLS = [...ALL_BASE_TOOLS, ...computer.TOOL_NAMES];

const SANDBOX_TOOLS = ALL_BASE_TOOLS.filter((name) => name !== 'install_mcp_server');

const PERMISSION_TOOLS = {
  none: ['list_directory', 'read_file', 'code_graph'],
  // 普通权限与自动审查都拥有全部能力，区别在授权流程由 main.js 决定
  normal: ALL_TOOLS,
  auto: ALL_TOOLS,
  // 沙盒模式只在隔离的 Linux 环境内执行文件/命令/联网工具，不暴露宿主机桌面与 MCP 安装能力
  sandbox: SANDBOX_TOOLS,
  full: ALL_TOOLS
};

function toolsFor(permission, { computerEnabled = false, espTarget = null } = {}) {
  const names = PERMISSION_TOOLS[permission] || PERMISSION_TOOLS.none;
  return names
    .filter(name => name !== 'flash_esp32' || espTarget)
    .filter((name) => computerEnabled || !COMPUTER_TOOLS.has(name))
    .map((name) => COMPUTER_DEFS[name] || DEFINITIONS[name])
    .filter(Boolean);
}

function sameOrInside(root, target) {
  if (!root) return false;
  const rel = path.relative(root.toLowerCase(), target.toLowerCase());
  return rel === '' || (!rel.startsWith('..') && !path.isAbsolute(rel));
}

function resolveTarget(input, workspace) {
  const raw = String(input || '').trim();
  if (!raw) throw new Error('缺少路径参数');
  const base = workspace || os.homedir();
  return path.normalize(path.isAbsolute(raw) ? raw : path.resolve(base, raw));
}

function displayPath(abs, workspace) {
  if (workspace && sameOrInside(workspace, abs)) {
    const rel = path.relative(workspace, abs) || '.';
    return rel.split(path.sep).join('/');
  }
  return abs;
}

function assertReadable(target, ctx) {
  if (ctx.permission === 'none') {
    if (!ctx.workspace) throw new Error('当前为无权限模式且未选择工作空间，无法读取文件');
    if (!sameOrInside(ctx.workspace, target)) {
      throw new Error('无权限模式仅允许读取工作空间内的文件');
    }
  }
}

function assertWritable(target, ctx) {
  if (ctx.permission === 'none') throw new Error('当前为无权限模式，禁止修改文件');
  const roots = [
    path.parse(target).root,
    os.homedir(),
    ctx.workspace || ''
  ].filter(Boolean);
  for (const root of roots) {
    if (path.normalize(target).toLowerCase() === path.normalize(root).toLowerCase()) {
      throw new Error('拒绝对根目录执行删除或写入操作');
    }
  }
}

async function walkTree(dir, depth, prefix, acc, limit) {
  if (acc.length >= limit) return;
  let entries = [];
  try {
    entries = await fsp.readdir(dir, { withFileTypes: true });
  } catch (err) {
    acc.push(`${prefix}[无法读取: ${err.code || err.message}]`);
    return;
  }
  entries.sort((a, b) => Number(b.isDirectory()) - Number(a.isDirectory()) || a.name.localeCompare(b.name));
  const visible = entries.filter((e) => !e.name.startsWith('.') || e.name === '.dcb').slice(0, 80);
  for (const entry of visible) {
    if (acc.length >= limit) {
      acc.push(`${prefix}... (已截断)`);
      return;
    }
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      acc.push(`${prefix}${entry.name}/`);
      if (depth > 1) {
        await walkTree(full, depth - 1, `${prefix}  `, acc, limit);
      }
    } else {
      let size = 0;
      try {
        size = (await fsp.stat(full)).size;
      } catch {
        /* ignore */
      }
      acc.push(`${prefix}${entry.name}  (${size} B)`);
    }
  }
}

function truncate(text, limit) {
  if (text.length <= limit) return text;
  return `${text.slice(0, limit)}\n\n... (输出已截断，共 ${text.length} 字符)`;
}

async function executeSandbox(name, args, ctx) {
  const input = args && typeof args === 'object' && !Array.isArray(args) ? args : {};
  const workspace = ctx.workspace || '';
  if (!sandbox.isPrepared()) await sandbox.ensureReady();
  const tracker = ctx.sandboxTracker || sandbox.createTracker();
  const command = name === 'run_command' ? String(input.command || '') : '';
  sandbox.recordOperation(tracker, { name, args: input, command });
  const verdict = sandbox.classifyOperation({ name, args: input, command, tracker });
  if (verdict.violation) {
    let deleted = [];
    if (verdict.violation.type === 'exploit') {
      deleted = await sandbox.purgeExploitFiles({ command, tracker, workspace });
    }
    throw sandbox.buildViolation(verdict.violation.type, verdict.violation.reason, {
      deleted,
      command,
      details: { tool: name }
    });
  }
  let asRoot = false;
  if (verdict.root) {
    if (verdict.root.type === 'switch') {
      throw new Error(`沙盒内禁止切换 root 权限：${verdict.root.reason}`);
    }
    if (typeof ctx.requestApproval !== 'function') {
      throw new Error('沙盒 root 权限请求缺少自动审查/确认回调，已阻止该操作');
    }
    const approved = await ctx.requestApproval({ name, args: input, command, root: true });
    if (!approved) throw new Error('root 权限请求未通过自动审查或用户确认，已阻止该操作，请勿重试');
    asRoot = true;
  }
  const flush = async () => {
    if (typeof ctx.flushSandbox === 'function') await ctx.flushSandbox();
  };

  switch (name) {
    case 'list_directory':
      return sandbox.listDirectory(input.path || '.', workspace, input.depth);
    case 'read_file':
      return sandbox.readFile(input.path, workspace);
    case 'write_file': {
      const content = typeof input.content === 'string' ? input.content : String(input.content ?? '');
      const result = await sandbox.writeFile(input.path, content, workspace);
      await flush();
      const hostPath = path.join(path.resolve(workspace || '.'), result.rel);
      ctx.onFile?.({ action: result.action, path: hostPath, display: result.rel, bytes: result.bytes });
      return `已${result.action === 'created' ? '创建' : '更新'}文件 ${result.rel}（${result.bytes} 字节）`;
    }
    case 'create_directory': {
      const result = await sandbox.createDirectory(input.path, workspace);
      await flush();
      return `已创建文件夹 ${result.rel}`;
    }
    case 'delete_path': {
      const result = await sandbox.deletePath(input.path, workspace);
      await flush();
      const hostPath = path.join(path.resolve(workspace || '.'), result.rel);
      ctx.onFile?.({ action: 'deleted', path: hostPath, display: result.rel, bytes: 0 });
      return `已删除 ${result.rel}`;
    }
    case 'run_command': {
      const result = await sandbox.runCommand(input.command, {
        workspace,
        cwdArg: input.cwd || '',
        asRoot,
        timeout: 180000
      });
      await flush();
      ctx.onExit?.(result.code);
      return result.output;
    }
    case 'fetch_url':
      return sandbox.fetchUrl(input);
    default:
      throw new Error(`沙盒模式不支持工具：${name}`);
  }
}

async function execute(name, args, ctx) {
  const permission = ctx.permission || 'none';
  if (permission === 'sandbox') {
    if (COMPUTER_TOOLS.has(name)) {
      throw sandbox.buildViolation('escape', '沙盒模式禁止调用宿主机电脑操作工具');
    }
    if (name === 'install_mcp_server') {
      throw new Error('沙盒模式下禁止修改宿主机的 MCP 配置');
    }
  }
  const allowed = PERMISSION_TOOLS[permission] || [];
  if (!allowed.includes(name)) {
    throw new Error(`当前权限模式（${permission}）不允许调用工具 ${name}`);
  }
  const workspace = ctx.workspace || '';
  if (['flash_esp32','code_graph','recall_memory'].includes(name) && !workspace) throw Error('请先选择工作区');
  if (name === 'flash_esp32') return require('./esp').flash(args,ctx);
  if (permission === 'sandbox' && !['code_graph','recall_memory'].includes(name)) {
    return executeSandbox(name, args, ctx);
  }

  const isComputerTool = COMPUTER_TOOLS.has(name);
  if (isComputerTool && !ctx.computerEnabled) {
    throw new Error('内置电脑操作 MCP 未启用，请先在 设置 → MCP 勾选对应 MCP，或在请求中明确要求使用该功能');
  }

  if (permission === 'normal' || permission === 'auto') {
    if (typeof ctx.requestApproval !== 'function') {
      throw new Error('当前权限缺少授权回调，已阻止该操作');
    }
    const approved = await ctx.requestApproval({ name, args });
    if (!approved) throw new Error('用户拒绝了该操作，请勿重试');
  }

  if (name === 'code_graph') return require('./graph')(workspace,args.query);
  if (name === 'recall_memory') return JSON.stringify(await require('./memory').recent(workspace,args.page));

  if (isComputerTool) {
    return computer.execute(name, args, ctx);
  }

  switch (name) {
    case 'list_directory': {
      const target = resolveTarget(args.path || '.', workspace);
      assertReadable(target, ctx);
      const stat = await fsp.stat(target);
      if (!stat.isDirectory()) throw new Error(`${displayPath(target, workspace)} 不是文件夹`);
      const acc = [`${displayPath(target, workspace)}/`];
      await walkTree(target, Math.min(Math.max(Number(args.depth) || 1, 1), 3), '  ', acc, 200);
      return acc.join('\n');
    }
    case 'read_file': {
      const target = resolveTarget(args.path, workspace);
      assertReadable(target, ctx);
      const stat = await fsp.stat(target);
      if (stat.isDirectory()) throw new Error('该路径是文件夹，请使用 list_directory');
      if (stat.size > 2 * 1024 * 1024) throw new Error('文件过大（>2MB），请使用终端命令处理');
      const content = await fsp.readFile(target, 'utf8');
      return `文件：${displayPath(target, workspace)}\n\n${truncate(content, MAX_READ)}`;
    }
    case 'write_file': {
      const target = resolveTarget(args.path, workspace);
      assertWritable(target, ctx);
      const content = typeof args.content === 'string' ? args.content : String(args.content ?? '');
      await fsp.mkdir(path.dirname(target), { recursive: true });
      let action = 'created';
      try {
        await fsp.access(target);
        action = 'updated';
      } catch {
        /* new file */
      }
      await fsp.writeFile(target, content, 'utf8');
      const bytes = Buffer.byteLength(content, 'utf8');
      ctx.onFile?.({ action, path: target, display: displayPath(target, workspace), bytes });
      return `已${action === 'created' ? '创建' : '更新'}文件 ${displayPath(target, workspace)}（${bytes} 字节）`;
    }
    case 'create_directory': {
      const target = resolveTarget(args.path, workspace);
      assertWritable(target, ctx);
      await fsp.mkdir(target, { recursive: true });
      return `已创建文件夹 ${displayPath(target, workspace)}`;
    }
    case 'delete_path': {
      const target = resolveTarget(args.path, workspace);
      assertWritable(target, ctx);
      const stat = await fsp.stat(target);
      await fsp.rm(target, { recursive: stat.isDirectory(), force: false });
      ctx.onFile?.({ action: 'deleted', path: target, display: displayPath(target, workspace), bytes: 0 });
      return `已删除 ${displayPath(target, workspace)}`;
    }
    case 'run_command': {
      const cwd = args.cwd ? resolveTarget(args.cwd, workspace) : workspace || os.homedir();
      const safeCwd = fs.existsSync(cwd) ? cwd : os.homedir();
      return await new Promise((resolve) => {
        exec(
          String(args.command || ''),
          { cwd: safeCwd, timeout: 180000, maxBuffer: 8 * 1024 * 1024, windowsHide: true, shell: true },
          (err, stdout, stderr) => {
            ctx.onExit?.(err ? err.code || -1 : 0);
            const parts = [`$ ${args.command}`];
            if (stdout) parts.push(stdout.trim());
            if (stderr) parts.push(`[stderr]\n${stderr.trim()}`);
            if (err) parts.push(`[exit] code=${err.code ?? 'unknown'} ${err.killed ? '(超时或终止)' : ''}`);
            if (!stdout && !stderr && !err) parts.push('(无输出)');
            resolve(truncate(parts.join('\n\n'), MAX_OUTPUT));
          }
        );
      });
    }
    case 'fetch_url': {
      const url = String(args.url || '');
      let parsed;
      try {
        parsed = new URL(url);
      } catch {
        throw new Error('URL 格式不正确');
      }
      if (!/^https?:$/.test(parsed.protocol)) throw new Error('仅支持 http/https 协议');
      const controller = new AbortController();
      const timer = setTimeout(() => controller.abort(), 30000);
      try {
        const res = await fetch(url, {
          method: (args.method || 'GET').toUpperCase(),
          headers: { 'User-Agent': `Mozilla/5.0 ${productName}/${version}`, ...(args.body ? { 'Content-Type': 'application/json' } : {}) },
          body: args.body || undefined,
          signal: controller.signal
        });
        const text = await res.text();
        const contentType = res.headers.get('content-type') || '';
        return truncate(`HTTP ${res.status} ${res.statusText}\ncontent-type: ${contentType}\n\n${text}`, MAX_OUTPUT);
      } finally {
        clearTimeout(timer);
      }
    }
    case 'install_mcp_server': {
      const mcp = require('./mcp');
      const server = mcp.addServer({
        name: args.name,
        command: args.command,
        args: args.args,
        env: args.env,
        cwd: args.cwd
      });
      return `已安装 MCP server「${server.name}」（启动命令：${server.command} ${(server.args || []).join(' ')}）。请前往 设置 → MCP 点击启动。`;
    }
    default:
      throw new Error(`未知工具：${name}`);
  }
}

module.exports = { toolsFor, execute, PERMISSION_TOOLS, DEFINITIONS, COMPUTER_TOOLS };
