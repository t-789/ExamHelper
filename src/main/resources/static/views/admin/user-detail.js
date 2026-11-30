import { h, replaceChildren, showError, showLoading } from '../../components/feedback.js';
import { friendlyError } from '../../components/errors.js';
import { formatDateTime, formatNumber } from '../../model.js';
import { userStatusBadge } from './users.js';
import { rechargeUser, setUserBudget, toggleUserStatus } from './user-actions.js';
import { renderResultCard } from '../../components/result-card.js';

function infoRow(label, value) {
  return h('div', { className: 'stat' }, [
    h('div', { className: 'num small-num', text: String(value ?? '—') }),
    h('div', { className: 'label', text: label })
  ]);
}

export async function renderUserDetail(container, ctx, userId) {
  showLoading(container, '正在加载用户详情…');
  let user;
  try {
    user = await ctx.api.get(`/api/admin/users/${encodeURIComponent(userId)}`);
  } catch (error) {
    const info = friendlyError(error, { title: '用户详情加载失败' });
    showError(container, error, {
      title: info.title,
      hint: info.detail || info.message,
      onRetry: () => renderUserDetail(container, ctx, userId)
    });
    return;
  }

  const resultHost = h('div', { className: 'action-result', 'aria-live': 'polite' });
  const budgetInput = h('input', {
    type: 'text',
    inputmode: 'numeric',
    value: String(user.dailyBudgetTokens || 0),
    'aria-label': '基础日额度（tokens）'
  });
  const refresh = () => renderUserDetail(container, ctx, userId);

  const actionHost = h('div', { className: 'action-grid' }, [
    h('section', { className: 'card' }, [
      h('h2', { text: '充值（恢复原始额度）' }),
      h('p', { className: 'muted small', text: '将今日已用额度清零，恢复到该用户的基础日额度；不会删除历史用量或审计记录。' }),
      h('button', {
        type: 'button',
        className: 'primary',
        text: '充值',
        onclick: async () => {
          const result = await rechargeUser({ api: ctx.api, store: ctx.store, user, confirm: ctx.confirm });
          if (!result) return;
          renderResultCard(resultHost, {
            kind: result.ok ? 'success' : 'error',
            title: result.ok ? '充值完成' : '充值失败',
            message: result.ok ? '已恢复至原始额度，今日已用量为 0。' : result.message,
            details: result.ok ? [
              { label: '目标用户', value: user.username },
              { label: '今日已用', value: formatNumber(result.usedToday) },
              { label: '操作时间', value: formatDateTime(result.resetAt) }
            ] : []
          });
          if (result.ok) refresh();
        }
      })
    ]),
    h('section', { className: 'card' }, [
      h('h2', { text: '设置基础日额度' }),
      h('p', { className: 'muted small', text: '0 表示使用系统统一默认额度；输入非负整数。' }),
      h('div', { className: 'field' }, [
        h('label', { className: 'small muted', for: 'admin-budget', text: '基础日额度（tokens）' }),
        budgetInput
      ]),
      h('button', {
        type: 'button',
        className: 'primary',
        text: '保存额度',
        onclick: async () => {
          const result = await setUserBudget({
            api: ctx.api,
            store: ctx.store,
            user,
            value: budgetInput.value
          });
          renderResultCard(resultHost, {
            kind: result.ok ? 'success' : 'error',
            title: result.ok ? '额度已更新' : '额度更新失败',
            message: result.ok ? '今日额度将按新的基础日额度计算。' : result.message,
            details: result.ok ? [
              { label: '基础日额度', value: formatNumber(result.user.dailyBudgetTokens) },
              { label: '今日额度', value: formatNumber(result.user.effectiveDailyLimit) }
            ] : []
          });
          if (result.ok) refresh();
        }
      })
    ]),
    h('section', { className: 'card' }, [
      h('h2', { text: '账号状态' }),
      h('p', { className: 'muted small', text: user.status === 'ACTIVE' ? '停用后该用户将无法继续访问，可随时重新启用。' : '重新启用后用户可以继续使用。' }),
      h('div', { className: 'row' }, [
        userStatusBadge(user.status),
        h('button', {
          type: 'button',
          className: user.status === 'ACTIVE' ? 'danger' : '',
          text: user.status === 'ACTIVE' ? '停用账号' : '启用账号',
          onclick: async () => {
            const result = await toggleUserStatus({ api: ctx.api, store: ctx.store, user });
            renderResultCard(resultHost, {
              kind: result.ok ? 'success' : 'error',
              title: result.ok ? '账号状态已更新' : '操作失败',
              message: result.ok ? (result.user.status === 'ACTIVE' ? '账号已启用。' : '账号已停用。') : result.message
            });
            if (result.ok) refresh();
          }
        })
      ])
    ])
  ]);

  replaceChildren(container, [
    h('div', { className: 'row space-between' }, [
      h('a', { className: 'small', href: '#/admin', text: '← 返回用户列表' }),
      h('span', { className: 'muted small', text: user.id })
    ]),
    h('section', { className: 'card' }, [
      h('div', { className: 'row space-between' }, [
        h('h2', { text: user.displayName || user.username }),
        userStatusBadge(user.status)
      ]),
      h('div', { className: 'stats' }, [
        infoRow('用户名', user.username),
        infoRow('角色', user.role === 'ADMIN' ? '管理员' : '学生'),
        infoRow('基础日额度', formatNumber(user.dailyBudgetTokens)),
        infoRow('今日额度', formatNumber(user.effectiveDailyLimit)),
        infoRow('今日已用', formatNumber(user.usedToday)),
        infoRow('累计用量', formatNumber(user.totalUsed)),
        infoRow('注册时间', formatDateTime(user.createdAt)),
        infoRow('最近登录', formatDateTime(user.lastLoginAt)),
        user.inviteCode ? infoRow('注册邀请码', user.inviteCode) : null
      ].filter(Boolean)),
      h('p', { className: 'muted small', text: '响应不包含密码哈希、会话标识等敏感信息。' })
    ]),
    actionHost,
    resultHost
  ]);
}