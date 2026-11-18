import { createApiClient } from './api.js';
import { createStore } from './store.js';
import { createPollingRegistry } from './polling.js';
import { createRouter, homeForRole, routeHash } from './router.js';
import { h, replaceChildren, showError, showLoading, toast } from './components/feedback.js';
import { friendlyError } from './components/errors.js';
import { renderLogin } from './views/auth/login.js';
import { renderRegister } from './views/auth/register.js';
import { renderNotFound } from './views/not-found.js';
import { renderHome } from './views/home.js';
import { renderCourse } from './views/course/index.js';
import { renderTask } from './views/task/index.js';
import { renderGuide } from './views/guide/index.js';
import { renderAdmin } from './views/admin/index.js';

const host = document.getElementById('app');
const userBox = document.getElementById('user-box');
const modeBox = document.getElementById('mode');

const store = createStore();
const polling = createPollingRegistry();
let router = null;

const api = createApiClient({
  onSessionExpired: ({ reason }) => {
    store.clearSession(reason);
    polling.stopAll();
    toast(reason === 'disabled' ? '账号已被停用，请联系管理员' : '会话已失效，请重新登录');
    if (location.hash !== '#/login') location.hash = '#/login';
  }
});

function navigate(name, options = {}) {
  const target = routeHash({ name, params: options.params || {} });
  if (location.hash === target) {
    if (options.reload !== false) renderCurrent({ force: true });
    return;
  }
  location.hash = target;
}

function renderHeader() {
  const { session, runtime } = store.get();
  if (modeBox) {
    if (!runtime) {
      modeBox.textContent = '检测中…';
      modeBox.className = 'mode';
    } else if (runtime.llmAvailable) {
      modeBox.textContent = `在线模式 · ${runtime.modelPro || '已配置'}`;
      modeBox.className = 'mode online';
    } else {
      modeBox.textContent = '模型未配置 · 索引与生成不可用';
      modeBox.className = 'mode offline';
    }
  }
  if (!userBox) return;
  userBox.replaceChildren();
  if (session.status !== 'authenticated' || !session.user) return;
  const user = session.user;
  userBox.appendChild(h('span', {
    className: 'small muted',
    text: user.displayName || user.username || ''
  }));
  if (user.role === 'ADMIN') {
    userBox.appendChild(h('span', { className: 'badge run', text: '管理员' }));
    userBox.appendChild(h('a', { className: 'small', href: '#/admin', text: '管理后台' }));
  }
  userBox.appendChild(h('button', {
    type: 'button',
    className: 'small',
    text: '退出',
    onclick: logout
  }));
}

async function logout() {
  try {
    await api.post('/api/auth/logout');
  } catch (error) {
    if (!error || error.status !== 401) toast('退出时网络异常，已在本地清理会话');
  }
  store.clearSession('logout');
  polling.stopAll();
  navigate('login');
}

function renderPending(ctx, title) {
  replaceChildren(ctx.host, h('section', { className: 'card' }, [
    h('h1', { text: title }),
    h('p', { className: 'muted', text: '该页面将在后续批次实现。' }),
    h('button', {
      type: 'button',
      className: 'small',
      text: '返回首页',
      onclick: () => ctx.navigate(homeForRole(ctx.user && ctx.user.role))
    })
  ]));
}

function viewFor(route, ctx) {
  if (route.name === 'login') return renderLogin(ctx);
  if (route.name === 'register') return renderRegister(ctx);
  if (route.name === 'home') return renderHome(ctx);
  if (route.name === 'course') return renderCourse(ctx);
  if (route.name === 'task') return renderTask(ctx);
  if (route.name === 'admin') return renderAdmin(ctx);
  if (route.name === 'guide') return renderGuide(ctx);
  if (route.name === 'adminUser') return renderAdmin(ctx);
  if (route.name === 'adminInvites') return renderAdmin(ctx);
  if (route.name === 'adminAudit') return renderAdmin(ctx);
  return renderNotFound(ctx);
}

function buildContext(route) {
  const session = store.get().session;
  return {
    host,
    route,
    api,
    store,
    polling,
    navigate,
    user: session.user,
    session,
    reload: () => renderCurrent({ force: true })
  };
}

function renderCurrent() {
  const session = store.get().session;
  if (session.status === 'unknown') {
    showLoading(host, '正在确认登录状态…');
    return;
  }
  const route = router.currentRoute();
  const decision = router.currentDecision();
  if (!route || decision.type === 'loading') {
    showLoading(host, '正在确认登录状态…');
    return;
  }
  polling.stopAll();
  const ctx = buildContext(route);
  try {
    const result = viewFor(route, ctx);
    if (result && typeof result.then === 'function') {
      result.catch(handleRenderError);
    }
  } catch (error) {
    handleRenderError(error);
  }
}

function handleRenderError(error) {
  const info = friendlyError(error, { title: '页面加载失败' });
  showError(host, error, {
    title: info.title,
    hint: info.detail || info.message,
    onRetry: () => renderCurrent({ force: true })
  });
}

router = createRouter({
  window,
  getSession: () => store.get().session,
  onDecision: ({ decision }) => {
    if (decision.type === 'render') renderCurrent();
  }
});

store.subscribe(renderHeader);

async function boot() {
  showLoading(host, '正在确认登录状态…');
  renderHeader();
  try {
    const runtime = await api.get('/api/health');
    store.set({ runtime });
  } catch (error) {
    store.set({ runtime: { llmAvailable: false, mode: 'offline' } });
  }
  try {
    const me = await api.get('/api/auth/me');
    store.setSession('authenticated', me.user);
  } catch (error) {
    store.setSession('anonymous', null, error && error.status === 401 ? 'expired' : '');
  }
  renderHeader();
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) polling.pause();
    else polling.resume();
  });
  router.start();
}

boot();
