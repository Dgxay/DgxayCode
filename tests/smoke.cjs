// Run after packaging. Offline model fixture, disposable profile and workspace.
const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const { spawn } = require('node:child_process');
const home = fs.mkdtempSync(path.join(require('os').tmpdir(), 'dcb-smoke-'));
const workspace = path.join(home, 'workspace');
fs.mkdirSync(workspace);
fs.writeFileSync(path.join(home, '.dcb.system_prompt.md'), 'RULE_FIXTURE_210');
const write = (p, obj) => fs.writeFileSync(path.join(home, p), JSON.stringify(obj));
write('chats.json', [
  {
    id: 'previous',
    title: 'Resume test',
    mode: 'work',
    messages: [
      { role: 'user', content: 'resume-fixture' },
      {
        role: 'assistant',
        content: 'checkpoint-210',
        interrupted: true,
        tools: [{ id: 't', name: 'write_file', status: 'ok', args: '{}', output: 'saved' }]
      }
    ]
  }
]);
let turn = 0;
const seen = [];
const server = http.createServer(async (req, res) => {
  let data = '';
  for await (const c of req) data += c;
  const request = JSON.parse(data);
  seen.push(request.messages.map((m) => m.content).join('\n'));
  function call(name, args) {
    return {
      role: 'assistant',
      content: '',
      tool_calls: [
        { id: 'test' + turn, type: 'function', function: { name, arguments: JSON.stringify(args) } }
      ]
    };
  }
  const message = [
    call('write_file', { path: 'demo.js', content: 'function bad( {' }),
    call('write_file', {
      path: 'demo.js',
      content: 'function demo(){return 1} function caller(){return demo()}'
    }),
    call('code_graph', { query: 'demo' }),
    { role: 'assistant', content: 'verified' }
  ][turn++] || { role: 'assistant', content: 'done' };
  res.writeHead(200, { 'Content-Type': 'application/json' });
  res.end(
    JSON.stringify({ choices: [{ message, finish_reason: message.tool_calls ? 'tool_calls' : 'stop' }] })
  );
});
server.listen(0, '127.0.0.1', () => {
  write('config.json', {
    onboarded: true,
    providers: [
      {
        id: 'mock',
        name: 'mock',
        protocol: 'openai',
        apiKey: 'test',
        baseUrl: 'http://127.0.0.1:' + server.address().port,
        models: [{ id: 'demo' }]
      }
    ],
    ui: { mode: 'work', permission: 'full' },
    chat: { stream: false },
    work: { workspace }
  });
  const js =
    '(async()=>{if(!document.body.innerText.includes("checkpoint-210"))throw Error("No restored checkpoint");' +
    'console.log("RESTORED"); const r=await window.dcb.chatSend(' +
    JSON.stringify({
      providerId: 'mock',
      modelId: 'demo',
      mode: 'work',
      permission: 'full',
      workspace,
      messages: [{ role: 'user', content: 'fixture' }]
    }) +
    ');console.log("RESULT",r.ok,r.error);document.querySelector("#btnSettings").click();document.querySelector("[data-tab=esp]").click()})()';
  const env = {
    ...process.env,
    DCB_DISABLE_GPU: '1',
    DCB_HOME: home,
    USERPROFILE: home,
    DCB_SHOT: path.join(home, 'test.png'),
    DCB_SHOT_JS: js
  };
  delete env.ELECTRON_RUN_AS_NODE;
  const started = Date.now();
  const proc = spawn(
    path.resolve('dist/win-unpacked/DgxayCode.exe'),
    ['--user-data-dir=' + path.join(home, 'profile')],
    { env, windowsHide: true }
  );
  let restored = 0;
  for (const stream of [proc.stdout, proc.stderr])
    stream.on('data', (c) => {
      if (String(c).includes('RESTORED')) restored = Date.now() - started;
      if (!String(c).includes('DevTools')) process.stdout.write(c);
    });
  const timeout = setTimeout(() => proc.kill(), 35000);
  proc.on('close', () => {
    clearTimeout(timeout);
    server.close();
    console.log(
      { restored, turn, home },
      seen.map((m) => m.slice(-160))
    );
    assert.ok(restored > 0 && restored <= 30000);
    assert.match(seen[0], /RULE_FIXTURE_210/);
    assert.match(seen[1], /SyntaxError/);
    assert.match(seen[2], /检查通过/);
    assert.match(seen[3], /caller → demo.js:1#demo/);
    assert.equal(turn, 4);
    fs.rmSync(home, { recursive: true, force: true, maxRetries: 4 });
  });
});
