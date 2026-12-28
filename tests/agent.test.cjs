const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const root = fs.mkdtempSync(path.join(require('os').tmpdir(), 'dcb-test-'));
process.env.DCB_HOME = path.join(root, '.dcb');
const graph = require('../src/main/graph');
const memory = require('../src/main/memory');
const esp = require('../src/main/esp');
const verify = require('../src/main/verify');
const tools = require('../src/main/tools');
const write = (name, s) => fs.writeFileSync(path.join(root, name), s);
test.after(() => fs.rmSync(root, { recursive: true, force: true }));

test('AST resolves aliases, imported dependencies and callers', async () => {
  write('lib.ts', 'export function add(n:number){return n+1}');
  write('use.ts', "import {add as plus} from './lib'; export function demo(){return plus(1)}");
  write('lib.js', 'exports.other=()=>1');
  write('use.js', "const {other}=require('./lib.js'); function caller(){other()}");
  const text = await graph(root, '');
  assert.match(text, /use.ts imports lib.ts/);
  assert.match(text, /demo → lib.ts:1#add/);
  assert.doesNotMatch(await graph(root, 'add'), /fn use.ts/);
});
test('memory isolates workspaces, omits secrets and tracks shell file changes', async () => {
  const before = await verify.snapshot(root);
  write('new.js', 'const secret=1');
  const dirty = new Set();
  await verify.changes(root, before, dirty);
  assert.ok(dirty.has('new.js'));
  await memory.record(root, {
    op: 'run_command',
    command: 'npm test --token=hiddenValue',
    code: 1,
    ok: false
  });
  assert.match(await memory.index(root), /new.js/);
  assert.doesNotMatch(JSON.stringify(await memory.recent(root)), /hiddenValue|const secret/);
  assert.equal(await memory.index(root + '/other'), '');
});
test('real compiler error then success and normal permission denial', async () => {
  const check = (permission) =>
    verify.run(
      { workspace: root, permission, requestApproval: async () => false },
      new Set(['new.js']),
      () => {},
      tools.execute
    );
  write('new.js', 'const =');
  assert.equal((await check('full')).ok, false);
  write('new.js', 'const x=3');
  assert.equal((await check('full')).ok, true);
  assert.ok((await check('normal')).denied);
});
test('flash permission matrix, target requirement and firmware boundary', async () => {
  let count = 0;
  const ask = async () => {
    count++;
    return true;
  };
  for (const p of ['auto', 'sandbox', 'full', 'normal']) {
    await esp.authorize(p, ask, {});
    assert.ok(tools.toolsFor(p, { espTarget: {} }).some((t) => t.function.name === 'flash_esp32'));
    assert.ok(!tools.toolsFor(p).some((t) => t.function.name === 'flash_esp32'));
  }
  assert.equal(count, 1);
  const device = esp.identify('Chip type: ESP32-S3 (rev 0.1)\nMAC: aa:bb:cc:dd:ee:ff');
  assert.equal(device.model, 'ESP32-S3');
  assert.throws(() => esp.identify('USB UART'));
  assert.match(esp.prompt({ ...device, port: 'COM42' }), /COM42/);
  await assert.rejects(esp.authorize('normal', async () => false, {}));
  await assert.rejects(esp.authorize('none', ask, {}));
  write('f.bin', 'x');
  const images = [{ offset: '0x1000', path: 'f.bin' }];
  await assert.rejects(esp.prepare(root, images.concat(images)));
  assert.equal((await esp.prepare(root, images))[0].sha256.length, 64);
  await assert.rejects(esp.prepare(root, [{ path: 'f.bin', offset: '-1' }]));
  await assert.rejects(esp.prepare(process.env.DCB_HOME, [{ path: '../f.bin', offset: '0x0' }]));
});
