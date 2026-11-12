import { h, replaceChildren } from '../components/feedback.js';

export function renderNotFound(ctx) {
  const { host, navigate, store } = ctx;
  const session = store.get().session;
  const role = session.user && session.user.role;
  const target = session.status === 'authenticated'
    ? (role === 'ADMIN' ? 'admin' : 'home')
    : 'login';
  replaceChildren(host, h('section', { className: 'card state state-empty' }, [
    h('h1', { text: '内容不存在或不可访问' }),
    h('p', { className: 'muted', text: '该页面可能已被移除，或你没有访问权限。' }),
    h('button', {
      type: 'button',
      className: 'primary',
      text: role === 'ADMIN' ? '返回管理首页' : '返回首页',
      onclick: () => navigate(target)
    })
  ]));
}