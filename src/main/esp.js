'use strict';
const fs = require('fs');
const path = require('path');
const os = require('os');
const crypto = require('crypto');
const run = require('util').promisify(require('child_process').execFile);
const cfg = require('./config');
const bin = path.join(path.dirname(process.execPath), 'esp32', 'esptool.exe');
const installed = () => process.platform === 'win32' && fs.existsSync(bin);
const scan =
  "$ErrorActionPreference='Stop'; [Console]::OutputEncoding=[Text.Encoding]::UTF8; Get-CimInstance Win32_PnPEntity -Filter \"PNPClass='Ports'\" | Where-Object { $_.Name -match '\\(COM\\d+\\)' -and $_.Present -and $_.DeviceID -match 'VID_(303A|10C4|1A86|0403|067B)' } | Select-Object Name,DeviceID | ConvertTo-Json -Compress";
const options = { windowsHide: true, timeout: 12000, maxBuffer: 1024 * 1024 };
async function ports() {
  if (!installed()) return [];
  const shell = path.join(process.env.SystemRoot, 'System32', 'WindowsPowerShell', 'v1.0', 'powershell.exe');
  const { stdout } = await run(shell, ['-NoProfile', '-NonInteractive', '-Command', scan], options);
  return [].concat(JSON.parse(stdout.trim() || '[]')).map((d) => ({
    id: crypto.createHash('sha256').update(d.DeviceID).digest('hex').slice(0, 16),
    port: d.Name.match(/\((COM\d+)\)/i)[1].toUpperCase(),
    name: d.Name.slice(0, 120),
    native: /VID_303A/i.test(d.DeviceID)
  }));
}
function preferences() {
  return cfg.readConfig().esp || {};
}
function identify(output) {
  const model = output.match(/\bESP32(?:-[A-Za-z0-9]+)*/i)?.[0];
  const mac = output.match(/\b(?:[0-9a-f]{2}:){5}[0-9a-f]{2}\b/i)?.[0];
  if (!model || !mac) throw Error('未识别到 ESP32 芯片和 MAC 地址，未写入');
  return {
    model,
    fingerprint: crypto.createHash('sha256').update(mac.toLowerCase()).digest('hex').slice(0, 16)
  };
}
async function probe(port) {
  const { stdout } = await run(bin, ['--port', port, 'read-mac'], { ...options, timeout: 30000 });
  return identify(stdout);
}
async function status() {
  const devices = await ports();
  const { history = [], selected = '' } = preferences();
  const past = history.filter((d) => !devices.some((p) => p.id === d.id));
  for (const d of devices) {
    const previous = history.find((h) => h.id === d.id);
    if (previous?.model) Object.assign(d, { model: previous.model, fingerprint: previous.fingerprint });
  }
  const updated = devices
    .map((d) => ({ ...d, lastSeen: Date.now() }))
    .concat(past)
    .slice(0, 60);
  if (devices.length) cfg.saveConfig({ esp: { history: updated } });
  return { installed: installed(), devices, past, selected };
}
async function select(id) {
  if (busy) throw Error('设备正忙');
  if (id) {
    const device = (await ports()).find((d) => d.id === id);
    if (!device) throw Error('串口已断开，请刷新');
    const chip = await probe(device.port);
    const history = (preferences().history || []).filter((d) => d.id !== id);
    history.unshift({ ...device, ...chip, lastSeen: Date.now() });
    cfg.saveConfig({ esp: { selected: id, history } });
  } else cfg.saveConfig({ esp: { selected: '' } });
  return status();
}
async function target() {
  const { selected } = preferences();
  if (!installed() || !selected) return null;
  return (await status()).devices.find((d) => d.id === selected && d.fingerprint) || null;
}
function prompt(d) {
  return d
    ? '用户选定的 ESP32 串口 ' +
        d.port +
        '，上次识别型号 ' +
        d.model +
        '，标识 ' +
        d.fingerprint +
        '。串口不代表已确认芯片型号。仅按用户明确要求调用 flash_esp32 烧录工作区二进制，须明确地址。不要用终端绕过此工具。'
    : '';
}
async function prepare(workspace, images) {
  if (!workspace || !Array.isArray(images) || !images.length || images.length > 12)
    throw Error('需提供 1 至 12 个固件段');
  const root = await fs.promises.realpath(workspace);
  const result = [];
  let total = 0;
  for (const { path: file, offset } of images) {
    if (typeof offset !== 'string' || !/^0x[0-9a-f]{1,8}$/i.test(offset)) throw Error('需要十六进制烧录地址');
    const real = await fs.promises.realpath(path.resolve(root, file));
    const rel = path.relative(root, real);
    if (rel.startsWith('..') || path.isAbsolute(rel) || !/\.bin$/i.test(rel))
      throw Error('仅允许工作区内的 .bin 文件');
    const stat = await fs.promises.stat(real);
    total += stat.size;
    if (!stat.isFile() || !stat.size || total > 64 * 1024 * 1024) throw Error('无效固件大小');
    const data = await fs.promises.readFile(real);
    const sha256 = crypto.createHash('sha256').update(data).digest('hex');
    const start = Number(offset);
    if (
      data.length !== stat.size ||
      start + data.length > 0x100000000 ||
      result.some((f) => start < Number(f.offset) + f.data.length && Number(f.offset) < start + data.length)
    ) {
      throw Error('固件长度变化或烧录地址重叠、越界');
    }
    result.push({ path: rel, offset, sha256, data });
  }
  return result;
}
async function authorize(permission, request, args) {
  if (permission === 'normal') {
    if (!(await request?.({ name: 'flash_esp32', args }))) throw Error('烧录未获同意，请勿重试');
  } else if (!['auto', 'sandbox', 'full'].includes(permission)) throw Error('当前权限禁止烧录');
}
let busy = false;
async function flash(args, ctx) {
  if (busy) throw Error('正在烧录');
  busy = true;
  let temp;
  try {
    const device = await target();
    if (!device || device.id !== ctx.espTarget?.id || device.port !== ctx.espTarget.port)
      throw Error('设备未选定或已变动，请在设置中重新选择');
    const files = await prepare(ctx.workspace, args.images);
    await authorize(ctx.permission, ctx.requestApproval, {
      port: device.port,
      device: device.id,
      images: files.map(({ path, offset, sha256 }) => ({ path, offset, sha256 }))
    });
    if (ctx.signal?.aborted) throw Error('已停止');
    const current = await target();
    if (current?.id !== device.id || current.port !== device.port) throw Error('烧录目标已变更');
    temp = await fs.promises.mkdtemp(path.join(os.tmpdir(), 'dcb-esp-'));
    const params = ['--port', device.port];
    const chip = await probe(device.port);
    if (chip.fingerprint !== ctx.espTarget.fingerprint || chip.fingerprint !== current.fingerprint) {
      throw Error('芯片已更换，请重新选择目标');
    }
    params.push('write-flash');
    for (const f of files) {
      const name = path.join(temp, params.length + '.bin');
      await fs.promises.writeFile(name, f.data, { flag: 'wx' });
      params.push(f.offset, name);
    }
    if (ctx.signal?.aborted) throw Error('已停止');
    if (ctx.permission !== cfg.readConfig().ui.permission || preferences().selected !== device.id)
      throw Error('设备或权限已变动');
    const result = await run(bin, params, { ...options, timeout: 600000 });
    return result.stdout.slice(-1800);
  } finally {
    busy = false;
    if (temp) await fs.promises.rm(temp, { recursive: true, force: true }).catch(() => {});
  }
}
module.exports = { status, select, target, prompt, flash, prepare, authorize, installed, identify };
