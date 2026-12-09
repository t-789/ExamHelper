import { h, replaceChildren } from '../components/feedback.js';
import { tr } from '../i18n.js';

export function renderNotFound(ctx) {
  const { host, navigate, store } = ctx;
  const session = store.get().session;
  const role = session.user && session.user.role;
  const target = session.status === 'authenticated'
    ? (role === 'ADMIN' ? 'admin' : 'home')
    : 'login';
  replaceChildren(host, h('section', { className: 'card state state-empty' }, [
    h('h1', { text: tr('内容不存在或不可访问', 'Page Not Found or Inaccessible') }),
    h('p', { className: 'muted', text: tr('该页面可能已被移除，或你没有访问权限。', 'This page may have been removed or you do not have permission to view it.') }),
    h('button', {
      type: 'button',
      className: 'primary',
      text: role === 'ADMIN' ? tr('返回管理首页', 'Back to Admin') : tr('返回首页', 'Back to Home'),
      onclick: () => navigate(target)
    })
  ]));
}