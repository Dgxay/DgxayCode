const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const os = require('node:os');

test('device history, approval and board identity with a simulated Windows serial adapter', async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'esp-test-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const config = { ui: { permission: 'normal' } };
  let online = true,
    mac = 'aa:bb:cc:dd:ee:ff',
    writes = 0;
  const fake = (file, args, options, cb) => {
    if (file.endsWith('powershell.exe'))
      return cb(null, {
        stdout: online ? JSON.stringify({ Name: 'USB (COM9)', DeviceID: 'VID_303A_1234' }) : ''
      });
    assert.equal(args[1], 'COM9');
    if (args[2] === 'read-mac') return cb(null, { stdout: 'Chip type: ESP32-S3\nMAC: ' + mac });
    assert.equal(args[2], 'write-flash');
    assert.equal(args[3], '0x10000');
    assert.equal(fs.readFileSync(args[4], 'utf8'), 'example');
    writes++;
    cb(null, { stdout: 'ok' });
  };
  const m = { exports: {} };
  vm.runInNewContext(fs.readFileSync(require.resolve('../src/main/esp'), 'utf8'), {
    module: m,
    process: { platform: 'win32', execPath: 'mock', env: { SystemRoot: 'windows' } },
    require(name) {
      if (name === 'child_process') return { execFile: fake };
      if (name === 'fs') return { ...fs, existsSync: () => true };
      if (name === './config')
        return {
          readConfig: () => config,
          saveConfig: (patch) => {
            config.esp = { ...config.esp, ...patch.esp };
          }
        };
      return require(name);
    }
  });
  const esp = m.exports;
  const { devices } = await esp.status();
  await esp.select(devices[0].id);
  const espTarget = await esp.target();
  assert.equal(espTarget.model, 'ESP32-S3');
  fs.writeFileSync(path.join(dir, 'demo.bin'), 'example');
  const args = { images: [{ path: 'demo.bin', offset: '0x10000' }] };
  const ctx = { workspace: dir, espTarget, permission: 'normal', requestApproval: async () => false };
  await assert.rejects(esp.flash(args, ctx), /未获同意/);
  assert.equal(writes, 0);
  let approvals = 0;
  ctx.requestApproval = async (op) => {
    approvals++;
    assert.equal(op.args.port, 'COM9');
    return true;
  };
  for (const p of ['normal', 'auto', 'sandbox', 'full']) {
    config.ui.permission = ctx.permission = p;
    assert.equal(await esp.flash(args, ctx), 'ok');
  }
  assert.equal(approvals, 1);
  assert.equal(writes, 4);
  mac = '01:02:03:04:05:06';
  await assert.rejects(esp.flash(args, ctx), /已更换/);
  assert.equal(writes, 4);
  online = false;
  assert.equal(await esp.target(), null);
  assert.equal((await esp.status()).past[0].model, 'ESP32-S3');
});
