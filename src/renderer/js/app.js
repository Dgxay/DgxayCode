import {
  state,
  initStore,
  on,
  patchConfig,
  currentMode,
  currentPermission,
  currentWorkspace,
  recentWorkspaces,
  workspaceLabel,
  PERMISSIONS,
  availablePermissions,
  hasReviewModel,
  providers,
  emit
} from './store.js';
import { $, escapeHtml, toast, openModal, openMenu, matchesAccel } from './ui.js';
import { icons } from './icons.js';
import * as chat from './chat.js';
import * as settings from './settings.js';
import { initOnboarding } from './onboarding.js';
import { initTheme, applyTheme, currentTheme } from './theme.js';
import { initSquircle } from './squircle.js';
import { scheduleWidowGuard } from './typography.js';

const MAXIMIZE_ICON = '<svg viewBox="0 0 12 12"><rect x="2.4" y="2.4" width="7.2" height="7.2" rx="1.4" fill="none" stroke="currentColor" stroke-width="1.2"/></svg>';
const RESTORE_ICON = '<svg viewBox="0 0 12 12"><rect x="2.2" y="4" width="6" height="6" rx="1.2" fill="none" stroke="currentColor" stroke-width="1.15"/><path d="M4.3 4V2.9c0-.5.4-.9.9-.9h4c.5 0 .9.4.9.9v4c0 .5-.4.9-.9.9H8.2" fill="none" stroke="currentColor" stroke-width="1.15"/></svg>';

async function boot() {
  bindWindowControls();
  initSquircle();

  let info;
  try {
    info = await window.dcb.init();
  } catch (err) {
    document.body.innerHTML = `<div style="padding:40px;font-family:var(--font-ui)">应用初始化失败：${escapeHtml(err.message)}</div>`;
    return;
  }

  await initStore(info);
  initTheme(info);
  document.body.classList.toggle('platform-darwin', info.platform === 'darwin');

  chat.initChat();
  settings.initSettings();
  bindStaticEvents();
  applyConfigUI();
  window.dcb.onPermissionRequest(handlePermissionRequest);
  window.dcb.onSandboxIncident(handleSandboxIncident);
  window.dcb.onSandboxEvent(handleSandboxEvent);
  verifySandboxOnBoot();

  if (info.onboarded && info.hasDir) {
    $('#onboard').hidden = true;
    chat.refreshAll();
    document.title = 'DgxayCode';
  } else {
    initOnboarding();
  }

  document.body.classList.add('ready');
  setTimeout(() => $('#input')?.focus(), 120);
}

/* ------------------------------ 窗口 ------------------------------ */

function bindWindowControls() {
  $('#winMin').addEventListener('click', () => window.dcb.window.minimize());
  $('#winMax').addEventListener('click', () => window.dcb.window.toggleMaximize());
  $('#winClose').addEventListener('click', () => window.dcb.window.close());

  window.dcb.window.onState(({ maximized }) => {
    const btn = $('#winMax');
    if (!btn) return;
    btn.innerHTML = maximized ? RESTORE_ICON : MAXIMIZE_ICON;
    btn.title = maximized ? '还原' : '最大化';
  });

}

/* ------------------------------ 事件 ------------------------------ */

function bindStaticEvents() {
  $('#btnNewChat').addEventListener('click', () => {
    if (state.settingsOpen) settings.closeSettings();
    chat.startNewChat();
  });
  $('#btnSettings').addEventListener('click', () => settings.openSettings('providers'));

  const modeBtn = $('#btnMode');
  modeBtn.addEventListener('click', () => openModeMenu(modeBtn));
  $('#modeHintBtn').addEventListener('click', (event) => openModeMenu(event.currentTarget));
  $('#btnTheme').addEventListener('click', toggleTheme);
  $('#suggestChip')?.addEventListener('click', () => chat.openSuggestionMenu($('#suggestChip')));

  $('#wsAdd').addEventListener('click', () => chat.chooseWorkspace());
  $('#wsList').addEventListener('click', handleWorkspaceClick);
  $('#permSelect')?.addEventListener('click', (event) => {
    const btn = event.currentTarget;
    if (btn.disabled) return;
    openPermissionMenu(btn);
  });
  $('#btnOpenWorkspace').addEventListener('click', async () => {
    const ws = currentWorkspace();
    if (!ws) {
      chat.chooseWorkspace();
      return;
    }
    const result = await window.dcb.openPath(ws);
    if (result) toast('无法打开该文件夹', 'error');
  });

  const keydownHandler = async (event) => {
    if (state.recordingShortcut) return;
    if (event.defaultPrevented) return;
    if (!state.config?.onboarded || !providers().length) return;
    if (document.querySelector('.modal')) return;

    const shortcuts = state.config.shortcuts || {};
    if (matchesAccel(event, shortcuts.newChat)) {
      event.preventDefault();
      chat.startNewChat();
      return;
    }
    if (matchesAccel(event, shortcuts.settings)) {
      event.preventDefault();
      settings.openSettings('providers');
      return;
    }
    if (matchesAccel(event, shortcuts.toggleMode)) {
      event.preventDefault();
      setMode(currentMode() === 'work' ? 'chat' : 'work');
      return;
    }
    if (matchesAccel(event, shortcuts.focusInput)) {
      event.preventDefault();
      chat.focusInput(true);
      return;
    }
    if (event.key === 'Escape' && state.settingsOpen) {
      settings.closeSettings();
    }
  };
  document.addEventListener('keydown', keydownHandler);

  window.addEventListener('resize', () => scheduleWidowGuard());

  on('config', () => {
    applyConfigUI();
  });
}

let lastFontScale = null;

function applyConfigUI() {
  const config = state.config;
  if (!config) return;
  document.body.dataset.accent = config.ui?.accent === 'coral' || !config.ui?.accent ? 'blue' : config.ui.accent;
  document.body.dataset.mode = config.ui?.mode === 'work' ? 'work' : 'chat';
  const fontScale = config.ui?.fontScale || 1;
  document.documentElement.style.setProperty('--font-scale', String(fontScale));
  if (lastFontScale !== null && lastFontScale !== fontScale) scheduleWidowGuard();
  lastFontScale = fontScale;
  applyTheme(config.ui?.theme || 'dark');

  const kbd = $('#kbdNewChat');
  if (kbd) kbd.textContent = config.shortcuts?.newChat || '';
  const kbdSet = $('#kbdSettings');
  if (kbdSet) kbdSet.textContent = config.shortcuts?.settings || '';
  const sideVer = $('#sideVersion');
  if (sideVer && state.info?.version) sideVer.textContent = `V${state.info.version}`;

  // 自动审查模式只在已配置审查模型时可用，移除配置后回落到普通权限
  if (config.ui?.permission === 'auto' && !hasReviewModel() && !autoFallbackPending) {
    autoFallbackPending = true;
    patchConfig({ ui: { ...config.ui, permission: 'normal' } }).finally(() => {
      autoFallbackPending = false;
    });
  }
}

let autoFallbackPending = false;

/* ------------------------------ 模式与权限 ------------------------------ */

/** 左上角 Chat 品牌按钮：下拉选择 Chat / Work，锚点可复用（输入框内的模式胶囊也指向它） */
function openModeMenu(anchor) {
  const mode = currentMode();
  const button = $('#btnMode');
  button?.classList.add('open');
  button?.setAttribute('aria-expanded', 'true');
  openMenu(anchor, {
    width: 300,
    align: 'start',
    onClose: () => {
      button?.classList.remove('open');
      button?.setAttribute('aria-expanded', 'false');
    },
    items: [
      {
        label: 'Chat',
        desc: '随问随答，不直接改动本地文件',
        active: mode === 'chat',
        onClick: () => setMode('chat')
      },
      {
        label: 'Work',
        desc: '读写工作空间、执行命令，连续完成任务',
        active: mode === 'work',
        onClick: () => setMode('work')
      }
    ]
  });
}

function toggleTheme() {
  const next = currentTheme() === 'dark' ? 'light' : 'dark';
  applyTheme(next);
  if (!state.config) return;
  patchConfig({ ui: { ...state.config.ui, theme: next } });
}

async function setMode(mode) {
  if (!mode || mode === currentMode()) return;
  if (!state.config?.onboarded) return;
  if (state.settingsOpen) settings.closeSettings();
  if (state.streaming) {
    toast('请先等待当前回复结束，或点击停止', 'warn');
    return;
  }

  if (mode === 'work' && !currentWorkspace()) {
    const picked = await chat.chooseWorkspace();
    if (!picked) {
      toast('工作模式需要先选择一个工作空间', 'warn');
      return;
    }
  }

  await patchConfig({ ui: { ...state.config.ui, mode } });
  const chatData = state.chats.find((c) => c.id === state.activeChatId);
  if (chatData && !chatData.messages.length) chatData.mode = mode;
  if (mode === 'work') toast('已进入工作模式，AI 可以直接处理文件');
}

function openPermissionMenu(anchor) {
  const current = currentPermission();
  anchor.setAttribute('aria-expanded', 'true');
  openMenu(anchor, {
    width: 340,
    align: 'start',
    onClose: () => anchor.setAttribute('aria-expanded', 'false'),
    items: availablePermissions().map((id) => ({
      label: PERMISSIONS[id].label,
      desc: PERMISSIONS[id].desc,
      active: id === current,
      onClick: () => setPermission(id)
    }))
  });
}

async function prepareSandboxForPermission() {
  state.sandboxBusy = true;
  state.sandboxProgress = '正在检查虚拟化环境…';
  chat.refreshChrome();
  let result;
  try {
    result = await window.dcb.sandboxEnable();
  } catch (err) {
    result = { ok: false, error: err?.message || '沙盒模式启用失败' };
  }
  state.sandboxBusy = false;
  state.sandboxProgress = '';
  chat.refreshChrome();
  if (result?.ok) {
    toast(`沙盒环境已就绪：${result.status?.environmentLabel || '隔离环境'}`);
    return true;
  }
  await showSandboxPrereqDialog(result);
  return false;
}

function showSandboxPrereqDialog(result) {
  const missing = Array.isArray(result?.status?.prereq?.missing) ? result.status.prereq.missing : [];
  const rows = missing.length
    ? missing.map((item) => `<li><b>${escapeHtml(item.label || '前置条件')}</b>：${escapeHtml(item.detail || '')}</li>`).join('')
    : `<li>${escapeHtml(result?.error || '前置条件未满足')}</li>`;
  const tips =
    state.info?.platform === 'win32'
      ? 'Windows 需要先在 BIOS/UEFI 开启虚拟化（Intel VT-x / AMD-V），并在「启用或关闭 Windows 功能」中开启「虚拟机平台」与「适用于 Linux 的 Windows 子系统」，或运行 wsl --install 后重启。若虚拟化与 WSL 已就绪但没有默认 WSL 发行版，应用会自动下载并导入最新版 Fedora WSL、设为默认并开启自动更新；下载或导入失败时请检查网络、磁盘空间与 WSL 版本。'
      : 'macOS 需要支持 Hypervisor.framework 并安装 QEMU（brew install qemu）；Linux 需要开启 /dev/kvm 并安装 QEMU、OpenSSH 与 cloud-init 镜像工具。';
  const body = `
    <p class="form-note" style="margin-top:0">启用沙盒模式前必须满足以下条件：</p>
    <ul class="warn-list">${rows}</ul>
    <p class="form-note">${escapeHtml(tips)}</p>
    <p class="form-note">沙盒模式不会降级到宿主机执行；满足条件后请重新在下拉框选择「沙盒模式」。</p>
  `;
  return openModal({
    title: '无法启用沙盒模式',
    icon: icons.alert,
    width: 'warn',
    desc: result?.error || '虚拟化或 WSL / 虚拟机运行环境未就绪。',
    body,
    actions: [{ label: '知道了', variant: 'primary', value: true }]
  });
}

function verifySandboxOnBoot() {
  if (state.config?.ui?.permission !== 'sandbox') return;
  window.dcb
    .sandboxStatus()
    .then((status) => {
      if (state.config?.ui?.permission !== 'sandbox') return;
      if (status?.prereq?.ok) return;
      const reason = status?.prereq?.detail || '前置条件未满足';
      patchConfig({ ui: { ...state.config.ui, permission: 'normal' } }).then(() => {
        toast(`沙盒模式不可用：${reason}。已切换为普通权限`, 'warn', 5600);
      });
    })
    .catch(() => {});
}

async function setPermission(permission) {
  if (!PERMISSIONS[permission] || permission === currentPermission()) return;
  if (!state.config?.onboarded) return;

  if (permission === 'sandbox') {
    const ready = await prepareSandboxForPermission();
    if (!ready) return;
  }
  if (permission === 'auto' && !hasReviewModel()) {
    toast('请先在供应商设置中配置自动审查模型', 'warn', 3600);
    return;
  }
  if (permission === 'full') {
    const confirmed = await confirmFullPermission();
    if (!confirmed) return;
  }

  await patchConfig({ ui: { ...state.config.ui, permission } });
  const messages = {
    none: '无权限已开启：AI 只能只读访问工作空间',
    normal: '普通权限已开启：每次操作都会先询问你',
    auto: '自动审查已开启：安全操作自动放行，可疑操作再询问你',
    sandbox: '沙盒模式已开启：AI 的所有操作只在隔离的 Linux 沙盒中执行',
    full: '完全权限已开启：AI 不再受限制'
  };
  toast(messages[permission] || `权限已切换为${PERMISSIONS[permission].label}`);
}

function confirmFullPermission() {
  return openModal({
    title: '开启完全权限？',
    icon: icons.alert,
    width: 'warn',
    desc: '完全权限下，AI 将不再受工作空间限制，请只在信任的模型与任务中使用。',
    body: `
      <ul class="warn-list">
        <li>执行任意终端命令，包括删除文件、安装软件</li>
        <li>读取与修改磁盘上任意位置的文件</li>
        <li>无限制访问网络，可能把本地数据发送到外部</li>
      </ul>
      <label class="check-row">
        <input type="checkbox" id="fullAck" />
        <span>我已了解上述风险，并确认当前任务值得信任</span>
      </label>
    `,
    actions: [
      { label: '取消', value: false },
      {
        label: '仍然启用',
        variant: 'danger',
        value: true,
        onClick: () => {
          if (!$('#fullAck')?.checked) {
            toast('请先勾选确认，再启用完全权限', 'warn');
            return false;
          }
          return true;
        }
      }
    ]
  });
}

async function handleWorkspaceClick(event) {
  const remove = event.target.closest('.wc-x');
  const chip = event.target.closest('.ws-chip');

  if (remove) {
    event.stopPropagation();
    const path = remove.dataset.path;
    const work = state.config.work || {};
    if (remove.dataset.clear === '1') {
      await patchConfig({
        work: {
          ...work,
          workspace: '',
          recentWorkspaces: (work.recentWorkspaces || []).filter((p) => p !== path)
        }
      });
      chat.refreshConfig();
      toast('已取消工作空间');
    } else {
      await patchConfig({
        work: { ...work, recentWorkspaces: (work.recentWorkspaces || []).filter((p) => p !== path) }
      });
      chat.refreshConfig();
    }
    return;
  }

  if (!chip) return;
  const path = chip.dataset.path;
  if (path === currentWorkspace()) {
    // 点击当前工作空间直接唤起文件夹选择器，方便更换目录
    await chat.chooseWorkspace();
    return;
  }
  const recents = [path, ...recentWorkspaces().filter((p) => p !== path)].slice(0, 6);
  await patchConfig({ work: { ...state.config.work, workspace: path, recentWorkspaces: recents } });
  chat.refreshConfig();
  toast(`工作空间：${workspaceLabel(path)}`);
}

/* ------------------------------ 联网授权 ------------------------------ */

async function handlePermissionRequest(request) {
  const auto = request.permission === 'auto';
  const sandboxRoot = request.permission === 'sandbox';
  let note;
  if (sandboxRoot) {
    note = request.reviewer
      ? `<div class="review-box">${icons.alert}<div><b>${escapeHtml(request.reviewer)}</b> 认为这次 root 权限请求需要你确认：<br />${escapeHtml(
          request.review || ''
        )}</div></div>`
      : `<div class="review-box review-ok">${icons.shield}<div>尚未配置可用的自动审查模型，这次 root 权限请求需要你手动确认。</div></div>`;
  } else if (auto) {
    note = request.review
      ? `<div class="review-box">${icons.alert}<div><b>${escapeHtml(
          request.reviewer || '自动审查'
        )}</b> 未放行这次操作：<br />${escapeHtml(request.review)}</div></div>`
      : `<div class="review-box review-ok">${icons.shield}<div>自动审查模型未给出明确结论，需要你确认这次操作。</div></div>`;
  } else {
    note = `<div class="review-box review-ok">${icons.shield}<div>普通权限会为每一次操作单独请求你的确认，包括读取文件、写入文件、联网与执行命令。</div></div>`;
  }

  const decision = await openModal({
    title: request.title || (sandboxRoot ? '沙盒 root 权限请求' : 'AI 请求执行操作'),
    icon: icons.shield,
    width: 'warn',
    desc: sandboxRoot
      ? '沙盒内的 root 权限请求先由自动审查模型判断，有风险或无法判断时转交你确认。'
      : auto
        ? '自动审查认为这次操作需要你确认。请检查命令、路径与参数。'
        : '这次操作需要你的授权，确认后才会执行。',
    body: `
      ${sandboxRoot ? '<div class="review-box review-ok">' + icons.shield + '<div>沙盒内禁止切换 root 身份；这里的单次 root 操作经你允许后才会在隔离环境中执行。</div></div>' : ''}
      <pre class="op-detail">${escapeHtml(request.detail || '')}</pre>
      ${note}
      <p class="form-note">授权只对本次操作生效。发现命令、路径或参数可疑时请拒绝。</p>
    `,
    actions: [
      { label: '拒绝', value: 'deny' },
      { label: '允许一次', value: 'allow', variant: 'primary' }
    ]
  });

  await window.dcb.respondPermission({ id: request.id, decision: decision === 'allow' ? 'allow' : 'deny' });
}

/* ------------------------------ 沙盒进度与事件 ------------------------------ */

function handleSandboxEvent(event) {
  if (!event) return;
  if (event.type === 'progress' && state.sandboxBusy) {
    const hasPercent = event.percent !== null && event.percent !== undefined && Number.isFinite(Number(event.percent));
    const suffix = hasPercent ? ` ${Math.round(Number(event.percent))}%` : '';
    state.sandboxProgress = event.message ? `${event.message}${suffix}` : `准备沙盒中${suffix || '…'}`;
    chat.refreshChrome();
  }
}

async function handleSandboxIncident(incident) {
  if (!incident || !incident.type) return;
  const lines = [];
  if (incident.reason) lines.push(`原因：${incident.reason}`);
  if (incident.environmentLabel) lines.push(`环境：${incident.environmentLabel}`);
  if (incident.command) lines.push(`命令：${String(incident.command).slice(0, 800)}`);
  if (Array.isArray(incident.deleted) && incident.deleted.length) {
    lines.push(`已删除的漏洞文件：${incident.deleted.join('、')}`);
  }
  const escape = incident.type === 'escape';
  const body = `
    <div class="review-box">${icons.alert}<div>${escapeHtml(incident.message || '')}</div></div>
    ${lines.length ? `<pre class="op-detail">${escapeHtml(lines.join('\n'))}</pre>` : ''}
    ${
      escape
        ? `<ul class="warn-list">
            <li><b>删除虚拟机的后果：</b>${escapeHtml(
              incident.deleteConsequences || '删除可能永久丢失沙盒虚拟机/环境中的数据与配置。'
            )}</li>
            <li><b>不删除的风险：</b>${escapeHtml(
              incident.keepRisks || '不删除可能保留已被利用的沙盒环境，继续使用可能存在逃逸、数据泄露或影响宿主机安全的风险。'
            )}</li>
          </ul>`
        : ''
    }
    ${incident.advice ? `<p class="form-note">${escapeHtml(incident.advice)}</p>` : ''}
    <p class="form-note">任务已被强制停止或暂停，不会继续执行后续操作。</p>
  `;
  const actions = escape
    ? [
        { label: `保留${incident.simulated ? '沙盒环境' : '虚拟机/环境'}`, value: 'keep' },
        { label: `删除${incident.simulated ? '沙盒环境' : '虚拟机/环境'}`, variant: 'danger', value: 'delete' }
      ]
    : [{ label: '知道了', variant: 'primary', value: 'ok' }];
  const choice = await openModal({
    title: incident.title || '沙盒保护已暂停任务',
    icon: icons.alert,
    width: 'warn',
    desc: escape ? '检测到沙盒逃逸尝试，任务已强制停止。请选择是否删除该虚拟机/沙盒环境。' : undefined,
    body,
    actions
  });
  if (escape && choice === 'delete') {
    const result = await window.dcb.sandboxDeleteVm();
    if (result?.ok) {
      toast(result.message || '虚拟机/沙盒环境已删除');
      if (state.config?.ui?.permission === 'sandbox') {
        await patchConfig({ ui: { ...state.config.ui, permission: 'normal' } });
      }
    } else {
      toast(result?.message || '删除虚拟机/沙盒环境失败', 'error');
    }
  }
}

/* ------------------------------ 启动 ------------------------------ */

boot().catch((err) => {
  console.error(err);
  document.body.classList.add('ready');
  toast(err.message || '启动失败', 'error');
});

window.addEventListener('error', (event) => {
  console.error('[renderer]', event.error || event.message);
});
