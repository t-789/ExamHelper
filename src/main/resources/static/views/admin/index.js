import { h, replaceChildren, showLoading, toast } from '../../components/feedback.js';
import { renderUsers } from './users.js';
import { renderUserDetail } from './user-detail.js';
import { renderInvites } from './invites.js';
import { renderAudit } from './audit.js';

const TABS = [
  { name: 'admin', label: '用户管理' },
  { name: 'adminInvites', label: '邀请码' },
  { name: 'adminAudit', label: '操作记录' }
];

function shell(ctx) {
  const { host, route, navigate, user } = ctx;
  const active = route.name === 'adminUser' ? 'admin' : route.name;
  const content = h('div', { className: 'admin-content' });
  replaceChildren(host, [
    h('div', { className: 'page-head' }, [
      h('div', {}, [
        h('h1', { text: '管理后台' }),
        h('p', { className: 'muted small', text: `当前管理员：${user && (user.displayName || user.username) || 'admin'}` })
      ]),
      h('div', { className: 'row' }, [
        h('button', {
          type: 'button',
          className: 'small',
          text: '退出登录',
          onclick: async () => {
            try {
              await ctx.api.post('/api/auth/logout');
            } catch (error) {
              if (!error || error.status !== 401) toast('退出时网络异常');
            }
            ctx.store.clearSession('logout');
            navigate('login');
          }
        })
      ])
    ]),
    h('nav', { className: 'admin-tabs', 'aria-label': '管理功能' }, TABS.map(tab => h('button', {
      type: 'button',
      className: tab.name === active ? 'active' : '',
      text: tab.label,
      'aria-current': tab.name === active ? 'page' : null,
      onclick: () => navigate(tab.name, { reload: false })
    }))),
    content
  ]);
  return content;
}

export async function renderAdmin(ctx) {
  showLoading(ctx.host, '正在加载管理后台…');
  const content = shell(ctx);
  const { route } = ctx;
  if (route.name === 'adminUser') return renderUserDetail(content, ctx, route.params.id);
  if (route.name === 'adminInvites') return renderInvites(content, ctx);
  if (route.name === 'adminAudit') return renderAudit(content, ctx);
  return renderUsers(content, ctx);
}