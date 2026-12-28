'use strict';

// A bounded, read-only compiler host. Never load project plugins or follow symlinks.
const fs = require('fs');
const path = require('path');
const { Worker, workerData, parentPort, isMainThread } = require('worker_threads');

function analyze(root, query = '') {
  const ts = require('typescript');
  const sources = new Map();
  const dirs = [root];
  let bytes = 0,
    skipped = 0;
  for (let i = 0; i < dirs.length && i < 900 && sources.size < 600; i++) {
    let entries;
    try {
      entries = fs.readdirSync(dirs[i], { withFileTypes: true });
    } catch {
      continue;
    }
    for (const item of entries) {
      if (/^\.|^(node_modules|dist|build|vendor|target|coverage|out)$/.test(item.name)) continue;
      const file = path.join(dirs[i], item.name);
      if (item.isDirectory()) {
        dirs.push(file);
        continue;
      }
      if (!item.isFile() || !/\.[cm]?[jt]sx?$/i.test(file) || /\.min\.js$/.test(file)) continue;
      try {
        const size = fs.statSync(file).size;
        if (size > 512000 || bytes + size > 8000000 || sources.size >= 600) {
          skipped++;
          continue;
        }
        bytes += size;
        sources.set('/' + path.relative(root, file).split(path.sep).join('/'), fs.readFileSync(file, 'utf8'));
      } catch {
        skipped++;
      }
    }
  }
  const options = {
    noLib: true,
    types: [],
    allowJs: true,
    checkJs: true,
    jsx: ts.JsxEmit.Preserve,
    target: ts.ScriptTarget.ESNext,
    moduleResolution: ts.ModuleResolutionKind.Node10
  };
  const host = ts.createCompilerHost(options);
  Object.assign(host, {
    getCurrentDirectory: () => '/',
    fileExists: (f) => sources.has(f),
    readFile: (f) => sources.get(f),
    directoryExists: () => true,
    getDirectories: () => [],
    realpath: (f) => f,
    getSourceFile: (f, lang) =>
      sources.has(f) ? ts.createSourceFile(f, sources.get(f), lang, true) : undefined
  });
  const program = ts.createProgram([...sources.keys()], options, host);
  const checker = program.getTypeChecker();
  const rows = [];
  function label(node) {
    const file = node.getSourceFile();
    const name = node.name || node.parent?.name;
    return (
      file.fileName.slice(1) +
      ':' +
      (file.getLineAndCharacterOfPosition(node.getStart()).line + 1) +
      '#' +
      (name?.getText().slice(0, 80) || '<callback>')
    );
  }
  for (const file of program.getSourceFiles()) {
    const moduleName = file.fileName.slice(1);
    const edges = new Set();
    function visit(node, owner) {
      if (ts.isFunctionLike(node) && node.body) {
        owner = label(node);
        edges.add('fn ' + owner);
      }
      const call = ts.isCallExpression(node) || ts.isNewExpression(node);
      const dep =
        node.moduleSpecifier ||
        (call && ['require', 'import'].includes(node.expression.getText()) && node.arguments?.[0]);
      if (dep && ts.isStringLiteral(dep)) {
        const resolved = ts.resolveModuleName(dep.text, file.fileName, options, host).resolvedModule;
        edges.add(moduleName + ' imports ' + (resolved?.resolvedFileName.slice(1) || dep.text));
      } else if (call) {
        const decl = checker.getResolvedSignature(node)?.declaration;
        const callee = node.expression.getText().slice(0, 80);
        if (decl && sources.has(decl.getSourceFile().fileName)) edges.add(owner + ' → ' + label(decl));
        else if (/^[\w$.]+$/.test(callee)) edges.add(owner + ' → ?' + callee);
      }
      ts.forEachChild(node, (child) => visit(child, owner));
    }
    visit(file, moduleName);
    rows.push(...edges);
  }
  const q = String(query).trim().toLowerCase().replaceAll('\\', '/').replace(/^\.\//, '');
  rows.sort((a, b) => Number(a.includes(' → ?')) - Number(b.includes(' → ?')));
  const matches = rows.filter((r) => r.toLowerCase().includes(q));
  return (
    'AST JS/TS · ' +
    sources.size +
    ' files · ' +
    matches.length +
    ' matches · ? = unresolved' +
    (skipped || dirs.length > 900 || sources.size >= 600 ? ' · partial scan' : '') +
    '\n' +
    matches.slice(0, 120).join('\n').slice(0, 8500)
  );
}

if (!isMainThread && workerData?.graph) parentPort.postMessage(analyze(workerData.root, workerData.query));
module.exports = (root, query) =>
  new Promise((resolve, reject) => {
    const w = new Worker(__filename, {
      workerData: { graph: true, root, query },
      resourceLimits: { maxOldGenerationSizeMb: 384 }
    });
    const timer = setTimeout(() => {
      reject(Error('AST 分析超时，请缩小工作区'));
      w.terminate();
    }, 12000);
    w.once('message', resolve);
    w.once('error', reject);
    w.once('exit', (code) => {
      clearTimeout(timer);
      if (code) reject(Error('AST worker exited ' + code));
    });
  });
