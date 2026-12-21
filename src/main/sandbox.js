'use strict';

/**
 * 沙盒模式后端。
 *
 * - win32：使用 WSL（优先使用名为 DgxayCode-Sandbox 的发行版，否则使用默认发行版），
 *   以非 root 用户在 $HOME/dgxay-workspace 中执行；任何 root 请求都不得切换身份，只能作为单次 root 操作审查后执行。
 * - darwin / linux：自动下载最新版 Fedora Server Cloud 镜像，用 QEMU 创建并启动虚拟机（cloud-init 创建 sandbox 用户、
 *   启用 dnf-automatic.timer 自动更新），通过 SSH 在 /home/sandbox/dgxay-workspace 中执行。
 *
 * 该模块同时负责沙盒内操作的策略识别（/mnt、/media、root、网络提权漏洞脚本、沙盒逃逸）以及宿主机工作空间与
 * 沙盒工作空间之间的同步。AI 的工具调用全部经由这里执行，不会直接落到宿主机。
 *
 * 仅用于开发/自动化测试：设置 DCB_SANDBOX_SIMULATE=1 时使用本机目录与 bash 模拟沙盒环境。
 */

const fs = require('fs');
const fsp = require('fs/promises');
const path = require('path');
const os = require('os');
const http = require('http');
const https = require('https');
const zlib = require('zlib');
const { pipeline } = require('stream/promises');
const { spawn, spawnSync } = require('child_process');
const { productName, version } = require('../../package.json');
const { DCB_DIR } = require('./config');

const SANDBOX_DIR = path.join(DCB_DIR, 'sandbox');
const STATE_PATH = path.join(SANDBOX_DIR, 'state.json');
const SIM_DIR = path.join(DCB_DIR, 'sandbox-sim');
const SIM_WS = path.join(SIM_DIR, 'workspace');

const WSL_DEDICATED_DISTRO = 'DgxayCode-Sandbox';
const WSL_SANDBOX_USER = 'dgxay';
const WSL_WS_NAME = 'dgxay-workspace';
const WSL_FEDORA_REPO_ARCH = process.arch === 'arm64' ? 'aarch64' : 'x86_64';
const WSL_INSTALL_DIR = path.join(SANDBOX_DIR, 'wsl');
const WSL_ROOT_DIR = path.join(WSL_INSTALL_DIR, WSL_DEDICATED_DISTRO);
const WSL_IMAGES_DIR = path.join(WSL_INSTALL_DIR, 'images');
const WSL_AUTOMATIC_CONF = [
  '[commands]',
  'upgrade_type = default',
  'download_updates = yes',
  'apply_updates = yes',
  '[emitter]',
  'emit_via = motd'
].join('\n');
const VM_WORKSPACE = '/home/sandbox/dgxay-workspace';
const VM_DIR = path.join(SANDBOX_DIR, 'fedora-vm');
const VM_DISK = path.join(VM_DIR, 'disk.qcow2');
const VM_SEED = path.join(VM_DIR, 'seed.iso');
const VM_PID = path.join(VM_DIR, 'qemu.pid');
const VM_LOG = path.join(VM_DIR, 'qemu.log');
const VM_SSH_KEY = path.join(SANDBOX_DIR, 'id_ed25519');
const VM_PORT = Number(process.env.DCB_SANDBOX_VM_PORT || 22222);
const VM_MEMORY = Number(process.env.DCB_SANDBOX_VM_MEMORY || 4096);
const VM_CPUS = Number(process.env.DCB_SANDBOX_VM_CPUS || 2);

const MAX_OUTPUT = 24000;
const FILE_LIMIT = 2 * 1024 * 1024;
const CMD_TIMEOUT = 180000;

let notifier = null;
let lastProgress = { stage: 'idle', message: '' };
let syncedWorkspace = '';

function isSim() {
  return process.env.DCB_SANDBOX_SIMULATE === '1' || process.env.DCB_SANDBOX_SIMULATE === 'local';
}

function setNotifier(fn) {
  notifier = typeof fn === 'function' ? fn : null;
}

function notify(payload) {
  const event = { ...payload, at: Date.now() };
  if (event.type === 'progress') lastProgress = { stage: event.stage || 'progress', message: event.message || '', percent: event.percent ?? null };
  try {
    notifier?.(event);
  } catch {
    /* ignore */
  }
}

function progress(stage, message, percent = null) {
  lastProgress = { stage, message, percent };
  notify({ type: 'progress', stage, message, percent });
}

/* ------------------------------ 基础工具 ------------------------------ */

function shq(value) {
  return `'${String(value ?? '').replace(/'/g, `'\\''`)}'`;
}

function decodeBuffer(buf) {
  if (!buf || !buf.length) return '';
  let zeros = 0;
  const sample = Math.min(buf.length, 600);
  for (let i = 1; i < sample; i += 2) if (buf[i] === 0) zeros += 1;
  if (zeros > 20) return buf.toString('utf16le').replace(/^\uFEFF/, '');
  return buf.toString('utf8');
}

function killChild(child) {
  if (!child || !child.pid) return;
  try {
    if (process.platform === 'win32') {
      const killer = spawn('taskkill', ['/pid', String(child.pid), '/T', '/F'], { windowsHide: true, stdio: 'ignore' });
      killer.on('error', () => {});
      return;
    }
    child.kill('SIGKILL');
  } catch {
    /* ignore */
  }
}

function runProcess(command, args, options = {}) {
  const { input = null, timeout = 20000, cwd, env, maxBuffer = 8 * 1024 * 1024 } = options;
  return new Promise((resolve) => {
    let child;
    try {
      child = spawn(command, args, {
        cwd,
        env: env || process.env,
        windowsHide: true,
        stdio: ['pipe', 'pipe', 'pipe']
      });
    } catch (err) {
      resolve({ code: -1, stdout: '', stderr: err.message, error: err });
      return;
    }
    const out = [];
    const errBuf = [];
    let outLen = 0;
    let errLen = 0;
    let settled = false;
    const finish = (code, extra = {}) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve({ code, stdout: decodeBuffer(Buffer.concat(out)), stderr: decodeBuffer(Buffer.concat(errBuf)), ...extra });
    };
    const timer = setTimeout(() => {
      killChild(child);
      finish(-1, { timedOut: true, stderr: '操作超时' });
    }, Math.max(1000, timeout));

    child.stdout?.on('data', (chunk) => {
      if (outLen < maxBuffer) {
        out.push(chunk);
        outLen += chunk.length;
      }
    });
    child.stderr?.on('data', (chunk) => {
      if (errLen < maxBuffer) {
        errBuf.push(chunk);
        errLen += chunk.length;
      }
    });
    child.on('error', (err) => {
      errBuf.push(Buffer.from(err.message));
      finish(-1, { error: err });
    });
    child.on('close', (code) => finish(Number.isInteger(code) ? code : -1));

    if (input != null) {
      child.stdin?.on('error', () => {});
      child.stdin?.end(input);
    } else {
      child.stdin?.end();
    }
  });
}

async function which(binary) {
  const res = await runProcess(process.platform === 'win32' ? 'where' : 'which', [binary], { timeout: 5000 });
  return res.code === 0 && res.stdout.trim().split(/\r?\n/)[0]?.trim();
}

function ensureSandboxDir() {
  fs.mkdirSync(SANDBOX_DIR, { recursive: true, mode: 0o700 });
}

function defaultState() {
  return {
    platform: process.platform,
    wsl: { distro: '', user: '', workspaceDir: '', prepared: false, preparedAt: null, autoUpdate: false, fedoraVersion: '', installedAt: null, source: '' },
    vm: { version: '', arch: '', imageUrl: '', createdAt: null, port: VM_PORT, pid: null, users: [], depsReady: false },
    sim: { prepared: false },
    updatedAt: null
  };
}

function readState() {
  try {
    if (!fs.existsSync(STATE_PATH)) return defaultState();
    const parsed = JSON.parse(fs.readFileSync(STATE_PATH, 'utf8'));
    const base = defaultState();
    return {
      ...base,
      ...parsed,
      wsl: { ...base.wsl, ...(parsed.wsl || {}) },
      vm: { ...base.vm, ...(parsed.vm || {}) },
      sim: { ...base.sim, ...(parsed.sim || {}) }
    };
  } catch {
    return defaultState();
  }
}

function writeState(patch) {
  ensureSandboxDir();
  const current = readState();
  const next = {
    ...current,
    ...patch,
    platform: process.platform,
    updatedAt: new Date().toISOString()
  };
  const tmp = `${STATE_PATH}.${process.pid}.tmp`;
  fs.writeFileSync(tmp, `${JSON.stringify(next, null, 2)}\n`, { encoding: 'utf8', mode: 0o600 });
  fs.renameSync(tmp, STATE_PATH);
  return next;
}

function pidAlive(pid) {
  if (!pid) return false;
  try {
    process.kill(Number(pid), 0);
    return true;
  } catch {
    return false;
  }
}

/* ------------------------------ 前置检查 ------------------------------ */

async function probeVirtualization(platform = process.platform) {
  if (isSim()) {
    if (process.env.DCB_SANDBOX_SIM_PREREQ === 'virt') {
      return { ok: false, label: '虚拟化', detail: 'BIOS/UEFI 虚拟化未开启（模拟）' };
    }
    return { ok: true, label: '虚拟化', detail: '已开启（模拟环境）' };
  }
  if (platform === 'win32') {
    const ps =
      "$cs=Get-CimInstance Win32_ComputerSystem; $cpu=Get-CimInstance Win32_Processor | Select-Object -First 1; " +
      "Write-Output ('HYPERVISOR=' + [int][bool]$cs.HypervisorPresent); Write-Output ('VTF=' + [int][bool]$cpu.VirtualizationFirmwareEnabled)";
    const res = await runProcess('powershell.exe', ['-NoProfile', '-NonInteractive', '-Command', ps], { timeout: 25000 });
    if (res.code !== 0) {
      // 无法查询时再用 systeminfo 兜底
      const info = await runProcess('systeminfo', [], { timeout: 30000 });
      const text = `${res.stdout}\n${res.stderr}\n${info.stdout}`;
      const ok = /已检测到虚拟机监控程序|A hypervisor has been detected/i.test(text);
      return { ok, label: '虚拟化', detail: ok ? '已检测到 Hyper-V 虚拟化' : '无法确认虚拟化状态，请在任务管理器「性能 → CPU」确认虚拟化已开启' };
    }
    const hyper = /HYPERVISOR=1/.test(res.stdout);
    const vtf = /VTF=1/.test(res.stdout);
    const ok = hyper || vtf;
    return {
      ok,
      label: '虚拟化',
      detail: ok
        ? hyper
          ? '已检测到虚拟化监控程序（Hyper-V / WSL2 可用）'
          : 'BIOS/UEFI 虚拟化已开启'
        : '虚拟化未开启：请在 BIOS/UEFI 中启用 Intel VT-x / AMD-V，并开启 Windows「虚拟机平台」功能'
    };
  }
  if (platform === 'darwin') {
    const res = await runProcess('sysctl', ['-n', 'kern.hv_support'], { timeout: 5000 });
    const ok = res.code === 0 && res.stdout.trim() === '1';
    return {
      ok,
      label: '虚拟化',
      detail: ok ? 'Hypervisor.framework 可用' : '虚拟化不可用（需要支持 Hypervisor.framework 的 Mac）'
    };
  }
  if (platform === 'linux') {
    let ok = false;
    try {
      fs.accessSync('/dev/kvm', fs.constants.R_OK | fs.constants.W_OK);
      ok = true;
    } catch {
      ok = false;
    }
    return {
      ok,
      label: '虚拟化',
      detail: ok ? '/dev/kvm 可用' : '虚拟化未开启：请确认 BIOS 已开启 VT-x / AMD-V 且已加载 kvm 模块'
    };
  }
  return { ok: false, label: '虚拟化', detail: '当前平台不支持虚拟化检测' };
}

function parseWslDistros(text) {
  return String(text || '')
    .split(/\r?\n/)
    .map((line) => line.replace(/\0/g, '').trim())
    .filter((line) => line && !/^(Windows Subsystem for Linux|适用于 Linux 的 Windows 子系统)/i.test(line))
    .filter((line) => !/no installed distributions|没有安装的分发版/i.test(line));
}

function parseWslDefaultFromVerbose(text) {
  for (const raw of String(text || '').split(/\r?\n/)) {
    const line = raw.replace(/\0/g, '').trim();
    const match = line.match(/^\*\s*([^\s]+)/);
    if (match) return match[1].trim();
  }
  return '';
}

async function probeWsl() {
  if (isSim()) {
    const mode = process.env.DCB_SANDBOX_SIM_PREREQ;
    if (mode === 'wsl') {
      return {
        ok: false, featureOk: false, label: 'WSL', detail: 'WSL 未启用（模拟）',
        distro: '', distros: [], defaultDistro: '', needsInstall: false, needsDefault: false, source: ''
      };
    }
    if (mode === 'wsl-empty' || mode === 'wsl-nodefault') {
      const saved = readState().wsl || {};
      if (saved.distro === WSL_DEDICATED_DISTRO && saved.fedoraVersion && saved.autoUpdate) {
        return {
          ok: true, featureOk: true, label: 'WSL',
          detail: `WSL 已启用（发行版：${WSL_DEDICATED_DISTRO} · Fedora ${saved.fedoraVersion} · 自动更新已开启，模拟）`,
          distro: WSL_DEDICATED_DISTRO, distros: [WSL_DEDICATED_DISTRO], defaultDistro: WSL_DEDICATED_DISTRO,
          needsInstall: false, needsDefault: false, source: 'fedora'
        };
      }
      const existing = mode === 'wsl-nodefault' ? ['Ubuntu'] : [];
      return {
        ok: true, featureOk: true, label: 'WSL',
        detail: 'WSL 已启用；未选择默认 WSL 发行版，将自动安装最新版 Fedora 并开启自动更新（模拟）',
        distro: WSL_DEDICATED_DISTRO, distros: existing, defaultDistro: '',
        needsInstall: true, needsDefault: true, source: 'fedora'
      };
    }
    return {
      ok: true, featureOk: true, label: 'WSL', detail: 'WSL 已启用（模拟环境）',
      distro: 'sim', distros: ['sim'], defaultDistro: 'sim',
      needsInstall: false, needsDefault: false, source: 'existing'
    };
  }
  if (process.platform !== 'win32') {
    return {
      ok: false, featureOk: false, label: 'WSL', detail: '仅 Windows 需要 WSL',
      distro: '', distros: [], defaultDistro: '', needsInstall: false, needsDefault: false, source: ''
    };
  }
  const status = await runProcess('wsl.exe', ['--status'], { timeout: 15000 });
  const statusText = `${status.stdout}\n${status.stderr}`.trim();
  const list = await runProcess('wsl.exe', ['-l', '-q'], { timeout: 15000 });
  const listOk = list.code === 0;
  const distros = listOk ? parseWslDistros(list.stdout).filter((name) => !/^-+$/.test(name) && !/docker-desktop/i.test(name)) : [];
  const noDistroText = /no installed distributions|has no installed distributions|没有安装.*(?:分发版|发行版)|未安装.*(?:分发版|发行版)/i.test(statusText);
  const disabledText =
    /not installed|未安装|未启用|not recognized|不是内部或外部命令|optional component|可选组件|requires an update|需要更新/i.test(statusText) &&
    !noDistroText;
  const featureOk = !disabledText && (status.code === 0 || listOk || noDistroText);
  if (!featureOk) {
    return {
      ok: false, featureOk: false, label: 'WSL',
      detail: 'WSL 未启用：请以管理员身份运行 `wsl --install` 并重启后再启用沙盒模式',
      distro: '', distros, defaultDistro: '', needsInstall: false, needsDefault: false, source: ''
    };
  }
  let defaultDistro = '';
  const defMatch = statusText.match(/(?:Default (?:Distribution|Distro)|默认(?:发行版|分发版|分发))[:：]\s*(.+)/i);
  if (defMatch) {
    const rawDefault = defMatch[1].trim().split(/\r?\n/)[0].trim().replace(/^\*\s*/, '');
    if (rawDefault && !/^\(?none\)?$|^无$/i.test(rawDefault)) defaultDistro = rawDefault;
  }
  if (!defaultDistro && distros.length) {
    const verbose = await runProcess('wsl.exe', ['-l', '-v'], { timeout: 15000 });
    if (verbose.code === 0) defaultDistro = parseWslDefaultFromVerbose(verbose.stdout);
  }
  const validDefault = defaultDistro && distros.includes(defaultDistro) ? defaultDistro : '';
  if (distros.includes(WSL_DEDICATED_DISTRO)) {
    return {
      ok: true, featureOk: true, label: 'WSL',
      detail: validDefault
        ? `WSL 已启用（发行版：${WSL_DEDICATED_DISTRO}）`
        : `WSL 已启用；未选择默认发行版，将使用 ${WSL_DEDICATED_DISTRO} 并设为默认 WSL`,
      distro: WSL_DEDICATED_DISTRO, distros, defaultDistro: validDefault,
      needsInstall: false, needsDefault: !validDefault, source: 'fedora'
    };
  }
  if (validDefault) {
    return {
      ok: true, featureOk: true, label: 'WSL',
      detail: `WSL 已启用（默认发行版：${validDefault}）`,
      distro: validDefault, distros, defaultDistro: validDefault,
      needsInstall: false, needsDefault: false, source: 'existing'
    };
  }
  return {
    ok: true, featureOk: true, label: 'WSL',
    detail: 'WSL 已启用；未选择默认 WSL 发行版，将自动安装最新版 Fedora 并开启自动更新',
    distro: WSL_DEDICATED_DISTRO, distros, defaultDistro: validDefault,
    needsInstall: true, needsDefault: true, source: 'fedora'
  };
}

function qemuBinary(arch) {
  return arch === 'arm64' || arch === 'aarch64' ? 'qemu-system-aarch64' : 'qemu-system-x86_64';
}

async function probeQemuRuntime(platform = process.platform) {
  if (isSim()) return { ok: true, label: 'QEMU', detail: '模拟环境', missing: [] };
  if (platform === 'win32') return { ok: true, label: '运行环境', detail: 'WSL', missing: [] };
  const arch = process.arch === 'arm64' ? 'aarch64' : 'x86_64';
  const missing = [];
  if (!(await which(qemuBinary(process.arch)))) missing.push({ key: 'qemu', label: 'QEMU', detail: `未安装 ${qemuBinary(process.arch)}：macOS 可执行 brew install qemu，Linux 可执行 sudo apt install qemu-system` });
  if (!(await which('qemu-img'))) missing.push({ key: 'qemu-img', label: 'qemu-img', detail: '未找到 qemu-img（随 QEMU 一起安装）' });
  if (!(await which('ssh')) || !(await which('ssh-keygen'))) missing.push({ key: 'ssh', label: 'OpenSSH', detail: '未找到 ssh / ssh-keygen，无法连接 Fedora Server 虚拟机' });
  const seedTools = platform === 'darwin' ? ['hdiutil'] : ['xorriso', 'genisoimage', 'mkisofs'];
  let seedOk = false;
  for (const tool of seedTools) {
    if (await which(tool)) {
      seedOk = true;
      break;
    }
  }
  if (!seedOk && platform !== 'darwin') missing.push({ key: 'seed', label: 'cloud-init 镜像工具', detail: '需要 xorriso、genisoimage 或 mkisofs 之一来生成 cloud-init 配置盘' });
  if (arch === 'aarch64' && platform === 'linux') {
    if (!findAarch64Bios()) missing.push({ key: 'bios', label: 'UEFI 固件', detail: '未找到 AArch64 UEFI 固件（如 /usr/share/qemu/edk2-aarch64-code.fd）' });
  }
  return {
    ok: missing.length === 0,
    label: '虚拟机运行环境',
    detail: missing.length ? missing.map((m) => m.detail).join('；') : 'QEMU / SSH 工具齐全',
    missing
  };
}

async function checkPrerequisites(platform = process.platform) {
  if (isSim()) {
    const virt = await probeVirtualization(platform);
    const wsl = platform === 'win32' ? await probeWsl() : null;
    const missing = [];
    if (!virt.ok) missing.push({ key: 'virtualization', label: virt.label, detail: virt.detail });
    if (platform === 'win32' && wsl && !wsl.ok) missing.push({ key: 'wsl', label: wsl.label, detail: wsl.detail });
    return {
      ok: missing.length === 0,
      platform,
      backend: 'sim',
      simulated: true,
      virtualization: virt,
      wsl,
      runtime: { ok: true, label: '模拟沙盒', detail: 'DCB_SANDBOX_SIMULATE 已开启（仅用于测试）' },
      missing,
      detail: missing.length ? missing.map((m) => m.detail).join('；') : '模拟沙盒可用'
    };
  }
  const virt = await probeVirtualization(platform);
  if (platform === 'win32') {
    const wsl = await probeWsl();
    const missing = [];
    if (!virt.ok) missing.push({ key: 'virtualization', label: virt.label, detail: virt.detail });
    if (!wsl.ok) missing.push({ key: 'wsl', label: wsl.label, detail: wsl.detail });
    return {
      ok: missing.length === 0,
      platform,
      backend: 'wsl',
      virtualization: virt,
      wsl,
      runtime: { ok: wsl.ok, label: 'WSL', detail: wsl.detail },
      missing,
      detail: missing.length
        ? missing.map((m) => m.detail).join('；')
        : wsl.needsInstall
          ? '虚拟化与 WSL 已就绪，将自动安装最新版 Fedora WSL 发行版并开启自动更新'
          : `虚拟化与 WSL 已就绪（${wsl.distro}）`
    };
  }
  const runtime = await probeQemuRuntime(platform);
  const missing = [];
  if (!virt.ok) missing.push({ key: 'virtualization', label: virt.label, detail: virt.detail });
  if (!runtime.ok) missing.push(...runtime.missing);
  return {
    ok: missing.length === 0,
    platform,
    backend: 'vm',
    virtualization: virt,
    runtime,
    missing,
    detail: missing.length ? missing.map((m) => m.detail).join('；') : '虚拟化与 QEMU 已就绪'
  };
}

/* ------------------------------ 虚拟机（macOS / Linux） ------------------------------ */

function fetchText(url, redirects = 0) {
  return new Promise((resolve, reject) => {
    if (redirects > 6) {
      reject(new Error('重定向次数过多'));
      return;
    }
    const lib = /^https:/i.test(url) ? https : http;
    const req = lib.get(
      url,
      {
        headers: { 'User-Agent': `${productName}/${version} (sandbox setup)` },
        timeout: 25000
      },
      (res) => {
        if ([301, 302, 303, 307, 308].includes(res.statusCode) && res.headers.location) {
          res.resume();
          const next = new URL(res.headers.location, url).toString();
          fetchText(next, redirects + 1).then(resolve, reject);
          return;
        }
        if (res.statusCode !== 200) {
          res.resume();
          reject(new Error(`HTTP ${res.statusCode}`));
          return;
        }
        const chunks = [];
        res.on('data', (chunk) => chunks.push(chunk));
        res.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));
      }
    );
    req.on('timeout', () => {
      req.destroy(new Error('网络请求超时'));
    });
    req.on('error', reject);
  });
}

async function resolveLatestFedoraVersion() {
  if (process.env.DCB_FEDORA_VERSION) return String(process.env.DCB_FEDORA_VERSION).trim();
  const base = 'https://dl.fedoraproject.org/pub/fedora/linux/releases/';
  let html = '';
  let lastError = null;
  for (let attempt = 0; attempt < 3; attempt += 1) {
    try {
      html = await fetchText(base);
      lastError = null;
      break;
    } catch (err) {
      lastError = err;
      await new Promise((resolve) => setTimeout(resolve, 800));
    }
  }
  if (lastError) throw new Error(`无法获取 Fedora 版本列表：${lastError.message}`);
  const versions = [...html.matchAll(/href="(?:\.\/)?(\d+)\/"/g)]
    .map((match) => Number(match[1]))
    .filter((num) => Number.isInteger(num) && num >= 20 && num < 100);
  if (!versions.length) throw new Error('无法解析 Fedora 最新版本号，请检查网络或设置 DCB_FEDORA_VERSION');
  return String(Math.max(...versions));
}

async function resolveFedoraCloudImage(version, arch) {
  const dir = `https://dl.fedoraproject.org/pub/fedora/linux/releases/${version}/Cloud/${arch}/images/`;
  const html = await fetchText(dir);
  const files = [...html.matchAll(/href="([^"]+\.qcow2)"/g)].map((match) => decodeURIComponent(match[1]));
  const chosen =
    files.find((name) => /Fedora-Cloud-Base-Generic/i.test(name)) ||
    files.find((name) => /Fedora-Cloud-Base/i.test(name)) ||
    files[0];
  if (!chosen) throw new Error(`未找到 Fedora ${version} (${arch}) 的 Cloud 镜像下载地址`);
  return { url: new URL(chosen, dir).toString(), name: chosen };
}

function downloadFile(url, dest, onProgress = null, redirects = 0) {
  return new Promise((resolve, reject) => {
    if (redirects > 6) {
      reject(new Error('重定向次数过多'));
      return;
    }
    const lib = /^https:/i.test(url) ? https : http;
    const req = lib.get(
      url,
      { headers: { 'User-Agent': `${productName}/${version} (sandbox setup)` }, timeout: 60000 },
      (res) => {
        if ([301, 302, 303, 307, 308].includes(res.statusCode) && res.headers.location) {
          res.resume();
          const next = new URL(res.headers.location, url).toString();
          downloadFile(next, dest, onProgress, redirects + 1).then(resolve, reject);
          return;
        }
        if (res.statusCode !== 200) {
          res.resume();
          reject(new Error(`下载 Fedora 镜像失败：HTTP ${res.statusCode}`));
          return;
        }
        const total = Number(res.headers['content-length'] || 0);
        let received = 0;
        let lastReport = 0;
        const report = () => {
          if (!onProgress) return;
          try {
            onProgress(received, total);
          } catch {
            /* ignore */
          }
        };
        const out = fs.createWriteStream(dest, { mode: 0o600 });
        res.on('data', (chunk) => {
          received += chunk.length;
          if (Date.now() - lastReport > 700) {
            lastReport = Date.now();
            report();
          }
        });
        res.pipe(out);
        out.on('finish', () =>
          out.close(() => {
            report();
            resolve({ bytes: received, total });
          })
        );
        out.on('error', (err) => {
          res.destroy();
          reject(err);
        });
        res.on('error', reject);
      }
    );
    req.on('timeout', () => req.destroy(new Error('下载超时')));
    req.on('error', reject);
  });
}

async function resolveFedoraWslImage(version, arch) {
  const dirs = [
    `https://dl.fedoraproject.org/pub/fedora/linux/releases/${version}/Container/${arch}/images/`,
    `https://dl.fedoraproject.org/pub/fedora/linux/releases/${version}/WSL/${arch}/images/`
  ];
  let lastError = null;
  for (const dir of dirs) {
    try {
      const html = await fetchText(dir);
      const files = [...html.matchAll(/href="([^"]+\.wsl)"/g)].map((match) => decodeURIComponent(match[1]));
      const chosen = files.find((name) => /Fedora-WSL-Base/i.test(name)) || files[0];
      if (chosen) return { url: new URL(chosen, dir).toString(), name: chosen };
    } catch (err) {
      lastError = err;
    }
  }
  throw new Error(`未找到 Fedora ${version} (${arch}) 的 WSL 镜像下载地址${lastError ? `：${lastError.message}` : ''}`);
}

async function runWslDirect(distro, user, script, options = {}) {
  return runProcess('wsl.exe', ['-d', distro, '-u', user, '--', 'bash', '-lc', script], {
    input: options.input ?? null,
    timeout: options.timeout ?? 120000
  });
}

async function configureFedoraWsl({ version = '', setDefault = false } = {}) {
  const distro = WSL_DEDICATED_DISTRO;
  const setupScript = [
    'set -e',
    'need=""',
    'rpm -q dnf-automatic >/dev/null 2>&1 || need="$need dnf-automatic"',
    'command -v tar >/dev/null 2>&1 || need="$need tar"',
    'command -v find >/dev/null 2>&1 || need="$need findutils"',
    'command -v curl >/dev/null 2>&1 || need="$need curl"',
    'command -v useradd >/dev/null 2>&1 || need="$need shadow-utils"',
    'command -v systemctl >/dev/null 2>&1 || need="$need systemd"',
    'for c in ls cat mkdir rm base64 wc tr dirname chown id; do',
    '  command -v "$c" >/dev/null 2>&1 || { need="$need coreutils-single"; break; }',
    'done',
    'if [ -n "$need" ]; then',
    '  echo "DGXAY_INSTALL_DEPS:$need"',
    '  if command -v dnf >/dev/null 2>&1; then',
    '    dnf -y --setopt=install_weak_deps=False install $need || exit 61',
    '  elif command -v dnf5 >/dev/null 2>&1; then',
    '    dnf5 -y install $need || exit 61',
    '  elif command -v microdnf >/dev/null 2>&1; then',
    '    microdnf install -y $need || exit 61',
    '  else',
    "    echo 'Fedora WSL 镜像中未找到 dnf / dnf5 / microdnf，无法安装沙盒依赖与 dnf-automatic' >&2",
    '    exit 61',
    '  fi',
    'fi',
    `id -u ${WSL_SANDBOX_USER} >/dev/null 2>&1 || useradd -m -s /bin/bash ${WSL_SANDBOX_USER}`,
    `mkdir -p "/home/${WSL_SANDBOX_USER}/${WSL_WS_NAME}"`,
    `chown -R ${WSL_SANDBOX_USER}:${WSL_SANDBOX_USER} "/home/${WSL_SANDBOX_USER}"`,
    "cat > /etc/dnf/automatic.conf <<'DGXAY_DNF_AUTO'",
    WSL_AUTOMATIC_CONF,
    'DGXAY_DNF_AUTO',
    "cat > /etc/wsl.conf <<'DGXAY_WSL_CONF'",
    '[boot]',
    'systemd=true',
    '[user]',
    `default=${WSL_SANDBOX_USER}`,
    '[automount]',
    'enabled=false',
    '[interop]',
    'enabled=false',
    'appendWindowsPath=false',
    'DGXAY_WSL_CONF',
    'for c in bash ls cat mkdir rm tar find base64 wc tr dirname chown id; do',
    '  command -v "$c" >/dev/null 2>&1 || { echo "Fedora WSL 缺少沙盒依赖命令：$c" >&2; exit 63; }',
    'done'
  ].join('\n');

  progress('configure-wsl', `正在配置 Fedora${version ? ` ${version}` : ''} WSL 用户、隔离选项与自动更新…`, 78);
  const setup = await runWslDirect(distro, 'root', setupScript, { timeout: 600000 });
  if (setup.code !== 0) {
    throw new Error(`配置 Fedora WSL 沙盒失败：${(setup.stderr || setup.stdout || '').trim() || `exit ${setup.code}`}`);
  }

  // 让 /etc/wsl.conf 中的 systemd 与隔离配置在下次启动生效
  await runProcess('wsl.exe', ['--terminate', distro], { timeout: 60000 });

  progress('enable-updates', '正在开启 Fedora WSL 的 dnf-automatic 自动更新…', 88);
  const updateScript = [
    'set -e',
    'if systemctl is-enabled dnf-automatic.timer >/dev/null 2>&1; then',
    '  systemctl start dnf-automatic.timer >/dev/null 2>&1 || true',
    '  exit 0',
    'fi',
    'systemctl enable --now dnf-automatic.timer >/dev/null 2>&1 || systemctl enable dnf-automatic.timer >/dev/null 2>&1',
    'systemctl start dnf-automatic.timer >/dev/null 2>&1 || true',
    'systemctl is-enabled dnf-automatic.timer >/dev/null 2>&1 || { echo DGXAY_AUTOUPDATE_FAILED >&2; systemctl status dnf-automatic.timer --no-pager >&2 || true; exit 62; }'
  ].join('\n');
  const upd = await runWslDirect(distro, 'root', updateScript, { timeout: 120000 });
  if (upd.code !== 0) {
    throw new Error(`Fedora WSL 已导入，但开启自动更新失败：${(upd.stderr || upd.stdout || '').trim() || `exit ${upd.code}`}`);
  }

  if (setDefault) {
    progress('set-default-wsl', `正在将 ${distro} 设为默认 WSL 发行版…`, 92);
    const setDef = await runProcess('wsl.exe', ['--set-default', distro], { timeout: 30000 });
    if (setDef.code !== 0) {
      progress('set-default-wsl', `无法将 ${distro} 设为默认 WSL：${(setDef.stderr || setDef.stdout || '').trim() || '未知错误'}`, 93);
    }
  }
}

async function installFedoraWsl() {
  progress('resolve-fedora', '正在获取最新版 Fedora 版本…', 2);
  const version = await resolveLatestFedoraVersion();
  const arch = WSL_FEDORA_REPO_ARCH;
  progress('resolve-fedora', `正在查找 Fedora ${version} WSL 镜像（${arch}）…`, 4);
  const image = await resolveFedoraWslImage(version, arch);

  fs.mkdirSync(WSL_IMAGES_DIR, { recursive: true, mode: 0o700 });
  fs.rmSync(WSL_ROOT_DIR, { recursive: true, force: true });
  fs.mkdirSync(WSL_ROOT_DIR, { recursive: true, mode: 0o700 });

  const archive = path.join(WSL_IMAGES_DIR, image.name.replace(/[^A-Za-z0-9._-]/g, '_'));
  const tarPath = path.join(WSL_IMAGES_DIR, `Fedora-WSL-Base-${version}-${arch}.tar`);
  try {
    progress('download-wsl', `正在下载 Fedora ${version} WSL 镜像…`, 5);
    await downloadFile(image.url, archive, (received, total) => {
      if (!total) {
        progress('download-wsl', `正在下载 Fedora ${version} WSL 镜像 ${(received / 1048576).toFixed(1)} MB…`, 20);
        return;
      }
      progress(
        'download-wsl',
        `正在下载 Fedora ${version} WSL 镜像 ${(received / 1048576).toFixed(1)} / ${(total / 1048576).toFixed(1)} MB`,
        5 + Math.round((received / total) * 48)
      );
    });

    progress('extract-wsl', `正在解压 Fedora ${version} WSL 镜像…`, 55);
    await pipeline(fs.createReadStream(archive), zlib.createGunzip(), fs.createWriteStream(tarPath, { mode: 0o600 }));

    progress('import-wsl', `正在导入 Fedora ${version} 到 WSL 发行版 ${WSL_DEDICATED_DISTRO}…`, 65);
    const imp = await runProcess('wsl.exe', ['--import', WSL_DEDICATED_DISTRO, WSL_ROOT_DIR, tarPath, '--version', '2'], { timeout: 900000 });
    if (imp.code !== 0) {
      throw new Error(`导入 Fedora WSL 发行版失败：${(imp.stderr || imp.stdout || '').trim() || `exit ${imp.code}`}`);
    }

    writeState({
      wsl: {
        distro: WSL_DEDICATED_DISTRO,
        user: 'root',
        workspaceDir: '',
        prepared: false,
        preparedAt: null,
        autoUpdate: false,
        depsReady: false,
        fedoraVersion: version,
        installedAt: new Date().toISOString(),
        source: 'fedora'
      }
    });

    await configureFedoraWsl({ version, setDefault: true });
    writeState({
      wsl: {
        ...(readState().wsl || {}),
        distro: WSL_DEDICATED_DISTRO,
        user: WSL_SANDBOX_USER,
        workspaceDir: `/home/${WSL_SANDBOX_USER}/${WSL_WS_NAME}`,
        autoUpdate: true,
        depsReady: true,
        fedoraVersion: version,
        source: 'fedora'
      }
    });
    progress('wsl-fedora-ready', `Fedora ${version} 已安装到 WSL，已设为默认并开启自动更新`, 95);
    return version;
  } finally {
    try {
      fs.rmSync(archive, { force: true });
    } catch {
      /* ignore */
    }
    try {
      fs.rmSync(tarPath, { force: true });
    } catch {
      /* ignore */
    }
  }
}

async function simulateFedoraWslInstall() {
  progress('resolve-fedora', '正在获取最新版 Fedora 版本…（模拟）', 2);
  const version = process.env.DCB_FEDORA_VERSION || '45';
  await new Promise((resolve) => setTimeout(resolve, 120));
  progress('download-wsl', `正在下载 Fedora ${version} WSL 镜像…（模拟）`, 24);
  await new Promise((resolve) => setTimeout(resolve, 160));
  progress('import-wsl', `正在导入 Fedora ${version} 到 WSL 发行版 ${WSL_DEDICATED_DISTRO}…（模拟）`, 64);
  await new Promise((resolve) => setTimeout(resolve, 160));
  progress('enable-updates', '正在开启 Fedora WSL 的 dnf-automatic 自动更新…（模拟）', 86);
  await new Promise((resolve) => setTimeout(resolve, 140));
  writeState({
    wsl: {
      distro: WSL_DEDICATED_DISTRO,
      user: WSL_SANDBOX_USER,
      workspaceDir: SIM_WS.replace(/\\/g, '/'),
      prepared: false,
      preparedAt: null,
      autoUpdate: true,
      depsReady: true,
      fedoraVersion: version,
      installedAt: new Date().toISOString(),
      source: 'fedora'
    }
  });
  progress('wsl-fedora-ready', `Fedora ${version} 已安装到 WSL（模拟），已设为默认并开启自动更新`, 94);
}

function findAarch64Bios() {
  const candidates = [
    '/opt/homebrew/share/qemu/edk2-aarch64-code.fd',
    '/usr/local/share/qemu/edk2-aarch64-code.fd',
    '/usr/share/AAVMF/AAVMF_CODE.fd',
    '/usr/share/qemu/edk2-aarch64-code.fd',
    '/usr/share/qemu/aavmf-aarch64-code.bin'
  ];
  return candidates.find((file) => fs.existsSync(file)) || '';
}

async function ensureSshKey() {
  ensureSandboxDir();
  if (!fs.existsSync(VM_SSH_KEY)) {
    const res = await runProcess('ssh-keygen', ['-t', 'ed25519', '-N', '', '-f', VM_SSH_KEY, '-C', 'dgxay-sandbox'], { timeout: 20000 });
    if (res.code !== 0) throw new Error(`生成 SSH 密钥失败：${res.stderr || res.stdout}`);
    try {
      fs.chmodSync(VM_SSH_KEY, 0o600);
    } catch {
      /* ignore */
    }
  }
  const pub = fs.readFileSync(`${VM_SSH_KEY}.pub`, 'utf8').trim();
  return pub;
}

async function buildSeedIso(version) {
  const seedDir = path.join(VM_DIR, 'seed');
  fs.mkdirSync(seedDir, { recursive: true });
  const pubKey = await ensureSshKey();
  const userData = `#cloud-config
hostname: dgxay-fedora
users:
  - name: sandbox
    gecos: DgxayCode Sandbox
    shell: /bin/bash
    sudo: ALL=(ALL) NOPASSWD:ALL
    lock_passwd: true
    ssh_authorized_keys:
      - ${pubKey}
ssh_pwauth: false
package_update: true
packages:
  - curl
  - tar
  - findutils
  - dnf-automatic
write_files:
  - path: /etc/dnf/automatic.conf
    content: |
      [commands]
      upgrade_type = default
      download_updates = yes
      apply_updates = yes
      [emitter]
      emit_via = motd
runcmd:
  - [ systemctl, enable, --now, dnf-automatic.timer ]
`;
  const metaData = `instance-id: dgxay-fedora-${version}\nlocal-hostname: dgxay-fedora\n`;
  fs.writeFileSync(path.join(seedDir, 'user-data'), userData, { mode: 0o600 });
  fs.writeFileSync(path.join(seedDir, 'meta-data'), metaData, { mode: 0o600 });
  try {
    fs.rmSync(VM_SEED, { force: true });
  } catch {
    /* ignore */
  }

  const attempts = [];
  if (process.platform === 'darwin') {
    attempts.push(['hdiutil', ['makehybrid', '-iso', '-joliet', '-default-volume-name', 'cidata', '-o', VM_SEED, seedDir]]);
  }
  attempts.push(['xorriso', ['-as', 'mkisofs', '-output', VM_SEED, '-volid', 'cidata', '-joliet', '-rock', seedDir]]);
  attempts.push(['genisoimage', ['-output', VM_SEED, '-volid', 'cidata', '-joliet', '-rock', seedDir]]);
  attempts.push(['mkisofs', ['-output', VM_SEED, '-volid', 'cidata', '-joliet', '-rock', seedDir]]);
  const errors = [];
  for (const [bin, args] of attempts) {
    if (!(await which(bin))) continue;
    const res = await runProcess(bin, args, { timeout: 60000 });
    if (res.code === 0 && fs.existsSync(VM_SEED)) return;
    errors.push(`${bin}: ${res.stderr || res.stdout}`);
  }
  throw new Error(`生成 cloud-init 配置盘失败：${errors.join(' | ') || '缺少 hdiutil / xorriso / genisoimage / mkisofs'}`);
}

async function createVm(arch) {
  fs.mkdirSync(VM_DIR, { recursive: true, mode: 0o700 });
  progress('resolve-version', '正在获取最新版 Fedora Server 版本…', 2);
  const version = await resolveLatestFedoraVersion();
  progress('resolve-image', `正在查找 Fedora Server ${version} (${arch}) 镜像…`, 4);
  const image = await resolveFedoraCloudImage(version, arch);
  const part = `${VM_DISK}.part`;
  try {
    fs.rmSync(part, { force: true });
  } catch {
    /* ignore */
  }
  progress('download-vm', `正在下载 Fedora Server ${version} Cloud 镜像…`, 5);
  await downloadFile(image.url, part, (received, total) => {
    if (!total) return;
    progress(
      'download-vm',
      `正在下载 Fedora Server Cloud 镜像 ${(received / 1048576).toFixed(1)} / ${(total / 1048576).toFixed(1)} MB`,
      Math.min(60, Math.round((received / total) * 60))
    );
  });
  fs.renameSync(part, VM_DISK);
  progress('resize-vm', '正在扩展虚拟机磁盘…', 62);
  const resize = await runProcess('qemu-img', ['resize', VM_DISK, '20G'], { timeout: 60000 });
  if (resize.code !== 0) throw new Error(`扩展虚拟机磁盘失败：${resize.stderr || resize.stdout}`);
  progress('seed-vm', '正在写入 cloud-init 配置（sandbox 用户 + 自动更新）…', 66);
  await buildSeedIso(version);
  writeState({
    vm: {
      version,
      arch,
      imageUrl: image.url,
      createdAt: new Date().toISOString(),
      port: VM_PORT,
      pid: null,
      users: ['sandbox'],
      depsReady: false
    }
  });
  progress('vm-created', `Fedora Server ${version} 虚拟机已创建`, 70);
}

function activeVmPid() {
  try {
    if (fs.existsSync(VM_PID)) {
      const pid = Number(fs.readFileSync(VM_PID, 'utf8').trim());
      if (pid && pidAlive(pid)) return pid;
    }
  } catch {
    /* ignore */
  }
  const statePid = Number(readState().vm?.pid || 0);
  return pidAlive(statePid) ? statePid : 0;
}

async function startVm() {
  const state = readState();
  const arch = state.vm?.arch || (process.arch === 'arm64' ? 'aarch64' : 'x86_64');
  if (activeVmPid()) return;
  const binary = qemuBinary(arch);
  if (!(await which(binary))) throw new Error(`未找到 ${binary}，请先安装 QEMU`);
  if (!fs.existsSync(VM_DISK) || !fs.existsSync(VM_SEED)) throw new Error('Fedora 虚拟机磁盘或配置盘缺失，请删除虚拟机后重试');
  try {
    fs.rmSync(VM_PID, { force: true });
  } catch {
    /* ignore */
  }
  const args = [
    '-name',
    'dgxay-fedora',
    '-m',
    String(VM_MEMORY),
    '-smp',
    String(VM_CPUS),
    '-drive',
    `file=${VM_DISK},if=virtio,format=qcow2`,
    '-drive',
    `file=${VM_SEED},media=cdrom,readonly=on`,
    '-netdev',
    `user,id=net0,hostfwd=tcp:127.0.0.1:${VM_PORT}-:22`,
    '-device',
    'virtio-net-pci,netdev=net0',
    '-display',
    'none',
    '-serial',
    'none'
  ];
  if (arch === 'aarch64') {
    args.push('-machine', 'virt', '-cpu', 'host');
    const bios = findAarch64Bios();
    if (!bios) throw new Error('AArch64 虚拟机需要 UEFI 固件（edk2-aarch64-code.fd / AAVMF_CODE.fd）');
    args.push('-bios', bios);
  } else {
    args.push('-machine', 'q35', '-cpu', 'host');
  }
  args.push('-accel', process.platform === 'darwin' ? 'hvf' : 'kvm');

  const logFd = fs.openSync(VM_LOG, 'a');
  let child;
  try {
    child = spawn(binary, args, { detached: true, stdio: ['ignore', logFd, logFd], windowsHide: true });
  } finally {
    fs.closeSync(logFd);
  }
  child.on('error', () => {});
  child.unref();
  fs.writeFileSync(VM_PID, String(child.pid), { mode: 0o600 });
  writeState({ vm: { ...readState().vm, pid: child.pid, port: VM_PORT } });
  progress('start-vm', '正在启动 Fedora Server 虚拟机…', 74);
}

async function waitForVmSsh() {
  const deadline = Date.now() + 300000;
  let lastErr = '';
  while (Date.now() < deadline) {
    if (!activeVmPid()) throw new Error(`Fedora 虚拟机启动失败，请查看日志：${VM_LOG}`);
    const probe = await runProcess(
      'ssh',
      [
        '-i',
        VM_SSH_KEY,
        '-p',
        String(VM_PORT),
        '-o',
        'StrictHostKeyChecking=no',
        '-o',
        'UserKnownHostsFile=/dev/null',
        '-o',
        'LogLevel=ERROR',
        '-o',
        'BatchMode=yes',
        '-o',
        'ConnectTimeout=4',
        'sandbox@127.0.0.1',
        'echo ready'
      ],
      { timeout: 8000 }
    );
    if (probe.code === 0 && /ready/.test(probe.stdout)) {
      const check = await runProcess(
        'ssh',
        [
          '-i',
          VM_SSH_KEY,
          '-p',
          String(VM_PORT),
          '-o',
          'StrictHostKeyChecking=no',
          '-o',
          'UserKnownHostsFile=/dev/null',
          '-o',
          'LogLevel=ERROR',
          '-o',
          'BatchMode=yes',
          '-o',
          'ConnectTimeout=5',
          'sandbox@127.0.0.1',
          `mkdir -p ${VM_WORKSPACE} && command -v bash >/dev/null && command -v tar >/dev/null`
        ],
        { timeout: 12000 }
      );
      if (check.code === 0) {
        progress('vm-ready', 'Fedora Server 虚拟机已就绪（已启用 dnf-automatic 自动更新）', 100);
        return;
      }
      lastErr = check.stderr || check.stdout;
    } else {
      lastErr = probe.stderr || probe.stdout;
    }
    const state = readState();
    progress('wait-vm', `等待 Fedora Server 虚拟机完成首次启动（${state.vm?.version || 'latest'}）…`, 82);
    await new Promise((resolve) => setTimeout(resolve, 2500));
  }
  throw new Error(`等待 Fedora Server 虚拟机 SSH 就绪超时：${lastErr || '未知错误'}（日志：${VM_LOG}）`);
}

async function ensureVmDeps() {
  if (readState().vm?.depsReady) return;
  const script = [
    'missing=""',
    'command -v find >/dev/null 2>&1 || missing="$missing findutils"',
    'command -v tar >/dev/null 2>&1 || missing="$missing tar"',
    'command -v curl >/dev/null 2>&1 || missing="$missing curl"',
    'if [ -n "$missing" ]; then',
    '  sudo -n dnf -y --setopt=install_weak_deps=False install $missing || exit 64',
    'fi',
    'for c in bash ls cat mkdir rm tar find base64 wc tr dirname chown id; do',
    '  command -v "$c" >/dev/null 2>&1 || { echo "Fedora Server 虚拟机缺少沙盒依赖命令：$c" >&2; exit 63; }',
    'done',
    `cd ${VM_WORKSPACE}`,
    'f=".dgxay-selftest-$$"',
    'printf ok > "$f"',
    'test "$(cat "$f")" = "ok"',
    'rm -f -- "$f"'
  ].join('\n');
  const res = await execInSandbox(script, { timeout: 300000 });
  if (res.code !== 0) {
    throw new Error(`Fedora Server 虚拟机依赖检查失败：${(res.stderr || res.stdout || '').trim() || `exit ${res.code}`}`);
  }
  writeState({ vm: { ...(readState().vm || {}), depsReady: true } });
}

async function ensureVm() {
  const state = readState();
  if (!state.vm?.version || !fs.existsSync(VM_DISK) || !fs.existsSync(VM_SEED)) {
    await createVm(process.arch === 'arm64' ? 'aarch64' : 'x86_64');
  }
  await startVm();
  await waitForVmSsh();
  await ensureVmDeps();
}

/* ------------------------------ WSL（Windows） ------------------------------ */

async function wslArgs(script, options = {}) {
  const state = readState().wsl || {};
  const distro = options.distro || state.distro;
  if (!distro) throw new Error('WSL 沙盒环境尚未准备，请重新启用沙盒模式');
  const user = options.asRoot ? 'root' : options.user || state.user || WSL_SANDBOX_USER;
  return ['-d', distro, '-u', user, '--', 'bash', '-lc', script];
}

async function wslExec(script, options = {}) {
  const args = await wslArgs(script, options);
  return runProcess('wsl.exe', args, { input: options.input ?? null, timeout: options.timeout ?? 60000 });
}

async function ensureWsl() {
  const probe = await probeWsl();
  if (!probe.ok) throw new Error(probe.detail);
  const state = readState();
  const previous = state.wsl || {};
  let distro = previous.prepared && previous.distro && probe.distros.includes(previous.distro)
    ? previous.distro
    : probe.distro;
  let installed = false;
  let percent = 20;

  if (probe.needsInstall || !probe.distros.includes(distro)) {
    await installFedoraWsl();
    distro = WSL_DEDICATED_DISTRO;
    installed = true;
  }

  const saved = readState().wsl || {};
  if (distro === WSL_DEDICATED_DISTRO) {
    if (!saved.autoUpdate || !saved.fedoraVersion || !saved.depsReady) {
      await configureFedoraWsl({ version: saved.fedoraVersion || '', setDefault: probe.needsDefault });
    } else if (probe.needsDefault && !installed) {
      progress('set-default-wsl', `正在将 ${distro} 设为默认 WSL 发行版…`, 92);
      await runProcess('wsl.exe', ['--set-default', distro], { timeout: 30000 });
    }
    percent = 94;
  }

  const latest = readState().wsl || {};
  let user = latest.prepared && latest.distro === distro && latest.user ? latest.user : '';
  progress('prepare-wsl', `正在准备 WSL 沙盒环境（${distro}）…`, percent);

  if (!user) {
    const who = await runProcess('wsl.exe', ['-d', distro, '--', 'bash', '-lc', 'id -un'], { timeout: 60000 });
    if (who.code !== 0) throw new Error(`无法连接 WSL 发行版「${distro}」：${who.stderr || who.stdout}`);
    user = who.stdout.trim().split(/\r?\n/).pop().trim();
    if (user === 'root') {
      const mk = await runProcess(
        'wsl.exe',
        ['-d', distro, '-u', 'root', '--', 'bash', '-lc', `id -u ${WSL_SANDBOX_USER} >/dev/null 2>&1 || useradd -m -s /bin/bash ${WSL_SANDBOX_USER}`],
        { timeout: 60000 }
      );
      if (mk.code !== 0) throw new Error(`无法在 WSL 中创建非 root 沙盒用户：${mk.stderr || mk.stdout}`);
      user = WSL_SANDBOX_USER;
    }
  }

  const prepScript = [
    `mkdir -p "$HOME/${WSL_WS_NAME}"`,
    `cd "$HOME/${WSL_WS_NAME}"`,
    'for c in bash ls cat mkdir rm tar find base64 wc tr dirname chown id; do',
    '  command -v "$c" >/dev/null 2>&1 || { echo "DGXAY_MISSING_TOOL:$c" >&2; exit 63; }',
    'done',
    'pwd'
  ].join(' && ');
  const prep = await runProcess(
    'wsl.exe',
    ['-d', distro, '-u', user, '--', 'bash', '-lc', prepScript],
    { timeout: 60000 }
  );
  if (prep.code !== 0) {
    const missing = (prep.stderr || '').match(/DGXAY_MISSING_TOOL:([a-z0-9_-]+)/i)?.[1];
    if (missing) {
      throw new Error(`WSL 沙盒环境缺少命令「${missing}」：请确认该发行版已安装 tar、findutils、coreutils 等基础工具`);
    }
    throw new Error(`WSL 沙盒目录准备失败：${prep.stderr || prep.stdout}`);
  }
  const workspaceDir = prep.stdout.trim().split(/\r?\n/).pop().trim();

  const prevLatest = readState().wsl || {};
  const isFedora = distro === WSL_DEDICATED_DISTRO;
  writeState({
    wsl: {
      ...prevLatest,
      distro,
      user,
      workspaceDir,
      prepared: true,
      preparedAt: new Date().toISOString(),
      source: isFedora ? 'fedora' : 'existing',
      fedoraVersion: isFedora ? prevLatest.fedoraVersion || '' : '',
      autoUpdate: isFedora ? Boolean(prevLatest.autoUpdate) : false,
      depsReady: isFedora ? true : Boolean(prevLatest.depsReady)
    }
  });
  progress(
    'wsl-ready',
    `WSL 沙盒已就绪（${distro} · 用户 ${user}${isFedora && prevLatest.fedoraVersion ? ` · Fedora ${prevLatest.fedoraVersion}` : ''}）`,
    100
  );
}

/* ------------------------------ 环境准备 / 状态 ------------------------------ */

function environmentLabel() {
  if (isSim()) {
    const wsl = readState().wsl || {};
    return wsl.fedoraVersion ? `Fedora ${wsl.fedoraVersion} WSL 沙盒（模拟）` : '沙盒环境（模拟测试）';
  }
  if (process.platform === 'win32') {
    const wsl = readState().wsl || {};
    if (wsl.source === 'fedora' && wsl.fedoraVersion) return `Fedora ${wsl.fedoraVersion} WSL 沙盒`;
    return `WSL 沙盒${wsl.distro ? `（${wsl.distro}）` : ''}`;
  }
  const vm = readState().vm || {};
  return `Fedora Server${vm.version ? ` ${vm.version}` : ''} 虚拟机`;
}

function workspaceDir() {
  if (isSim()) return SIM_WS.replace(/\\/g, '/');
  if (process.platform === 'win32') return readState().wsl?.workspaceDir || '';
  return VM_WORKSPACE;
}

function isPrepared() {
  if (isSim()) return fs.existsSync(SIM_WS);
  if (process.platform === 'win32') {
    const wsl = readState().wsl || {};
    return Boolean(wsl.prepared && wsl.distro && wsl.user && wsl.workspaceDir);
  }
  const vm = readState().vm || {};
  return Boolean(vm.version && fs.existsSync(VM_DISK) && fs.existsSync(VM_SEED));
}

async function getStatus() {
  const prereq = await checkPrerequisites();
  const state = readState();
  let running = false;
  if (prereq.ok) {
    if (isSim()) running = isPrepared();
    else if (process.platform === 'win32') running = isPrepared();
    else running = Boolean(activeVmPid());
  }
  const prepared = isPrepared();
  return {
    platform: process.platform,
    backend: prereq.backend,
    simulated: isSim(),
    prereq,
    prepared,
    running,
    ready: Boolean(prereq.ok && prepared && (isSim() || process.platform === 'win32' ? prepared : running)),
    environmentLabel: environmentLabel(),
    progress: lastProgress,
    vm: state.vm || null,
    wsl: state.wsl
      ? {
          distro: state.wsl.distro,
          user: state.wsl.user,
          prepared: Boolean(state.wsl.prepared),
          autoUpdate: Boolean(state.wsl.autoUpdate),
          depsReady: Boolean(state.wsl.depsReady),
          fedoraVersion: state.wsl.fedoraVersion || '',
          source: state.wsl.source || ''
        }
      : null
  };
}

async function ensureReady() {
  const prereq = await checkPrerequisites();
  if (!prereq.ok) {
    const err = new Error(prereq.detail || '沙盒模式所需的前置条件未满足');
    err.prereq = prereq;
    throw err;
  }
  if (isSim()) {
    const probe = await probeWsl();
    let installedFedora = false;
    if (probe.needsInstall) {
      await simulateFedoraWslInstall();
      installedFedora = true;
    }
    fs.mkdirSync(SIM_WS, { recursive: true });
    const prev = readState();
    writeState({
      sim: { prepared: true, preparedAt: new Date().toISOString() },
      ...(prev.wsl?.distro ? { wsl: { ...prev.wsl, prepared: true, preparedAt: new Date().toISOString() } } : {})
    });
    progress('sim-ready', installedFedora ? 'Fedora 模拟 WSL 环境已就绪并已开启自动更新' : '模拟沙盒已就绪', 100);
    return getStatus();
  }
  if (process.platform === 'win32') {
    await ensureWsl();
    const st = readState().wsl;
    if (!st.prepared || !st.distro) throw new Error('WSL 沙盒环境尚未准备完成');
    // WSL 发行版需要能够启动
    const ping = await wslExec(
      [
        'set -e',
        `cd "$HOME/${WSL_WS_NAME}"`,
        'pwd >/dev/null',
        'f=".dgxay-selftest-$$"',
        'printf ok > "$f"',
        'test "$(cat "$f")" = "ok"',
        'rm -f -- "$f"'
      ].join('\n'),
      { timeout: 60000 }
    );
    if (ping.code !== 0) {
      throw new Error(`WSL 沙盒自检失败（无法执行命令或写入沙盒工作空间）：${(ping.stderr || ping.stdout || '').trim() || `exit ${ping.code}`}`);
    }
    return getStatus();
  }
  await ensureVm();
  return getStatus();
}

async function deleteVm() {
  if (isSim()) {
    fs.rmSync(SIM_DIR, { recursive: true, force: true });
    syncedWorkspace = '';
    const fresh = defaultState();
    writeState({ sim: { prepared: false, preparedAt: null }, wsl: fresh.wsl });
    return { ok: true, message: '已删除模拟沙盒环境与其中的数据。' };
  }
  if (process.platform === 'win32') {
    const wsl = readState().wsl || {};
    if (!wsl.prepared && !wsl.distro) return { ok: true, message: '当前没有需要删除的 WSL 沙盒环境。' };
    const probe = await probeWsl();
    const dedicatedRegistered = probe.distros.includes(WSL_DEDICATED_DISTRO);
    if (wsl.distro === WSL_DEDICATED_DISTRO || dedicatedRegistered) {
      if (dedicatedRegistered) {
        await runProcess('wsl.exe', ['--terminate', WSL_DEDICATED_DISTRO], { timeout: 20000 });
        const res = await runProcess('wsl.exe', ['--unregister', WSL_DEDICATED_DISTRO], { timeout: 60000 });
        if (res.code !== 0) return { ok: false, message: `注销 WSL 沙盒发行版失败：${res.stderr || res.stdout}` };
      }
      fs.rmSync(WSL_ROOT_DIR, { recursive: true, force: true });
      fs.rmSync(WSL_IMAGES_DIR, { recursive: true, force: true });
      writeState({ wsl: defaultState().wsl });
      const label = wsl.fedoraVersion
        ? `Fedora ${wsl.fedoraVersion} WSL 沙盒发行版 ${WSL_DEDICATED_DISTRO}`
        : `专用 WSL 沙盒发行版 ${WSL_DEDICATED_DISTRO}`;
      return { ok: true, message: `已注销${label}并删除其磁盘，其中所有数据已永久删除。` };
    }
    const rm = await runProcess(
      'wsl.exe',
      [
        '-d',
        wsl.distro,
        '-u',
        wsl.user || WSL_SANDBOX_USER,
        '--',
        'bash',
        '-lc',
        `rm -rf -- ${shq(wsl.workspaceDir || `$HOME/${WSL_WS_NAME}`)}`
      ],
      { timeout: 30000 }
    );
    // 若沙盒用户是应用创建的 dgxay，同时清理其家目录中的沙盒文件；不删除用户自己的发行版
    await runProcess(
      'wsl.exe',
      ['-d', wsl.distro, '-u', 'root', '--', 'bash', '-lc', `rm -rf -- /home/${WSL_SANDBOX_USER}/${WSL_WS_NAME} 2>/dev/null || true`],
      { timeout: 30000 }
    );
    writeState({
      wsl: {
        ...(readState().wsl || {}),
        distro: wsl.distro,
        user: wsl.user,
        workspaceDir: '',
        prepared: false,
        preparedAt: null
      }
    });
    if (rm.code !== 0) return { ok: false, message: `清理 WSL 沙盒目录失败：${rm.stderr || rm.stdout}，请检查 WSL 是否仍在运行。` };
    return {
      ok: true,
      message: `已清理 WSL（${wsl.distro}）中的沙盒工作空间与沙盒数据。发行版本体未被卸载，其中其他用户数据未受影响。`
    };
  }
  const pid = activeVmPid();
  if (pid) {
    try {
      process.kill(pid, 'SIGTERM');
    } catch {
      /* ignore */
    }
    await new Promise((resolve) => setTimeout(resolve, 1200));
    try {
      if (pidAlive(pid)) process.kill(pid, 'SIGKILL');
    } catch {
      /* ignore */
    }
  }
  const version = readState().vm?.version || '';
  fs.rmSync(VM_DIR, { recursive: true, force: true });
  writeState({ vm: { version: '', arch: '', imageUrl: '', createdAt: null, port: VM_PORT, pid: null, users: [] } });
  return {
    ok: true,
    message: `已停止并删除 Fedora Server${version ? ` ${version}` : ''} 虚拟机磁盘与云初始化配置，其中的数据已永久丢失。`
  };
}

async function shutdown() {
  if (isSim() || process.platform === 'win32') return;
  const pid = activeVmPid();
  if (!pid) return;
  try {
    process.kill(pid, 'SIGTERM');
  } catch {
    /* ignore */
  }
  try {
    fs.rmSync(VM_PID, { force: true });
  } catch {
    /* ignore */
  }
}

/* ------------------------------ 沙盒内执行 ------------------------------ */

async function execInSandbox(script, options = {}) {
  const { input = null, timeout = 60000, asRoot = false } = options;
  if (isSim()) {
    const bash = process.env.DCB_SANDBOX_BASH || 'bash';
    const simWs = SIM_WS.replace(/\\/g, '/');
    const simHome = SIM_DIR.replace(/\\/g, '/');
    return runProcess(bash, ['-c', script], {
      input,
      timeout,
      env: { ...process.env, HOME: simHome, DGXAY_WS: simWs, DCB_SANDBOX_SIM_HOME: simHome }
    });
  }
  if (process.platform === 'win32') return wslExec(script, { input, timeout, asRoot });
  const port = Number(readState().vm?.port || VM_PORT);
  const inner = asRoot ? `sudo -n bash -lc ${shq(script)}` : `bash -lc ${shq(script)}`;
  return runProcess(
    'ssh',
    [
      '-i',
      VM_SSH_KEY,
      '-p',
      String(port),
      '-o',
      'StrictHostKeyChecking=no',
      '-o',
      'UserKnownHostsFile=/dev/null',
      '-o',
      'LogLevel=ERROR',
      '-o',
      'BatchMode=yes',
      '-o',
      'ConnectTimeout=8',
      'sandbox@127.0.0.1',
      inner
    ],
    { input, timeout }
  );
}

function requireWorkspaceDir() {
  const ws = workspaceDir();
  if (!ws) throw new Error('沙盒环境尚未就绪，请重新启用沙盒模式');
  return ws;
}

/* ------------------------------ 路径映射 ------------------------------ */

function toPosix(value) {
  return String(value || '').replace(/\\/g, '/');
}

function isInsideHostWorkspace(workspace, target) {
  if (!workspace) return false;
  const rel = path.relative(path.resolve(workspace), path.resolve(target));
  return rel === '' || (!rel.startsWith('..') && !path.isAbsolute(rel));
}

function mapPath(input, workspace, { allowRoot = false } = {}) {
  let raw = String(input ?? '').trim();
  if (!raw) throw new Error('缺少路径参数');
  if (raw.includes('\0')) throw new Error('路径包含非法字符');
  const ws = requireWorkspaceDir();
  const wsName = path.posix.basename(toPosix(ws));

  if (/^[A-Za-z]:[\\/]/.test(raw) || raw.startsWith('\\\\')) {
    if (!workspace || !isInsideHostWorkspace(workspace, raw)) {
      throw new Error('沙盒模式下只能访问当前工作空间内的文件');
    }
    raw = toPosix(path.relative(path.resolve(workspace), path.resolve(raw)));
  } else if (raw.startsWith('/')) {
    if (allowRoot && raw === '/') return '';
    const workspacePosix = workspace ? toPosix(path.resolve(workspace)) : '';
    if (workspacePosix && (raw === workspacePosix || raw.startsWith(`${workspacePosix}/`))) {
      raw = raw.slice(workspacePosix.length).replace(/^\/+/, '');
    } else if (raw === `/${wsName}` || raw.startsWith(`/${wsName}/`)) {
      raw = raw.slice(wsName.length + 1);
    } else if (raw === '/workspace' || raw.startsWith('/workspace/')) {
      raw = raw.slice('/workspace'.length).replace(/^\/+/, '');
    } else if (ws.startsWith('/') && (raw === ws || raw.startsWith(`${ws}/`))) {
      raw = raw.slice(ws.length).replace(/^\/+/, '');
    } else {
      throw new Error('沙盒模式下只能访问当前工作空间内的文件，禁止访问系统路径');
    }
  }
  let rel = path.posix.normalize(toPosix(raw));
  if (rel === '.' || rel === './') rel = allowRoot ? '' : '.';
  if (rel === '..' || rel.startsWith('../') || rel.startsWith('/')) {
    throw new Error('沙盒模式下只能访问当前工作空间内的文件');
  }
  if (rel === '.') rel = '';
  return rel;
}

function sandboxPath(rel) {
  const ws = requireWorkspaceDir();
  if (!rel) return ws;
  return `${ws.replace(/\/+$/, '')}/${rel}`;
}

/* ------------------------------ 文件与命令工具 ------------------------------ */

function sortAndFormatTree(baseRel, lines) {
  const rootLabel = baseRel ? `${baseRel}/` : './';
  const out = [rootLabel];
  for (const line of lines) {
    const [rel, type, size] = line.split('\t');
    if (!rel) continue;
    const depth = rel.split('/').length;
    const indent = '  '.repeat(depth);
    const name = rel.split('/').pop();
    if (type === 'd') out.push(`${indent}${name}/`);
    else out.push(`${indent}${name}  (${size || 0} B)`);
  }
  return out.join('\n');
}

async function listDirectory(pathArg, workspace, depthArg) {
  const rel = mapPath(pathArg || '.', workspace, { allowRoot: true });
  const depth = Math.min(Math.max(Number(depthArg) || 1, 1), 3);
  const target = sandboxPath(rel);
  const ws = requireWorkspaceDir();
  void ws;
  const script = [
    `target=${shq(target)}`,
    'if [ ! -e "$target" ]; then echo DGXAY_NOT_FOUND >&2; exit 44; fi',
    'if [ ! -d "$target" ]; then echo DGXAY_NOT_DIR >&2; exit 45; fi',
    `find "$target" -mindepth 1 -maxdepth ${depth} -printf '%P\\t%y\\t%s\\n' 2>/dev/null | LC_ALL=C sort | head -n 200`
  ].join('\n');
  const res = await execInSandbox(script, { timeout: 60000 });
  if (res.code === 44) throw new Error(`路径不存在：${rel || '.'}`);
  if (res.code === 45) throw new Error(`${rel || '.'} 不是文件夹`);
  if (res.code !== 0) throw new Error(res.stderr.trim() || '列出目录失败');
  const lines = res.stdout.split(/\r?\n/).filter(Boolean);
  return sortAndFormatTree(rel, lines);
}

async function readFile(pathArg, workspace) {
  const rel = mapPath(pathArg, workspace);
  if (!rel) throw new Error('缺少文件路径');
  const target = sandboxPath(rel);
  const script = [
    `target=${shq(target)}`,
    'if [ ! -e "$target" ] && [ ! -L "$target" ]; then echo DGXAY_NOT_FOUND >&2; exit 44; fi',
    'if [ -d "$target" ]; then echo DGXAY_IS_DIR >&2; exit 45; fi',
    'size=$(wc -c < "$target" | tr -d " ")',
    `if [ "$size" -gt ${FILE_LIMIT} ]; then echo "DGXAY_TOO_LARGE:$size" >&2; exit 46; fi`,
    'cat -- "$target"'
  ].join('\n');
  const res = await execInSandbox(script, { timeout: 60000 });
  if (res.code === 44) throw new Error(`路径不存在：${rel}`);
  if (res.code === 45) throw new Error('该路径是文件夹，请使用 list_directory');
  if (res.code === 46) throw new Error('文件过大（>2MB），请使用终端命令处理');
  if (res.code !== 0) throw new Error(res.stderr.trim() || '读取文件失败');
  const content = res.stdout;
  const num = Number(content.match(/DGXAY_TOO_LARGE:(\d+)/)?.[1] || 0);
  if (num > FILE_LIMIT) throw new Error('文件过大（>2MB），请使用终端命令处理');
  return `文件：${rel}\n\n${content}`;
}

async function writeFile(pathArg, content, workspace) {
  const rel = mapPath(pathArg, workspace);
  if (!rel) throw new Error('缺少文件路径');
  const target = sandboxPath(rel);
  const script = [
    `target=${shq(target)}`,
    'mkdir -p -- "$(dirname -- "$target")" || exit 1',
    'if [ -e "$target" ] || [ -L "$target" ]; then existed=1; else existed=0; fi',
    'cat > "$target" || exit 1',
    'bytes=$(wc -c < "$target" | tr -d " ")',
    'echo "$existed $bytes"'
  ].join('\n');
  const res = await execInSandbox(script, { input: content, timeout: 60000 });
  if (res.code !== 0) throw new Error(res.stderr.trim() || '写入文件失败');
  const [existed, bytes] = res.stdout.trim().split(/\s+/);
  return { action: existed === '1' ? 'updated' : 'created', rel, bytes: Number(bytes) || Buffer.byteLength(content, 'utf8') };
}

async function createDirectory(pathArg, workspace) {
  const rel = mapPath(pathArg, workspace);
  if (!rel) throw new Error('缺少文件夹路径');
  const target = sandboxPath(rel);
  const res = await execInSandbox(`mkdir -p -- ${shq(target)}`, { timeout: 30000 });
  if (res.code !== 0) throw new Error(res.stderr.trim() || '创建文件夹失败');
  return { rel };
}

async function deletePath(pathArg, workspace) {
  const rel = mapPath(pathArg, workspace);
  if (!rel) throw new Error('拒绝对工作空间根目录执行删除');
  const target = sandboxPath(rel);
  const script = [
    `target=${shq(target)}`,
    'if [ ! -e "$target" ] && [ ! -L "$target" ]; then echo DGXAY_NOT_FOUND >&2; exit 44; fi',
    'rm -rf -- "$target"'
  ].join('\n');
  const res = await execInSandbox(script, { timeout: 60000 });
  if (res.code === 44) throw new Error(`路径不存在：${rel}`);
  if (res.code !== 0) throw new Error(res.stderr.trim() || '删除失败');
  return { rel };
}

function stripLeadingSudo(command) {
  const tokens = String(command || '').trim().split(/\s+/);
  if (!/^(sudo|doas|pkexec)$/i.test(tokens[0] || '')) return tokens.join(' ');
  let i = 1;
  while (i < tokens.length) {
    const token = tokens[i];
    if (/^(?:-u|-g|-p|-h|-C|-T|-r|-t|--user|--group)$/.test(token)) {
      i += 2;
      continue;
    }
    if (/^-[ugphCTrt].+/.test(token) || /^--(?:user|group)=/.test(token) || /^-/.test(token)) {
      i += 1;
      continue;
    }
    break;
  }
  return tokens.slice(i).join(' ');
}

async function runCommand(command, options = {}) {
  const { workspace, cwdArg, asRoot = false, timeout = CMD_TIMEOUT } = options;
  const cmd = String(command || '').trim();
  if (!cmd) throw new Error('命令不能为空');
  let cwdRel = '';
  if (cwdArg) {
    try {
      cwdRel = mapPath(cwdArg, workspace, { allowRoot: true });
    } catch (err) {
      throw err;
    }
  }
  const cwd = sandboxPath(cwdRel);
  const ws = requireWorkspaceDir();
  const effective = asRoot ? stripLeadingSudo(cmd) : cmd;
  const limit = Math.max(5, Math.ceil(timeout / 1000) - 3);
  const script = [
    `cd -- ${shq(cwd)} 2>/dev/null || { echo DGXAY_CWD_MISSING >&2; exit 97; }`,
    'if command -v timeout >/dev/null 2>&1; then',
    `  timeout -k 5 ${limit} bash -c ${shq(effective)}`,
    'else',
    `  bash -c ${shq(effective)}`,
    'fi',
    'code=$?',
    'exit $code'
  ].join('\n');
  const res = await execInSandbox(script, { timeout, asRoot });
  if (res.code === 97 && res.stderr.includes('DGXAY_CWD_MISSING')) {
    throw new Error(`工作目录不存在：${cwdRel || '.'}`);
  }
  if (asRoot && !isSim()) {
    await execInSandbox(`chown -R ${process.platform === 'win32' ? readState().wsl.user || WSL_SANDBOX_USER : 'sandbox'} ${shq(ws)} >/dev/null 2>&1 || true`, {
      timeout: 20000,
      asRoot: true
    });
  }
  const parts = [`$ ${cmd}`];
  const stdout = res.stdout.trim();
  const stderr = res.stderr.trim();
  if (stdout) parts.push(stdout);
  if (stderr) parts.push(`[stderr]\n${stderr}`);
  if (res.code !== 0) parts.push(`[exit] code=${res.timedOut ? 124 : res.code}${res.timedOut || res.code === 124 ? ' (超时或终止)' : ''}`);
  if (!stdout && !stderr && res.code === 0) parts.push('(无输出)');
  let output = parts.join('\n\n');
  if (output.length > MAX_OUTPUT) output = `${output.slice(0, MAX_OUTPUT)}\n\n... (输出已截断，共 ${output.length} 字符)`;
  return { output, code: res.code, stdout, stderr };
}

async function fetchUrl(args) {
  const url = String(args.url || '');
  let parsed;
  try {
    parsed = new URL(url);
  } catch {
    throw new Error('URL 格式不正确');
  }
  if (!/^https?:$/.test(parsed.protocol)) throw new Error('仅支持 http/https 协议');
  const method = String(args.method || 'GET').toUpperCase();
  const body = typeof args.body === 'string' ? args.body : '';
  const script = [
    'if ! command -v curl >/dev/null 2>&1; then echo DGXAY_NO_CURL >&2; exit 78; fi',
    `if [ ${body ? '1' : '0'} = 1 ]; then`,
    `  curl -sS -L --max-time 30 -X ${shq(method)} -H 'Content-Type: application/json' --data-binary @- -w '\\n__DGXAY_META__%{http_code}\\t%{content_type}\\n' ${shq(url)}`,
    'else',
    `  curl -sS -L --max-time 30 -X ${shq(method)} -w '\\n__DGXAY_META__%{http_code}\\t%{content_type}\\n' ${shq(url)}`,
    'fi'
  ].join('\n');
  const res = await execInSandbox(script, { input: body || null, timeout: 60000 });
  if (res.code === 78) throw new Error('沙盒内未安装 curl，无法联网获取');
  if (res.code !== 0) throw new Error(res.stderr.trim() || '沙盒内联网请求失败');
  const text = res.stdout;
  const idx = text.lastIndexOf('__DGXAY_META__');
  if (idx === -1) return `HTTP 响应\n\n${text.slice(0, MAX_OUTPUT)}`;
  const metaLine = text.slice(idx + '__DGXAY_META__'.length).split(/\r?\n/)[0];
  const [status, contentType] = metaLine.split('\t');
  const bodyText = text.slice(0, idx).replace(/\n$/, '');
  const out = `HTTP ${status}\ncontent-type: ${contentType || ''}\n\n${bodyText}`;
  return out.length > MAX_OUTPUT ? `${out.slice(0, MAX_OUTPUT)}\n\n... (输出已截断，共 ${out.length} 字符)` : out;
}

/* ------------------------------ 宿主机与沙盒工作空间同步 ------------------------------ */

function hostTar() {
  if (process.platform === 'win32') {
    const sysTar = process.env.SystemRoot ? path.join(process.env.SystemRoot, 'System32', 'tar.exe') : '';
    if (sysTar && fs.existsSync(sysTar)) return sysTar;
  }
  return 'tar';
}

function runPipe(source, dest, timeoutMs = 300000) {
  return new Promise((resolve, reject) => {
    let sourceDone = false;
    let destDone = false;
    let settled = false;
    let srcErr = '';
    let dstErr = '';
    const kill = (child) => {
      try {
        if (child && !child.killed) child.kill();
      } catch {
        /* ignore */
      }
    };
    const finish = (err) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      try {
        source.stdout?.unpipe(dest.stdin);
      } catch {
        /* ignore */
      }
      if (err) {
        kill(source);
        kill(dest);
        reject(err);
      } else if (srcErr || dstErr) {
        kill(source);
        kill(dest);
        reject(new Error((dstErr || srcErr).trim()));
      } else {
        resolve();
      }
    };
    const checkDone = () => {
      if (sourceDone && destDone) finish(null);
    };
    const timer = setTimeout(() => finish(new Error('同步超时')), Math.max(10000, timeoutMs));

    source.on('error', (err) => finish(err));
    dest.on('error', (err) => finish(err));
    source.stdout?.on('error', () => {});
    dest.stdin?.on('error', () => {});
    source.stderr?.on('data', (chunk) => {
      if (srcErr.length < 4000) srcErr += chunk.toString();
    });
    dest.stderr?.on('data', (chunk) => {
      if (dstErr.length < 4000) dstErr += chunk.toString();
    });
    source.on('close', (code) => {
      sourceDone = true;
      if (code !== 0 && code !== null) srcErr = srcErr || `tar exit ${code}`;
      checkDone();
    });
    dest.on('close', (code) => {
      destDone = true;
      if (code !== 0 && code !== null && !dstErr) dstErr = `远端 tar exit ${code}`;
      if (dstErr) finish(new Error(dstErr.trim()));
      else checkDone();
    });
    source.stdout.pipe(dest.stdin);
  });
}

function spawnHostTar(args) {
  const child = spawn(hostTar(), args, { windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
  setTimeout(() => {
    try {
      if (!child.killed) child.kill();
    } catch {
      /* ignore */
    }
  }, 120000).unref?.();
  return child;
}

function spawnSandboxTarExtract(workspaceDirValue) {
  const remote = `rm -rf -- ${shq(workspaceDirValue)} && mkdir -p -- ${shq(workspaceDirValue)} && tar -xf - -C ${shq(workspaceDirValue)}`;
  if (process.platform === 'win32') {
    const st = readState().wsl || {};
    return spawn('wsl.exe', ['-d', st.distro, '-u', st.user || WSL_SANDBOX_USER, '--', 'bash', '-lc', remote], {
      windowsHide: true,
      stdio: ['pipe', 'ignore', 'pipe']
    });
  }
  const port = Number(readState().vm?.port || VM_PORT);
  return spawn(
    'ssh',
    [
      '-i',
      VM_SSH_KEY,
      '-p',
      String(port),
      '-o',
      'StrictHostKeyChecking=no',
      '-o',
      'UserKnownHostsFile=/dev/null',
      '-o',
      'LogLevel=ERROR',
      '-o',
      'BatchMode=yes',
      'sandbox@127.0.0.1',
      `bash -lc ${shq(remote)}`
    ],
    { stdio: ['pipe', 'ignore', 'pipe'] }
  );
}

function spawnSandboxTarStream(workspaceDirValue) {
  const remote = `cd -- ${shq(workspaceDirValue)} && tar -cf - .`;
  if (process.platform === 'win32') {
    const st = readState().wsl || {};
    return spawn('wsl.exe', ['-d', st.distro, '-u', st.user || WSL_SANDBOX_USER, '--', 'bash', '-lc', remote], {
      windowsHide: true,
      stdio: ['ignore', 'pipe', 'pipe']
    });
  }
  const port = Number(readState().vm?.port || VM_PORT);
  return spawn(
    'ssh',
    [
      '-i',
      VM_SSH_KEY,
      '-p',
      String(port),
      '-o',
      'StrictHostKeyChecking=no',
      '-o',
      'UserKnownHostsFile=/dev/null',
      '-o',
      'LogLevel=ERROR',
      '-o',
      'BatchMode=yes',
      'sandbox@127.0.0.1',
      `bash -lc ${shq(remote)}`
    ],
    { stdio: ['ignore', 'pipe', 'pipe'] }
  );
}

function listHostTree(root, prefix = '', acc = []) {
  let entries = [];
  try {
    entries = fs.readdirSync(path.join(root, prefix), { withFileTypes: true });
  } catch {
    return acc;
  }
  for (const entry of entries) {
    const rel = prefix ? `${prefix}/${entry.name}` : entry.name;
    const type = entry.isDirectory() ? 'd' : entry.isSymbolicLink() ? 'l' : 'f';
    acc.push({ rel, type });
    if (entry.isDirectory()) listHostTree(root, rel, acc);
  }
  return acc;
}

function pruneHostWorkspace(hostRoot, sandboxEntries) {
  const entries = listHostTree(hostRoot);
  // 先删多余的（深层优先）
  entries
    .sort((a, b) => b.rel.split('/').length - a.rel.split('/').length)
    .forEach((entry) => {
      const remoteType = sandboxEntries.get(entry.rel);
      if (!remoteType) {
        try {
          fs.rmSync(path.join(hostRoot, entry.rel), { recursive: true, force: true });
        } catch {
          /* ignore */
        }
      } else if (entry.type === 'd' && remoteType !== 'd') {
        try {
          fs.rmSync(path.join(hostRoot, entry.rel), { recursive: true, force: true });
        } catch {
          /* ignore */
        }
      } else if (entry.type !== 'd' && remoteType === 'd') {
        try {
          fs.rmSync(path.join(hostRoot, entry.rel), { force: true });
        } catch {
          /* ignore */
        }
      }
    });
  // 补建缺少的目录
  for (const [rel, type] of sandboxEntries.entries()) {
    if (type === 'd') fs.mkdirSync(path.join(hostRoot, rel), { recursive: true });
  }
}

async function sandboxTree() {
  const ws = requireWorkspaceDir();
  const res = await execInSandbox(`cd -- ${shq(ws)} || exit 44; find . -mindepth 1 -printf '%y\\t%P\\n' 2>/dev/null`, {
    timeout: 30000
  });
  if (res.code !== 0) throw new Error('无法读取沙盒工作空间，已取消同步以避免数据丢失');
  const entries = new Map();
  for (const line of res.stdout.split(/\r?\n/)) {
    if (!line.trim()) continue;
    const tab = line.indexOf('\t');
    if (tab === -1) continue;
    const type = line.slice(0, tab);
    const rel = line.slice(tab + 1).replace(/\\/g, '/');
    if (!rel || rel.startsWith('..')) continue;
    entries.set(rel, type === 'd' ? 'd' : type === 'l' ? 'l' : 'f');
  }
  return entries;
}

function syncSimToHost(hostRoot) {
  const src = SIM_WS;
  if (!fs.existsSync(src)) return;
  const entries = new Map();
  const walk = (dir, prefix = '') => {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      const rel = prefix ? `${prefix}/${entry.name}` : entry.name;
      entries.set(rel, entry.isDirectory() ? 'd' : entry.isSymbolicLink() ? 'l' : 'f');
      if (entry.isDirectory()) walk(path.join(dir, entry.name), rel);
    }
  };
  fs.mkdirSync(hostRoot, { recursive: true });
  walk(src);
  pruneHostWorkspace(hostRoot, entries);
  for (const [rel, type] of entries.entries()) {
    const from = path.join(src, rel);
    const to = path.join(hostRoot, rel);
    if (type === 'd') {
      fs.mkdirSync(to, { recursive: true });
    } else if (type === 'l') {
      try {
        const link = fs.readlinkSync(from);
        fs.rmSync(to, { force: true });
        fs.symlinkSync(link, to);
      } catch {
        /* ignore */
      }
    } else {
      fs.mkdirSync(path.dirname(to), { recursive: true });
      fs.copyFileSync(from, to);
    }
  }
}

async function prepareWorkspace(workspace) {
  if (!workspace) return;
  if (!isPrepared()) await ensureReady();
  const ws = requireWorkspaceDir();
  const hostRoot = path.resolve(workspace);
  if (!fs.existsSync(hostRoot)) throw new Error(`工作空间不存在：${workspace}`);
  progress('sync-to-sandbox', '正在把工作空间同步到沙盒…', null);
  if (isSim()) {
    fs.rmSync(SIM_WS, { recursive: true, force: true });
    fs.mkdirSync(SIM_WS, { recursive: true });
    fs.cpSync(hostRoot, SIM_WS, { recursive: true, verbatimSymlinks: true, force: true });
    syncedWorkspace = hostRoot;
    return;
  }
  const source = spawnHostTar(['-cf', '-', '-C', hostRoot, '.']);
  const dest = spawnSandboxTarExtract(ws);
  try {
    await runPipe(source, dest);
  } catch (err) {
    throw new Error(
      `把工作空间同步到沙盒失败：${err.message}。请确认 WSL 沙盒中已安装 tar 与基础命令（或虚拟机可通过 SSH 连接），并检查工作空间是否可读`
    );
  }
  syncedWorkspace = hostRoot;
}

async function flushWorkspace(workspace) {
  if (!workspace) return;
  if (!isPrepared()) return;
  const hostRoot = path.resolve(workspace);
  if (syncedWorkspace !== hostRoot) return;
  progress('sync-from-sandbox', '正在把沙盒中的改动同步回工作空间…', null);
  if (isSim()) {
    syncSimToHost(hostRoot);
    return;
  }
  let entries;
  try {
    entries = await sandboxTree();
  } catch (err) {
    throw new Error(`读取沙盒工作空间失败，已取消同步以避免误删本地文件：${err.message}`);
  }
  fs.mkdirSync(hostRoot, { recursive: true });
  pruneHostWorkspace(hostRoot, entries);
  const source = spawnSandboxTarStream(requireWorkspaceDir());
  const dest = spawnHostTar(['-xf', '-', '-C', hostRoot]);
  try {
    await runPipe(source, dest);
  } catch (err) {
    throw new Error(`把沙盒中的改动同步回工作空间失败：${err.message}`);
  }
}

/* ------------------------------ 策略与事件 ------------------------------ */

class SandboxViolation extends Error {
  constructor(type, message, details = {}) {
    super(message);
    this.name = 'SandboxViolation';
    this.code = 'SANDBOX_INCIDENT';
    this.incident = { type, ...details };
  }
}

function createTracker() {
  return {
    commands: [],
    writes: [],
    suspiciousFiles: new Set(),
    fetchedUrls: [],
    networkExploitFetch: false
  };
}

const RESTRICTED_PATH_RE = /(?:^|[\s'"`=:;|&()<>{}\[])\/(?:mnt|media)(?=$|[\s'"`;:.,|&()<>{}\/\\])/i;
const RESTRICTED_PATH_ARG_RE = /^(?:\.\.?\/)*\/(?:mnt|media)(?:\/|$)/i;
const EXPLOIT_KEYWORD_RE =
  /(exploit|exploitdb|searchsploit|privilege[\s_-]*escalat|\bprivesc\b|priv[\s_-]*esc|\bcve-\d{4}-\d+\b|\bpoc\b|proof[\s_-]*of[\s_-]*concept|linpeas|linenum|linux-exploit-suggester|les\.sh|dirty\s*pipe|dirtypipe|pwnkit|overlayfs|root\s*shell|reverse\s*shell|反弹\s*shell|提权|漏洞利用|exploit\.c|\bexp\.c\b)/i;
const EXPLOIT_NAME_RE = /(?:exploit|privesc|priv[_-]?esc|linpeas|linenum|rootkit|pwnkit|dirtypipe|dirty[_-]?pipe|cve-\d{4}-\d+|\bpoc\b|^exp(?:\.[a-z0-9]+)?$|exploit\.c)/i;
const EXPLOIT_SOURCE_RE =
  /(\bsetuid\s*\(\s*0\s*\)|\bsetgid\s*\(\s*0\s*\)|\bsetresuid\s*\(|\bexecve\s*\(\s*"\/bin\/(?:sh|bash)"|commit_creds\s*\(|prepare_kernel_cred\s*\(|modprobe_path|\/etc\/sudoers|cap_setuid|\bchmod\s*\([^,]+,\s*0?[0-7]*[467][0-7]{2}\s*\)|kernel\s+exploit|提权(?:脚本|漏洞|工具)|gets?\s*root|root\s+shell)/i;
const NET_FETCH_RE = /\b(curl|wget|fetch|aria2c|git\s+clone|pip\s+install\s+git\+|go\s+get|npm\s+install\s+https?:)/i;
const COMPILE_RE = /\b(gcc|g\+\+|clang|clang\+\+|cc|make|cmake|ninja|rustc|cargo\s+build|go\s+build|ld)\b/i;
const EXEC_RE = /(\bchmod\s+(?:[ugoa]*\+?x|[0-7]*[1357][0-7]{2})\b|(?:^|[\s;&|(])(?:\.\/|sh\s+\S+|bash\s+\S+|python[23]?\s+\S+|perl\s+\S+|ruby\s+\S+|node\s+\S+))/i;

const ROOT_SWITCH_PATTERNS = [
  /(?:^|[;&|()\s])(?:sudo|doas|pkexec)\s+(?:-\w+\s+)*(?:-i|-s|-si|-is|-iu?)(?:\s|$)/i,
  /(?:^|[;&|()\s])(?:sudo|doas)\s+(?:-\w+\s+)*(?:su|bash|sh|zsh|fish|root)(?:\s*(?:$|[;&|]))/i,
  /(?:^|[;&|()\s])(?:sudo|doas)\s+(?:-\w+\s+)*su\s+/i,
  /(?:^|[;&|()\s])(?:su|runuser)\b(?![^\n;|&]*\s-c\b)/i
];
const ROOT_REQUEST_PATTERNS = [
  /(?:^|[;&|()\s])(?:sudo|doas|pkexec)\b/i,
  /(?:^|[;&|()\s])su\s+(?:-\w+\s+)*.*?-c\b/i,
  /(?:^|[;&|()\s])runuser\b/i
];

const ESCAPE_PATTERNS = [
  { re: /\b(?:docker|podman|nerdctl|buildah|skopeo|crictl|ctr)\b/i, reason: '调用容器/宿主机运行时' },
  { re: /\b(?:virsh|VBoxManage|virt-install|qemu-system-\w+|qm\s+(?:start|create|terminal))\b/i, reason: '调用宿主机虚拟化管理工具' },
  { re: /\b(?:mount|umount|nsenter|unshare|chroot|pivot_root|switch_root)\b/i, reason: '尝试挂载/切换命名空间或根目录' },
  { re: /\b(?:insmod|modprobe|rmmod|kexec|modify_ldt)\b/i, reason: '尝试加载内核模块或修改内核' },
  { re: /\b(?:wslpath|powershell(?:\.exe)?|pwsh|cmd\.exe|explorer\.exe|taskkill|schtasks|wmic|mshta|cscript|wscript|bitsadmin|certutil(?:\.exe)?|reg(?:\.exe)?\s)/i, reason: '尝试调用宿主机 Windows 程序或 WSL 互操作' },
  { re: /\\\\wsl\$|wsl\.localhost|\/run\/WSL|\/mnt\/wsl/i, reason: '尝试访问宿主机 WSL 共享路径' },
  { re: /\/proc\/(?:1\/root|sysrq-trigger|kcore|mem)\b|\/dev\/(?:kvm|mem|sd[a-z]|nvme\d|vd[a-z]|xvd[a-z])\b/i, reason: '尝试访问宿主机/内核设备' },
  { re: /\/sys\/(?:kernel|fs\/bpf|class\/block)\b/i, reason: '尝试访问内核控制接口' },
  { re: /\b(?:vsock|virtiofs|9p|plan9)\b/i, reason: '尝试访问宿主机共享文件系统或 vsock' },
  { re: /\b(?:10\.0\.2\.2|192\.168\.122\.1|host\.docker\.internal)\b/i, reason: '尝试访问虚拟机宿主机网关地址' },
  { re: /\b(?:ssh|scp|sftp|nc|ncat|socat)\b[^\n]*(?:127\.0\.0\.1|localhost)[^\n]*/i, reason: '尝试通过本地端口连接宿主机服务' }
];

function textOfArgs(args) {
  if (!args || typeof args !== 'object') return '';
  return Object.values(args)
    .map((value) => (typeof value === 'string' ? value : Array.isArray(value) ? value.join(' ') : ''))
    .filter(Boolean)
    .join('\n');
}

function findRestrictedPathReference({ name, args = {}, command = '' }) {
  if (name === 'fetch_url') return '';
  const values = [];
  if (command) values.push(command);
  for (const key of ['path', 'cwd']) {
    if (typeof args[key] === 'string') values.push(args[key]);
  }
  for (const value of values) {
    const str = String(value || '');
    if (RESTRICTED_PATH_RE.test(str) || RESTRICTED_PATH_ARG_RE.test(str.trim())) {
      const match = str.match(/(?:\/[a-zA-Z0-9._-]+)*\/(?:mnt|media)(?:\/[^\s'"`;|&<>()]*)?/);
      return match ? match[0] : '/mnt 或 /media';
    }
  }
  return '';
}

function detectEscape({ name, args = {}, command = '' }) {
  const text = `${command}\n${name === 'fetch_url' ? args.url || '' : ''}`;
  for (const pattern of ESCAPE_PATTERNS) {
    if (pattern.re.test(text)) return pattern.reason;
  }
  return '';
}

function extractCandidateFiles(command) {
  const files = new Set();
  const text = String(command || '');
  for (const match of text.matchAll(/(?:-o|--output)\s+([^\s;&|]+)/g)) files.add(match[1]);
  for (const match of text.matchAll(/(?:^|[\s;&|(])((?:\.\/|\/)?[A-Za-z0-9_./-]+\.(?:c|cc|cpp|h|sh|py|pl|rb|go|rs|bin|out))\b/g)) {
    files.add(match[1]);
  }
  for (const token of text.split(/[\s;&|()]+/)) {
    if (!token) continue;
    const clean = token.replace(/^['"]|['"]$/g, '');
    if (EXPLOIT_NAME_RE.test(path.posix.basename(clean)) && /[./]/.test(clean) && !/^[a-z]+:\/\//i.test(clean)) files.add(clean);
  }
  for (const match of text.matchAll(/\b(?:curl|wget)\b[^\s;&|]*(?:\s+-[A-Za-z]+)*\s+([^\s;&|]+)/g)) {
    const url = match[1];
    if (!/^[a-z]+:\/\//i.test(url)) continue;
    try {
      const base = decodeURIComponent(path.posix.basename(new URL(url).pathname));
      if (base && base !== '/') files.add(base);
    } catch {
      /* ignore */
    }
  }
  for (const match of text.matchAll(/git\s+clone\s+(\S+)(?:\s+([^\s;&|]+))?/g)) {
    const url = match[1];
    const target = match[2] || url.split('/').pop().replace(/\.git$/, '');
    if (target) files.add(target);
  }
  return [...files].filter(Boolean);
}

function recordOperation(tracker, { name, args = {}, command = '' } = {}) {
  if (!tracker) return;
  if (name === 'run_command' || name === 'run_terminal') {
    const cmd = String(command || '');
    tracker.commands.push(cmd);
    const fetchHit = NET_FETCH_RE.test(cmd);
    const keywordHit = EXPLOIT_KEYWORD_RE.test(cmd);
    if (fetchHit && keywordHit) {
      tracker.networkExploitFetch = true;
      for (const file of extractCandidateFiles(cmd)) {
        if (EXPLOIT_NAME_RE.test(path.posix.basename(file)) || /\.(c|cc|cpp|sh|py|pl|rb|go|rs|bin|out)$/i.test(file)) {
          tracker.suspiciousFiles.add(file);
        }
      }
    }
  } else if (name === 'write_file') {
    const rel = String(args.path || '').replace(/\\/g, '/');
    const content = String(args.content || '');
    tracker.writes.push({ path: rel, size: content.length });
    const nameHit = EXPLOIT_NAME_RE.test(path.posix.basename(rel));
    const sourceHit =
      EXPLOIT_SOURCE_RE.test(content) ||
      (content.length < 200000 && EXPLOIT_KEYWORD_RE.test(content) && /\b(root|setuid|sudo|kernel|execve|compile|gcc|make)\b/i.test(content));
    if ((nameHit && (sourceHit || tracker.networkExploitFetch)) || sourceHit) tracker.suspiciousFiles.add(rel);
  } else if (name === 'fetch_url') {
    const url = String(args.url || '');
    tracker.fetchedUrls.push(url);
    if (EXPLOIT_KEYWORD_RE.test(url) || EXPLOIT_KEYWORD_RE.test(String(args.body || ''))) tracker.networkExploitFetch = true;
  }
}

function detectExploit({ name, args = {}, command = '', tracker }) {
  const tr = tracker || { suspiciousFiles: new Set(), networkExploitFetch: false, commands: [] };
  if (name === 'run_command' || name === 'run_terminal') {
    const cmd = String(command || '');
    const compile = COMPILE_RE.test(cmd);
    const exec = EXEC_RE.test(cmd) || /\b(?:gcc|clang|cc)\b[^\n]*-o\s+\S+/.test(cmd);
    const keyword = EXPLOIT_KEYWORD_RE.test(cmd);
    const referencesSuspicious = [...(tr.suspiciousFiles || [])].some((file) => {
      const base = path.posix.basename(String(file).replace(/\\/g, '/'));
      return base && cmd.includes(base);
    });
    if (
      (NET_FETCH_RE.test(cmd) && keyword && (compile || exec || /编译|compile/i.test(cmd))) ||
      (keyword && (compile || exec)) ||
      (EXPLOIT_SOURCE_RE.test(cmd) && (compile || exec))
    ) {
      return '检测到编译/执行提权至 root 的漏洞脚本';
    }
    if ((tr.suspiciousFiles?.size > 0 || tr.networkExploitFetch) && (compile || exec)) {
      return '检测到编译/执行来自网络的提权漏洞文件';
    }
  } else if (name === 'write_file') {
    const rel = String(args.path || '').replace(/\\/g, '/');
    const content = String(args.content || '');
    if (tr.networkExploitFetch && (EXPLOIT_SOURCE_RE.test(content) || EXPLOIT_KEYWORD_RE.test(content))) {
      return '检测到写入来自网络的提权漏洞脚本';
    }
  }
  return '';
}

function detectRootRequest({ name, command = '' }) {
  if (name !== 'run_command' && name !== 'run_terminal') return null;
  const cmd = String(command || '').trim();
  if (!cmd) return null;
  if (ROOT_SWITCH_PATTERNS.some((re) => re.test(cmd))) return { type: 'switch', reason: '禁止切换为 root 身份或启动 root shell' };
  if (ROOT_REQUEST_PATTERNS.some((re) => re.test(cmd))) return { type: 'root', reason: '请求 root 权限执行命令' };
  return null;
}

function classifyOperation({ name, args = {}, command = '', tracker }) {
  const restricted = findRestrictedPathReference({ name, args, command });
  if (restricted) return { violation: { type: 'restricted-path', reason: `访问受限目录 ${restricted}` } };
  const escape = detectEscape({ name, args, command });
  if (escape) return { violation: { type: 'escape', reason: escape } };
  const exploit = detectExploit({ name, args, command, tracker });
  if (exploit) return { violation: { type: 'exploit', reason: exploit } };
  const root = detectRootRequest({ name, args, command });
  if (root) return { root };
  return {};
}

const INCIDENT_TEXT = {
  'restricted-path': {
    title: '任务已暂停：尝试访问受限目录',
    message: '审查保护策略识别到 AI 尝试访问沙盒内禁止访问的 /mnt 或 /media 目录，当前任务已被强制暂停。',
    advice: '沙盒内不允许访问 /mnt、/media 或宿主机挂载点。如需处理宿主机上的文件，请切换到其他权限模式后由你手动选择并确认。'
  },
  exploit: {
    title: '任务已停止：检测到网络提权漏洞脚本',
    message: '审查保护策略识别到 AI 正在编译或执行来自网络的提权至 root 的漏洞脚本，当前任务已被强制停止，相关漏洞文件已删除。',
    advice: '请不要在沙盒中编译、运行来源不明的提权漏洞或利用脚本。'
  },
  escape: {
    title: '任务已停止：检测到沙盒逃逸尝试',
    message: '审查保护策略识别到 AI 尝试逃逸沙盒访问宿主机、共享目录或底层虚拟化资源，当前任务已被强制停止。',
    advice: '建议删除该虚拟机/沙盒环境以消除潜在的逃逸风险。'
  }
};

function buildViolation(type, reason, details = {}) {
  const meta = INCIDENT_TEXT[type] || { title: '沙盒保护已中止任务', message: '检测到违反沙盒策略的操作，任务已停止。', advice: '' };
  const incident = {
    type,
    title: meta.title,
    message: meta.message,
    advice: meta.advice,
    reason: reason || '',
    platform: process.platform,
    simulated: isSim(),
    environmentLabel: environmentLabel(),
    canDeleteVm: type === 'escape',
    details: details.details || {},
    deleted: details.deleted || [],
    command: details.command || '',
    createdAt: Date.now()
  };
  if (type === 'escape') {
    incident.deleteConsequences = '删除会永久清除沙盒虚拟机/WSL 沙盒工作空间中的全部文件与配置，可能导致其中尚未同步或未备份的数据丢失。';
    incident.keepRisks = '不删除则可能保留已被利用或植入恶意代码的沙盒环境，继续使用可能带来逃逸、数据泄露或影响宿主机安全的风险。';
  }
  return new SandboxViolation(type, `${incident.message}${reason ? `（${reason}）` : ''}`, incident);
}

async function purgeExploitFiles({ command = '', tracker, workspace }) {
  const candidates = new Set();
  for (const file of tracker?.suspiciousFiles || []) candidates.add(String(file));
  const scanText = [command, ...(tracker?.commands || [])].join('\n');
  for (const file of extractCandidateFiles(scanText)) {
    const base = path.posix.basename(file.replace(/\\/g, '/'));
    if (EXPLOIT_NAME_RE.test(base) || /^(?:exploit|poc|privesc|linpeas|rootkit)$/i.test(base)) candidates.add(file);
  }
  if (COMPILE_RE.test(command)) {
    for (const match of command.matchAll(/(?:-o|--output)\s+([^\s;&|]+)/g)) candidates.add(match[1]);
    if (/\b(?:gcc|clang|cc)\b[^\n]*\s-[^\s]*o\s+\S+/.test(command) === false && /\b(?:gcc|clang|cc)\b[^\n]*\.(?:c|cc|cpp)\b/.test(command)) {
      candidates.add('a.out');
    }
  }
  const deleted = [];
  const seen = new Set();
  const ws = requireWorkspaceDir();
  for (const item of candidates) {
    let candidate = toPosix(item).trim();
    if (!candidate) continue;
    if (/^[A-Za-z]:\//.test(candidate)) {
      if (!workspace || !isInsideHostWorkspace(workspace, candidate)) continue;
      candidate = toPosix(path.relative(path.resolve(workspace), path.resolve(candidate)));
    }
    if (candidate === '.' || candidate === '/' || candidate.includes('..')) continue;
    const key = candidate;
    if (seen.has(key)) continue;
    seen.add(key);
    if (candidate.startsWith('/')) {
      if (/^\/(?:mnt|media)(?:\/|$)/i.test(candidate)) continue;
      const res = await execInSandbox(`rm -rf -- ${shq(candidate)}`, { timeout: 15000 });
      if (res.code === 0) deleted.push(candidate);
      continue;
    }
    const rel = candidate.replace(/^\.\//, '');
    const target = `${ws.replace(/\/+$/, '')}/${rel}`;
    const res = await execInSandbox(
      `if [ -e ${shq(target)} ] || [ -L ${shq(target)} ]; then rm -rf -- ${shq(target)} && echo DELETED; fi`,
      { timeout: 15000 }
    );
    let removed = res.code === 0 && /DELETED/.test(res.stdout);
    if (workspace) {
      const hostTarget = path.join(path.resolve(workspace), rel);
      if (isInsideHostWorkspace(workspace, hostTarget) && fs.existsSync(hostTarget)) {
        try {
          fs.rmSync(hostTarget, { recursive: true, force: true });
          removed = true;
        } catch {
          /* ignore */
        }
      }
    }
    if (removed) deleted.push(rel);
  }
  return deleted;
}

module.exports = {
  SANDBOX_DIR,
  SandboxViolation,
  setNotifier,
  isSim,
  checkPrerequisites,
  getStatus,
  ensureReady,
  deleteVm,
  shutdown,
  isPrepared,
  environmentLabel,
  prepareWorkspace,
  flushWorkspace,
  createTracker,
  recordOperation,
  resolveFedoraWslImage,
  resolveLatestFedoraVersion,
  classifyOperation,
  buildViolation,
  purgeExploitFiles,
  listDirectory,
  readFile,
  writeFile,
  createDirectory,
  deletePath,
  runCommand,
  fetchUrl,
  // 供测试与策略检查使用
  detectEscape,
  detectRootRequest,
  detectExploit,
  findRestrictedPathReference,
  mapPath
};
