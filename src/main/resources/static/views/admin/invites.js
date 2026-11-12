import { h, replaceChildren, showEmpty, showError, showLoading } from '../../components/feedback.js';
import { friendlyError } from '../../components/errors.js';
import { confirmAction } from '../../components/confirm-dialog.js';
import { formatDateTime, formatNumber } from '../../model.js';
import { renderInviteCreate } from './invite-create.js';

const STATUS_LABEL = Object.freeze({
  UNUSED: '未使用',
  USED: '已使用',
  DISABLED: '已停用',
  EXPIRED: '不可用的历史数据'
});

export function normalizeInvite(item) {
  const source = item || {};
  const status = String(source.status || '').toUpperCase();
  return {
    code: String(source.code || ''),
    codeMasked: String(source.codeMasked || ''),
    status: STATUS_LABEL[status] ? status : '',
    statusLabel: STATUS_LABEL[status] || '未知',
    usedBy: source.usedBy ? String(source.usedBy) : '',
    batchId: source.batchId ? String(source.batchId) : '',
    createdAt: Number(source.createdAt) || 0,
    usedAt: Number(source.usedAt) || 0,
    canDisable: status === 'UNUSED'
  };
}

export function inviteStatusBadge(invite) {
  const className = invite.status === 'UNUSED' ? 'ok'
    : invite.status === 'USED' ? 'run'
      : invite.status === 'DISABLED' ? 'err' : 'skip';
  return h('span', { className: `badge ${className}`, text: invite.statusLabel });
}

function inviteRow(invite, ctx, reload) {
  const children = [
    h('div', { className: 'grow' }, [
      h('div', { className: 'mono', text: invite.codeMasked || '—' }),
      h('div', {
        className: 'muted small',
        text: [
          `批次 ${invite.batchId || '—'}`,
          `创建于 ${formatDateTime(invite.createdAt)}`,
          invite.usedBy ? `使用者 ${invite.usedBy}` : ''
        ].filter(Boolean).join(' · ')
      })
    ]),
    inviteStatusBadge(invite)
  ];
  if (invite.canDisable) {
    children.push(h('button', {
      type: 'button',
      className: 'small danger',
      text: '停用',
      onclick: async () => {
        const confirmed = await confirmAction({
          title: '停用邀请码？',
          message: '停用后该邀请码将无法再用于注册。此操作不可恢复。',
          confirmLabel: '确认停用',
          danger: true
        });
        if (!confirmed) return;
        if (!ctx.store.acquire(`invite:disable:${invite.code}`)) return;
        try {
          await ctx.api.request(`/api/admin/invites/${encodeURIComponent(invite.code)}`, { method: 'PATCH' });
          reload();
        } catch (error) {
          const info = friendlyError(error, { title: '停用失败' });
          showError(children[0], error, { title: info.title, hint: info.message });
        } finally {
          ctx.store.release(`invite:disable:${invite.code}`);
        }
      }
    }));
  }
  return h('div', { className: 'invite-row' }, children);
}

export async function renderInvites(container, ctx) {
  const state = { page: 1, size: 20 };
  const createHost = h('section', { className: 'card' });
  const listHost = h('section', { className: 'card' });
  const pagerHost = h('div', { className: 'row' });

  function drawList(data) {
    const items = (Array.isArray(data.items) ? data.items : [])
      .map(normalizeInvite)
      .filter(item => item.codeMasked);
    const total = Number(data.total || 0);
    const page = Number(data.page || 1);
    const size = Number(data.size || 20);
    const pages = Math.max(1, Math.ceil(total / size));

    const children = [
      h('div', { className: 'row space-between' }, [
        h('h2', { text: '邀请码列表' }),
        h('span', { className: 'muted small', text: `共 ${formatNumber(total)} 个 · 全部永久有效` })
      ]),
      h('p', { className: 'muted small', text: '列表只显示脱敏值。已使用的邀请码绑定唯一用户，不支持解绑或换绑。' })
    ];
    if (!items.length) {
      children.push(h('p', { className: 'muted small', text: '还没有邀请码。' }));
    } else {
      children.push(h('div', { className: 'invite-list' }, items.map(item => inviteRow(item, ctx, load))));
    }
    replaceChildren(listHost, children);

    replaceChildren(pagerHost, [
      h('button', {
        type: 'button',
        className: 'small',
        text: '上一页',
        disabled: page <= 1,
        onclick: () => { state.page = Math.max(1, page - 1); load(); }
      }),
      h('span', { className: 'muted small', text: `第 ${page} / ${pages} 页` }),
      h('button', {
        type: 'button',
        className: 'small',
        text: '下一页',
        disabled: page >= pages,
        onclick: () => { state.page = Math.min(pages, page + 1); load(); }
      })
    ]);
  }

  async function load() {
    showLoading(listHost, '正在加载邀请码…');
    try {
      const data = await ctx.api.get(`/api/admin/invites?page=${state.page}&size=${state.size}`);
      drawList(data);
    } catch (error) {
      const info = friendlyError(error, { title: '邀请码列表加载失败' });
      showError(listHost, error, {
        title: info.title,
        hint: info.detail || info.message,
        onRetry: load
      });
    }
  }

  replaceChildren(container, [createHost, listHost, pagerHost]);
  renderInviteCreate(createHost, ctx, { onCreated: load });
  load();
}