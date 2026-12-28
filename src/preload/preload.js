'use strict';

const { contextBridge, ipcRenderer } = require('electron');

function subscribe(channel, callback) {
  const handler = (_event, payload) => callback(payload);
  ipcRenderer.on(channel, handler);
  return () => ipcRenderer.removeListener(channel, handler);
}

contextBridge.exposeInMainWorld('dcb', {
  espStatus: () => ipcRenderer.invoke('esp:status'),
  espSelect: id => ipcRenderer.invoke('esp:select',id),
  init: () => ipcRenderer.invoke('app:init'),
  getConfig: () => ipcRenderer.invoke('config:get'),
  saveConfig: (patch) => ipcRenderer.invoke('config:save', patch),
  resetConfig: () => ipcRenderer.invoke('config:reset'),
  openConfigFolder: () => ipcRenderer.invoke('config:openFolder'),

  loadChats: () => ipcRenderer.invoke('chats:load'),
  saveChats: (chats) => ipcRenderer.invoke('chats:save', chats),

  pickFolder: (defaultPath) => ipcRenderer.invoke('dialog:pickFolder', defaultPath),
  openPath: (target) => ipcRenderer.invoke('shell:openPath', target),
  showItem: (target) => ipcRenderer.invoke('shell:showItem', target),
  fetchModels: (payload) => ipcRenderer.invoke('models:fetch', payload),
  shortcutStatus: () => ipcRenderer.invoke('shortcut:status'),

  listSkills: () => ipcRenderer.invoke('skills:list'),
  compressContext: (payload) => ipcRenderer.invoke('chat:compress', payload),
  optimizePrompt: (payload) => ipcRenderer.invoke('chat:optimize-prompt', payload),

  oauthList: () => ipcRenderer.invoke('oauth:list'),
  oauthSaveClient: (payload) => ipcRenderer.invoke('oauth:save-client', payload),
  oauthBegin: (payload) => ipcRenderer.invoke('oauth:begin', payload),
  oauthWait: (id) => ipcRenderer.invoke('oauth:wait', id),
  oauthComplete: (payload) => ipcRenderer.invoke('oauth:complete', payload),
  oauthCancel: (id) => ipcRenderer.invoke('oauth:cancel', id),
  oauthDisconnect: (id) => ipcRenderer.invoke('oauth:disconnect', id),

  terminalRun: (payload) => ipcRenderer.invoke('terminal:run', payload),
  terminalAbort: (requestId) => ipcRenderer.invoke('terminal:abort', requestId),
  onTerminalEvent: (cb) => subscribe('terminal:event', cb),

  mcpList: () => ipcRenderer.invoke('mcp:list'),
  mcpAdd: (input) => ipcRenderer.invoke('mcp:add', input),
  mcpRemove: (id) => ipcRenderer.invoke('mcp:remove', id),
  mcpStart: (id) => ipcRenderer.invoke('mcp:start', id),
  mcpStop: (id) => ipcRenderer.invoke('mcp:stop', id),
  mcpSetEnabled: (id, enabled) => ipcRenderer.invoke('mcp:set-enabled', { id, enabled }),
  mcpLogs: (id) => ipcRenderer.invoke('mcp:logs', id),
  onMcpEvent: (cb) => subscribe('mcp:event', cb),

  sandboxStatus: () => ipcRenderer.invoke('sandbox:status'),
  sandboxEnable: () => ipcRenderer.invoke('sandbox:enable'),
  sandboxDeleteVm: () => ipcRenderer.invoke('sandbox:delete-vm'),
  onSandboxEvent: (cb) => subscribe('sandbox:event', cb),
  onSandboxIncident: (cb) => subscribe('sandbox:incident', cb),

  chatSend: (payload) => ipcRenderer.invoke('chat:send', payload),
  chatAbort: (requestId) => ipcRenderer.invoke('chat:abort', requestId),
  onChatEvent: (cb) => subscribe('chat:event', cb),
  onPermissionRequest: (cb) => subscribe('permission:request', cb),
  respondPermission: (payload) => ipcRenderer.invoke('permission:respond', payload),

  window: {
    minimize: () => ipcRenderer.send('window:minimize'),
    toggleMaximize: () => ipcRenderer.send('window:toggle-maximize'),
    close: () => ipcRenderer.send('window:close'),
    onState: (cb) => subscribe('window:state', cb)
  },

  onSystemTheme: (cb) => subscribe('theme:system', cb)
});
