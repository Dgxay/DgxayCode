/*
 * DgxayCode Android 移动端交互增强：
 *  - 抽屉式侧栏 + 遮罩 + 边缘滑动
 *  - 返回键处理（关闭抽屉/菜单/弹窗/设置，其余交还 Activity）
 *  - 软键盘视口高度同步
 *  - 输入框 Enter 换行（移动端习惯，发送由按钮触发）
 *  - 系统状态栏/导航栏主题同步
 *  - Shizuku 首次引导、Work 栏状态、设置页权限卡片
 */
(function () {
  'use strict';

  const $ = (sel, root = document) => root.querySelector(sel);
  const isMobile = () => window.innerWidth <= 760;

  function mobileToast(message, type = 'ok') {
    const layer = $('#toastLayer');
    if (!layer) return;
    const el = document.createElement('div');
    el.className = `toast ${type === 'ok' ? '' : type}`.trim();
    const dot = document.createElement('span');
    dot.className = 't-dot';
    const span = document.createElement('span');
    span.textContent = message;
    el.appendChild(dot);
    el.appendChild(span);
    layer.appendChild(el);
    setTimeout(() => {
      el.classList.add('out');
      setTimeout(() => el.remove(), 220);
    }, 3000);
  }

  /* ------------------------------ 抽屉侧栏 ------------------------------ */

  function ensureSidebarUi() {
    const left = $('.topbar-left');
    if (left && !$('#btnMobileMenu')) {
      const btn = document.createElement('button');
      btn.className = 'icon-btn round';
      btn.id = 'btnMobileMenu';
      btn.title = '菜单';
      btn.setAttribute('aria-label', '打开侧栏');
      btn.innerHTML = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 7h16M4 12h16M4 17h16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round"/></svg>';
      btn.addEventListener('click', (event) => {
        event.stopPropagation();
        openSidebar();
      });
      left.insertBefore(btn, left.firstChild);
    }
    if (!$('.sidebar-scrim')) {
      const scrim = document.createElement('div');
      scrim.className = 'sidebar-scrim';
      scrim.addEventListener('click', closeSidebar);
      document.body.appendChild(scrim);
    }
  }

  function openSidebar() {
    if (!isMobile()) return;
    document.body.classList.add('sidebar-open');
  }

  function closeSidebar() {
    document.body.classList.remove('sidebar-open');
  }

  function bindSidebarEvents() {
    document.addEventListener('click', (event) => {
      if (!document.body.classList.contains('sidebar-open')) return;
      const target = event.target;
      if (!(target instanceof Element)) return;
      if (target.closest('#btnNewChat') || target.closest('.chat-item') || target.closest('#btnSettings') || target.closest('.side-settings')) {
        closeSidebar();
      }
    });
    document.addEventListener('click', (event) => {
      const target = event.target;
      if (target instanceof Element && target.closest('.menu-item')) closeSidebar();
    });
    document.addEventListener('keydown', (event) => {
      if (event.key === 'Escape') closeSidebar();
    });
    window.addEventListener('resize', () => {
      if (!isMobile() || window.innerWidth > 760) closeSidebar();
      syncViewport();
    });
  }

  function bindEdgeSwipe() {
    let startX = 0;
    let startY = 0;
    let tracking = false;
    document.addEventListener('touchstart', (event) => {
      if (!isMobile() || event.touches.length !== 1) {
        tracking = false;
        return;
      }
      const touch = event.touches[0];
      startX = touch.clientX;
      startY = touch.clientY;
      const open = document.body.classList.contains('sidebar-open');
      tracking = open || startX <= 24;
    }, { passive: true });
    document.addEventListener('touchend', (event) => {
      if (!tracking) return;
      tracking = false;
      const touch = event.changedTouches[0];
      const dx = touch.clientX - startX;
      const dy = touch.clientY - startY;
      if (Math.abs(dx) < 56 || Math.abs(dy) > Math.abs(dx)) return;
      const open = document.body.classList.contains('sidebar-open');
      if (dx > 0 && !open) openSidebar();
      else if (dx < 0 && open) closeSidebar();
    }, { passive: true });
  }

  /* ------------------------------ 返回键 / 键盘 / 视口 ------------------------------ */

  function bindBackHandler() {
    window.__dcbMobileBack = function () {
      if (document.body.classList.contains('sidebar-open')) {
        closeSidebar();
        return true;
      }
      const menu = document.querySelector('#menuLayer .menu');
      const modal = document.querySelector('#modalLayer:not([hidden]) .modal');
      if (menu || modal) {
        document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }));
        return true;
      }
      const settings = $('#settingsView');
      if (settings && !settings.hidden) {
        const back = $('#setBack');
        if (back) {
          back.click();
          return true;
        }
      }
      const slash = $('#slashMenu');
      if (slash && !slash.hidden) {
        slash.hidden = true;
        return true;
      }
      return false;
    };
  }

  function syncViewport() {
    const height = window.visualViewport ? window.visualViewport.height : window.innerHeight;
    if (height > 0) document.documentElement.style.setProperty('--app-height', `${Math.round(height)}px`);
  }

  function bindViewport() {
    syncViewport();
    window.addEventListener('resize', syncViewport);
    if (window.visualViewport) {
      window.visualViewport.addEventListener('resize', syncViewport);
      window.visualViewport.addEventListener('scroll', syncViewport);
    }
    const input = $('#input');
    if (input) {
      input.addEventListener('focus', () => setTimeout(syncViewport, 120));
      input.addEventListener('blur', () => setTimeout(syncViewport, 120));
    }
  }

  function bindEnterBehavior() {
    document.addEventListener('keydown', (event) => {
      if (event.key !== 'Enter' || event.isComposing || event.keyCode === 229) return;
      const target = event.target;
      if (!(target instanceof Element) || target.id !== 'input') return;
      if (!isMobile() || event.shiftKey || event.ctrlKey || event.metaKey || event.altKey) return;
      const slash = $('#slashMenu');
      if (slash && !slash.hidden) return;
      // 移动端 Enter 换行，发送由右侧发送按钮触发
      event.stopImmediatePropagation();
      event.stopPropagation();
    }, true);
  }

  function bindSystemBars() {
    const sync = () => {
      const theme = document.documentElement.getAttribute('data-theme') || 'dark';
      if (window.dcb && typeof window.dcb.setSystemBarsTheme === 'function') {
        window.dcb.setSystemBarsTheme(theme).catch(() => {});
      }
    };
    try {
      new MutationObserver(sync).observe(document.documentElement, { attributes: true, attributeFilter: ['data-theme'] });
    } catch (e) {
      /* ignore */
    }
    sync();
  }

  /* ------------------------------ Shizuku UI ------------------------------ */

  let szStatus = { installed: false, running: false, granted: false, canRequest: false };
  let szLoaded = false;
  let szPrevGranted = null;

  function szLabel() {
    if (szStatus.granted) return '已授权';
    if (!szStatus.installed) return '未安装 Shizuku';
    if (!szStatus.running) return 'Shizuku 未运行';
    return '尚未授权';
  }

  async function requestShizuku() {
    try {
      await window.dcb.shizukuRequest();
    } catch (err) {
      mobileToast(err.message || '无法请求 Shizuku 授权', 'error');
    }
  }

  async function openShizukuApp() {
    try {
      await window.dcb.shizukuOpenApp();
    } catch (err) {
      mobileToast(err.message || '无法打开 Shizuku', 'error');
    }
  }

  function downloadShizuku() {
    window.dcb.shizukuOpenDownload().catch(() => {});
  }

  function ensureGate() {
    let gate = $('#szGate');
    if (gate) return gate;
    gate = document.createElement('div');
    gate.id = 'szGate';
    gate.hidden = true;
    gate.innerHTML = `
      <div class="sz-gate-card">
        <div class="sz-gate-logo"><img class="logo" src="assets/logo-mark.png" alt="" aria-hidden="true" /><span>DgxayCode · 移动端文件权限</span></div>
        <h2>通过 Shizuku 获得手机文件访问能力</h2>
        <p>工作模式读写手机文件、执行终端命令需要 ADB 权限。DgxayCode 不申请传统存储权限，而是通过 <b>Shizuku</b> 获取 ADB 权限；授权一次后即可直接操作文件，不再逐次提醒或反复确认。</p>
        <ol>
          <li>下载并安装 Shizuku</li>
          <li>打开 Shizuku，按引导通过无线调试或 ADB 启动服务</li>
          <li>回到这里点击「授权 Shizuku」，在系统弹窗中允许一次</li>
        </ol>
        <div class="sz-status" id="szGateStatus"><i></i><span>${szLabel()}</span></div>
        <div class="sz-actions" id="szGateActions"></div>
      </div>`;
    document.body.appendChild(gate);
    return gate;
  }

  function renderGate() {
    const gate = ensureGate();
    if (!szLoaded || szStatus.granted || localStorage.getItem('dcb.shizukuGateDismissed') === '1') {
      gate.hidden = true;
      return;
    }
    gate.hidden = false;
    const statusEl = $('#szGateStatus', gate);
    if (statusEl) {
      statusEl.classList.toggle('on', Boolean(szStatus.granted));
      statusEl.innerHTML = `<i></i><span>${szLabel()}</span>`;
    }
    const actions = $('#szGateActions', gate);
    if (!actions) return;
    actions.innerHTML = '';
    const makeButton = (label, variant, handler) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = `btn ${variant || ''}`.trim();
      btn.textContent = label;
      btn.addEventListener('click', handler);
      actions.appendChild(btn);
    };
    makeButton('下载 Shizuku', '', downloadShizuku);
    if (szStatus.installed) makeButton('打开 Shizuku', '', openShizukuApp);
    if (szStatus.running && !szStatus.granted) makeButton('授权 Shizuku', 'btn-primary', requestShizuku);
    if (!szStatus.running || !szStatus.installed) {
      makeButton('刷新状态', '', () => refreshShizuku());
    }
    makeButton('稍后（仅对话）', '', () => {
      localStorage.setItem('dcb.shizukuGateDismissed', '1');
      gate.hidden = true;
      mobileToast('可稍后在「设置 → 数据与关于 → Shizuku 权限」中授权');
    });
  }

  function ensureWorkChip() {
    const wsAdd = $('#wsAdd');
    if (!wsAdd) return;
    let chip = $('#wsShizuku');
    if (chip) return;
    const group = wsAdd.closest('.wb-workspace');
    if (!group) return;
    chip = document.createElement('button');
    chip.id = 'wsShizuku';
    chip.className = 'ws-add';
    chip.type = 'button';
    chip.title = 'Shizuku 手机文件权限';
    chip.addEventListener('click', () => {
      if (szStatus.granted) {
        mobileToast('Shizuku 已授权，可直接读写手机文件');
      } else if (!szStatus.installed) {
        downloadShizuku();
        mobileToast('请先下载安装 Shizuku，启动服务后回到这里授权', 'warn');
      } else if (!szStatus.running) {
        openShizukuApp();
        mobileToast('请先在 Shizuku 中启动服务，再回到这里授权', 'warn');
      } else {
        requestShizuku();
      }
    });
    group.insertBefore(chip, wsAdd);
  }

  function renderWorkChip() {
    ensureWorkChip();
    const chip = $('#wsShizuku');
    if (!chip) return;
    const text = szStatus.granted
      ? 'Shizuku 已授权'
      : !szStatus.installed
        ? '安装 Shizuku'
        : !szStatus.running
          ? '启动 Shizuku'
          : '授权 Shizuku';
    chip.textContent = text;
    chip.hidden = Boolean(szStatus.granted);
  }

  function settingsCardHtml() {
    return `
      <div class="sz-card-head">
        <span class="sz-card-title">Shizuku 权限（手机文件访问）</span>
        <span class="sz-badge ${szStatus.granted ? 'on' : ''}">${szLabel()}</span>
      </div>
      <p class="sz-card-desc">工作模式的文件读写、目录浏览与终端命令通过 Shizuku 获取 ADB 权限执行。首次需要你自行下载并启动 Shizuku，并在应用内授权一次；授权后应用可直接完成手机文件操作，无需额外提醒或反复确认。${szStatus.granted ? '当前已授权。' : ''}</p>
      <div class="sz-card-actions">
        <button class="btn btn-sm" type="button" data-sz="download">下载 Shizuku</button>
        <button class="btn btn-sm" type="button" data-sz="open">打开 Shizuku</button>
        ${szStatus.running && !szStatus.granted ? '<button class="btn btn-sm btn-primary" type="button" data-sz="auth">授权 Shizuku</button>' : ''}
        <button class="btn btn-sm" type="button" data-sz="refresh">刷新状态</button>
      </div>`;
  }

  function bindSettingsCardActions(card) {
    card.querySelectorAll('[data-sz]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const action = btn.dataset.sz;
        if (action === 'download') downloadShizuku();
        else if (action === 'open') openShizukuApp();
        else if (action === 'auth') requestShizuku();
        else if (action === 'refresh') refreshShizuku();
      });
    });
  }

  function renderSettingsCards() {
    document.querySelectorAll('#setBody .sz-shizuku-card').forEach((card) => {
      card.innerHTML = settingsCardHtml();
      bindSettingsCardActions(card);
    });
  }

  function injectSettingsCard() {
    if (!isMobile()) return;
    const body = $('#setBody');
    if (!body) return;
    const active = $('#setNav button.active');
    if (!active || active.dataset.tab !== 'data') return;
    if (body.querySelector('.sz-shizuku-card')) return;
    const card = document.createElement('div');
    card.className = 'card sz-card sz-shizuku-card';
    card.innerHTML = settingsCardHtml();
    bindSettingsCardActions(card);
    body.insertBefore(card, body.firstChild);

    const skillCard = document.createElement('div');
    skillCard.className = 'card sz-card sz-skill-card';
    skillCard.innerHTML = `
      <div class="sz-card-head">
        <span class="sz-card-title">技能（Skills）</span>
      </div>
      <p class="sz-card-desc">把技能文件夹（含 SKILL.md）或单个 name.md 放入应用数据目录的 skills/，也可以从手机选择 .md 文件导入。在输入框输入 /技能 可查看并启用。</p>
      <div class="sz-card-actions"><button class="btn btn-sm" type="button" data-skill-import>导入技能文件</button></div>`;
    const importBtn = skillCard.querySelector('[data-skill-import]');
    if (importBtn) {
      importBtn.addEventListener('click', async () => {
        importBtn.disabled = true;
        try {
          const count = await window.dcb.importSkill();
          mobileToast(count > 0 ? `已导入 ${count} 个技能文件` : '未导入技能文件');
        } catch (err) {
          mobileToast(err.message || '导入技能失败', 'error');
        }
        importBtn.disabled = false;
      });
    }
    body.insertBefore(skillCard, card.nextSibling);
  }

  function renderOnboardingCard() {
    if (!isMobile()) return;
    const onboard = $('#onboard');
    if (!onboard || onboard.hidden) return;
    const body = $('#obBody');
    if (!body) return;
    let card = body.querySelector('.ob-shizuku');
    if (!card) {
      if (body.querySelector('#obModels')) return;
      card = document.createElement('div');
      card.className = 'ob-shizuku';
      const anchor = body.querySelector('#obErr');
      if (anchor && anchor.parentNode === body) body.insertBefore(card, anchor);
      else body.appendChild(card);
    }
    const sig = `${szLabel()}|${szStatus.running}|${szStatus.granted}`;
    if (card.dataset.sig === sig) return;
    card.dataset.sig = sig;
    card.innerHTML = `
      <div><b>手机文件权限：Shizuku（ADB）</b> · ${szLabel()}<br />工作模式读写手机文件需要先自行下载并启动 Shizuku，然后在应用内授权一次；授权后可直接操作文件，不再反复确认。</div>
      <div class="ob-shizuku-actions">
        <button class="btn btn-sm" type="button" data-obsz="download">下载</button>
        <button class="btn btn-sm" type="button" data-obsz="open">打开 Shizuku</button>
        ${szStatus.running && !szStatus.granted ? '<button class="btn btn-sm btn-primary" type="button" data-obsz="auth">授权</button>' : ''}
        ${szStatus.granted ? '<button class="btn btn-sm" type="button" data-obsz="refresh">已授权</button>' : ''}
      </div>`;
    card.querySelectorAll('[data-obsz]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const action = btn.dataset.obsz;
        if (action === 'download') downloadShizuku();
        else if (action === 'open') openShizukuApp();
        else if (action === 'auth') requestShizuku();
        else refreshShizuku();
      });
    });
  }

  function localizeOnboarding() {
    const legal = document.querySelector('.ob-legal');
    if (legal && !legal.dataset.android) {
      legal.dataset.android = '1';
      legal.innerHTML = '配置保存在本机应用私有目录，密钥不会上传。';
    }
  }


  function localizeGeneralTab() {
    const active = $('#setNav button.active');
    if (!active || active.dataset.tab !== 'general') return;
    const sel = $('#setSendKey');
    if (!sel) return;
    const row = sel.closest('.set-row');
    if (!row || row.dataset.android === '1') return;
    row.dataset.android = '1';
    const desc = row.querySelector('.sr-desc');
    if (desc) desc.textContent = '移动端默认由右侧发送按钮发送，Enter 仅换行；外接键盘可切换为 Ctrl + Enter 发送';
    const enterOpt = sel.querySelector('option[value="enter"]');
    if (enterOpt) enterOpt.textContent = '发送按钮（Enter 换行）';
  }

  function renderShizukuUi() {
    localizeGeneralTab();
    renderGate();
    renderWorkChip();
    renderSettingsCards();
    renderOnboardingCard();
    localizeOnboarding();
  }

  function applyShizukuStatus(status, fromEvent) {
    if (!status || typeof status !== 'object') return;
    const was = szPrevGranted;
    szStatus = {
      installed: Boolean(status.installed),
      running: Boolean(status.running),
      granted: Boolean(status.granted),
      canRequest: Boolean(status.canRequest)
    };
    szLoaded = true;
    if (fromEvent && szStatus.granted && was === false) {
      mobileToast('Shizuku 已授权，可直接读写手机文件');
    }
    szPrevGranted = szStatus.granted;
    renderShizukuUi();
  }

  async function refreshShizuku() {
    try {
      const status = await window.dcb.shizukuStatus();
      applyShizukuStatus(status, false);
    } catch (err) {
      szLoaded = true;
      renderShizukuUi();
    }
  }

  function bindShizuku() {
    ensureGate();
    ensureWorkChip();
    if (window.dcb && typeof window.dcb.onShizukuEvent === 'function') {
      window.dcb.onShizukuEvent((status) => applyShizukuStatus(status, true));
    }
    refreshShizuku();

    const setBody = $('#setBody');
    if (setBody) {
      new MutationObserver(() => {
        if (isMobile()) setTimeout(() => { injectSettingsCard(); localizeGeneralTab(); }, 0);
      }).observe(setBody, { childList: true });
    }
    const setNav = $('#setNav');
    if (setNav) {
      setNav.addEventListener('click', (event) => {
        const btn = event.target instanceof Element ? event.target.closest('button[data-tab]') : null;
        if (btn) {
          setTimeout(() => {
            injectSettingsCard();
            localizeGeneralTab();
            try {
              btn.scrollIntoView({ inline: 'center', block: 'nearest', behavior: 'smooth' });
            } catch (e) {
              /* ignore */
            }
          }, 30);
        }
      });
    }
    const onboard = $('#onboard');
    if (onboard) {
      new MutationObserver(() => {
        localizeOnboarding();
        renderOnboardingCard();
      }).observe(onboard, { childList: true, subtree: true });
    }
    document.addEventListener('visibilitychange', () => {
      if (!document.hidden) refreshShizuku();
    });
  }

  /* ------------------------------ 初始化 ------------------------------ */

  function init() {
    document.body.classList.add('platform-android');
    ensureSidebarUi();
    bindSidebarEvents();
    bindEdgeSwipe();
    bindBackHandler();
    bindViewport();
    bindEnterBehavior();
    bindSystemBars();
    bindShizuku();
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();
