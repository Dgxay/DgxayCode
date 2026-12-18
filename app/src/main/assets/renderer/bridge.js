/*
 * DgxayCode Android 桥接层：在 WebView 中模拟 Desktop 版 preload.js 暴露的 window.dcb。
 * 每个方法把调用序列化为 (id, method, argsJson) 交给原生 Bridge.invoke，
 * 原生通过 window.__dcbResolve / __dcbReject 回传 Promise 结果，通过 window.__dcbEmit 推送事件。
 */
(function () {
  'use strict';
  const pending = new Map();
  const listeners = new Map();
  let seq = 0;

  function invoke(method, args) {
    return new Promise((resolve, reject) => {
      const id = `r_${Date.now().toString(36)}_${++seq}`;
      pending.set(id, { resolve, reject });
      try {
        if (!window.AndroidBridge || typeof window.AndroidBridge.invoke !== 'function') {
          throw new Error('AndroidBridge 不可用');
        }
        window.AndroidBridge.invoke(id, method, JSON.stringify(Array.isArray(args) ? args : []));
      } catch (err) {
        pending.delete(id);
        reject(err);
      }
    });
  }

  window.__dcbResolve = function (id, payload) {
    const entry = pending.get(id);
    if (!entry) return;
    pending.delete(id);
    entry.resolve(payload);
  };

  window.__dcbReject = function (id, message) {
    const entry = pending.get(id);
    if (!entry) return;
    pending.delete(id);
    entry.reject(new Error(message || '操作失败'));
  };

  window.__dcbEmit = function (channel, payload) {
    const set = listeners.get(channel);
    if (!set) return;
    for (const callback of Array.from(set)) {
      try {
        callback(payload);
      } catch (err) {
        console.error('[bridge]', channel, err);
      }
    }
  };

  function subscribe(channel, callback) {
    if (typeof callback !== 'function') return () => {};
    if (!listeners.has(channel)) listeners.set(channel, new Set());
    listeners.get(channel).add(callback);
    return () => {
      const set = listeners.get(channel);
      if (set) set.delete(callback);
    };
  }

  window.dcb = {
    init: () => invoke('init', []),
    getConfig: () => invoke('config:get', []),
    saveConfig: (patch) => invoke('config:save', [patch]),
    resetConfig: () => invoke('config:reset', []),
    openConfigFolder: () => invoke('config:openFolder', []),

    loadChats: () => invoke('chats:load', []),
    saveChats: (chats) => invoke('chats:save', [chats]),

    pickFolder: (defaultPath) => invoke('dialog:pickFolder', [defaultPath || '']),
    openPath: (target) => invoke('shell:openPath', [target]),
    showItem: (target) => invoke('shell:showItem', [target]),
    fetchModels: (payload) => invoke('models:fetch', [payload]),
    shortcutStatus: () => invoke('shortcut:status', []),

    listSkills: () => invoke('skills:list', []),
    compressContext: (payload) => invoke('chat:compress', [payload]),
    optimizePrompt: (payload) => invoke('chat:optimize-prompt', [payload]),

    oauthList: () => invoke('oauth:list', []),
    oauthSaveClient: (payload) => invoke('oauth:save-client', [payload]),
    oauthBegin: (payload) => invoke('oauth:begin', [payload]),
    oauthWait: (id) => invoke('oauth:wait', [id]),
    oauthComplete: (payload) => invoke('oauth:complete', [payload]),
    oauthCancel: (id) => invoke('oauth:cancel', [id]),
    oauthDisconnect: (id) => invoke('oauth:disconnect', [id]),

    terminalRun: (payload) => invoke('terminal:run', [payload]),
    terminalAbort: (requestId) => invoke('terminal:abort', [requestId]),
    onTerminalEvent: (cb) => subscribe('terminal:event', cb),

    mcpList: () => invoke('mcp:list', []),
    mcpAdd: (input) => invoke('mcp:add', [input]),
    mcpRemove: (id) => invoke('mcp:remove', [id]),
    mcpStart: (id) => invoke('mcp:start', [id]),
    mcpStop: (id) => invoke('mcp:stop', [id]),
    mcpLogs: (id) => invoke('mcp:logs', [id]),
    onMcpEvent: (cb) => subscribe('mcp:event', cb),

    chatSend: (payload) => invoke('chat:send', [payload]),
    chatAbort: (requestId) => invoke('chat:abort', [requestId]),
    onChatEvent: (cb) => subscribe('chat:event', cb),
    onPermissionRequest: (cb) => subscribe('permission:request', cb),
    respondPermission: (payload) => invoke('permission:respond', [payload]),

    window: {
      minimize: () => invoke('window:minimize', []).catch(() => {}),
      toggleMaximize: () => invoke('window:toggle-maximize', []).catch(() => {}),
      close: () => invoke('window:close', []).catch(() => {}),
      onState: (cb) => {
        if (typeof cb === 'function') setTimeout(() => cb({ maximized: false }), 0);
        return () => {};
      }
    },

    onSystemTheme: (cb) => subscribe('theme:system', cb),

    /* Android 扩展：Shizuku 权限与系统栏主题 */
    shizukuStatus: () => invoke('shizuku:status', []),
    shizukuRequest: () => invoke('shizuku:request', []),
    shizukuOpenApp: () => invoke('shizuku:open-app', []),
    shizukuOpenDownload: () => invoke('shizuku:open-download', []),
    onShizukuEvent: (cb) => subscribe('shizuku:event', cb),
    importSkill: () => invoke('skills:import', []),
    setSystemBarsTheme: (theme) => invoke('ui:setSystemBarsTheme', [theme]).catch(() => {})
  };
})();
