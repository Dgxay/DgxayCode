'use strict';
const fs = require('fs');
const path = require('path');
const memory = require('./memory');

function plan(root, changed) {
  const exists = (f) => {
    try {
      return fs.lstatSync(path.join(root, f)).isFile();
    } catch {
      return false;
    }
  };
  if (exists('package.json')) {
    try {
      const scripts = JSON.parse(fs.readFileSync(path.join(root, 'package.json'), 'utf8')).scripts || {};
      const manager = exists('pnpm-lock.yaml') ? 'pnpm' : exists('yarn.lock') ? 'yarn' : 'npm';
      const commands = ['typecheck', 'lint', 'test']
        .filter(
          (k) => typeof scripts[k] === 'string' && !/no test specified|--watch\b|--fix\b/.test(scripts[k])
        )
        .map((k) => manager + ' run ' + k);
      if (commands.length) return commands.join(' && ');
      if (exists('tsconfig.json') && exists('node_modules/typescript/bin/tsc'))
        return 'node node_modules/typescript/bin/tsc --noEmit';
      if (scripts.build) return manager + ' run build';
    } catch {}
  }
  if (exists('platformio.ini')) return 'pio run';
  if (exists('CMakeLists.txt') && exists('sdkconfig')) return 'idf.py build';
  if (exists('Cargo.toml')) return 'cargo check';
  if (exists('go.mod')) return 'go test ./...';
  if (exists('pytest.ini') || (exists('pyproject.toml') && fs.existsSync(path.join(root, 'tests'))))
    return 'python -m pytest -q';
  const files = [...changed].filter(
    (f) => /^[\w./ -]+$/.test(f) && !f.startsWith('-') && !f.split('/').includes('..') && exists(f)
  );
  const checks = files
    .map((f) => {
      if (/\.[cm]?tsx?$/.test(f)) return 'tsc --noEmit --skipLibCheck --jsx preserve "' + f + '"';
      if (/\.cpp$|\.cc$|\.cxx$/.test(f)) return 'g++ -fsyntax-only "' + f + '"';
      if (/\.c$/.test(f)) return 'gcc -fsyntax-only "' + f + '"';
      if (/\.py$/.test(f)) return 'python -m py_compile "' + f + '"';
      if (/\.[cm]?js$/.test(f)) return 'node --check "' + f + '"';
      return '';
    })
    .filter(Boolean);
  return checks.slice(0, 24).join(' && ');
}

// Compare metadata only for shell operations; no source bodies enter memory.
async function snapshot(root) {
  const files = new Map(),
    dirs = [root];
  for (let i = 0; i < dirs.length && i < 300 && files.size < 3000; i++) {
    const list = await fs.promises.readdir(dirs[i], { withFileTypes: true }).catch(() => []);
    for (const e of list) {
      if (/^\.|^(node_modules|dist|target|build|out|coverage|vendor|__pycache__)$/.test(e.name)) continue;
      const p = path.join(dirs[i], e.name);
      if (e.isDirectory()) dirs.push(p);
      if (!e.isFile() || files.size >= 3000) continue;
      const stat = await fs.promises.stat(p).catch(() => null);
      if (stat) files.set(path.relative(root, p).split(path.sep).join('/'), stat.mtimeMs + ':' + stat.size);
    }
  }
  return files;
}
async function changes(root, before, dirty) {
  const after = await snapshot(root);
  for (const file of new Set([...before.keys(), ...after.keys()])) {
    if (before.get(file) === after.get(file)) continue;
    dirty.add(file);
    memory.record(root, {
      op: !after.has(file) ? 'deleted' : before.has(file) ? 'updated' : 'created',
      file
    });
  }
}

async function run(ctx, dirty, emit, execute) {
  const command = plan(ctx.workspace, dirty);
  if (!command) return { skip: true, message: '未找到适用的自动检查，请使用项目的验证方法并报告限制。' };
  const id = 'verify_' + Date.now();
  emit('tool', { id, name: 'run_command', args: JSON.stringify({ command }), status: 'running' });
  let code,
    output = '',
    denied = false;
  try {
    output = await execute(
      'run_command',
      { command },
      {
        ...ctx,
        onExit: (value) => {
          code = value;
        }
      }
    );
  } catch (err) {
    if (err.incident || err.sandboxIncident) throw err;
    denied = true;
    output = err.message;
  }
  const ok = code === 0;
  memory.record(ctx.workspace, { op: 'verify', command, code, ok });
  emit('tool', { id, name: 'run_command', status: ok ? 'ok' : 'error', output: output.slice(0, 4000) });
  const log = {
    id,
    name: 'run_command',
    args: JSON.stringify({ command }),
    ok,
    output: output.slice(0, 4000),
    at: Date.now()
  };
  return {
    ok,
    denied,
    log,
    message:
      '自动检查 ' +
      command +
      '，退出码 ' +
      (code ?? '未执行') +
      '\n' +
      output.slice(0, 3600) +
      (ok
        ? '\n检查通过。'
        : denied
          ? '\n检查未执行，不得绕过授权或声称通过。'
          : '\n检查失败。根据诊断修复并重新验证，禁止删除测试或跳过检查。')
  };
}
module.exports = { plan, snapshot, changes, run };
