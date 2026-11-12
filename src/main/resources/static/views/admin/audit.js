import { h, replaceChildren, showError, showLoading } from '../../components/feedback.js';
import { friendlyError } from '../../components/errors.js';
import { formatDateTime, formatNumber } from '../../model.js';

const ACTION_LABEL = Object.freeze({
  USER_QUOTA_RESET: '充值恢复额度',
  USER_BUDGET_SET: '设置基础额度',
  USER_STATUS_SET: '修改账号状态',
  INVITE_CREATE: '生成邀请码',
  INVITE_DISABLE: '停用邀请码'
});

const TARGET_LABEL = Object.freeze({
  USER: '用户',
  INVITE: '邀请码'
});

export function auditActionLabel(action) {
  return ACTION_LABEL[String(action || '')] || String(action || '未知操作');
}

export function auditTargetLabel(type) {
  return TARGET_LABEL[String(type || '')] || String(type || '未知对象');
}

export function parseAuditDetail(detail) {
  if (!detail) return { ok: false, entries: [] };
  try {
    const parsed = JSON.parse(String(detail));
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return { ok: false, entries: [] };
    }
    const entries = Object.entries(parsed)
      .filter(([, value]) => value !== null && value !== undefined)
      .map(([key, value]) => ({ key, value: typeof value === 'object' ? JSON.stringify(value) : String(value) }));
    return { ok: true, entries };
  } catch (error) {
    return { ok: false, entries: [] };
  }
}

function detailCell(detail) {
  const parsed = parseAuditDetail(detail);
  if (!parsed.ok) {
    return h('span', { className: 'muted small', text: '详情不可用' });
  }
  if (!parsed.entries.length) {
    return h('span', { className: 'muted small', text: '无附加详情' });
  }
  return h('dl', { className: 'audit-detail' }, parsed.entries.flatMap(entry => [
    h('dt', { text: entry.key }),
    h('dd', { text: entry.value })
  ]));
}

export async function renderAudit(container, ctx) {
  const state = { page: 1, size: 20 };
  const listHost = h('section', { className: 'card' });
  const pagerHost = h('div', { className: 'row' });

  async function load() {
    showLoading(listHost, '正在加载操作记录…');
    try {
      const data = await ctx.api.get(`/api/admin/audit?page=${state.page}&size=${state.size}`);
      drawList(data);
    } catch (error) {
      const info = friendlyError(error, { title: '操作记录加载失败' });
      showError(listHost, error, {
        title: info.title,
        hint: info.detail || info.message,
        onRetry: load
      });
    }
  }

  function drawList(data) {
    const items = Array.isArray(data.items) ? data.items : [];
    const total = Number(data.total || 0);
    const page = Number(data.page || 1);
    const size = Number(data.size || 20);
    const pages = Math.max(1, Math.ceil(total / size));
    const children = [
      h('div', { className: 'row space-between' }, [
        h('h2', { text: '管理操作记录' }),
        h('span', { className: 'muted small', text: `共 ${formatNumber(total)} 条 · 只读` })
      ]),
      h('p', { className: 'muted small', text: '不提供编辑、删除、导出或失败重试操作。' })
    ];
    if (!items.length) {
      children.push(h('p', { className: 'muted small', text: '暂无管理操作记录。' }));
    } else {
      children.push(h('div', { className: 'table-wrap' }, [
        h('table', {}, [
          h('thead', {}, [h('tr', {}, [
            h('th', { text: '时间' }),
            h('th', { text: '操作' }),
            h('th', { text: '对象' }),
            h('th', { text: '详情' })
          ])]),
          h('tbody', {}, items.map(item => h('tr', {}, [
            h('td', { text: formatDateTime(item.createdAt) }),
            h('td', { text: auditActionLabel(item.action) }),
            h('td', {}, [
              h('div', { text: auditTargetLabel(item.targetType) }),
              h('div', { className: 'muted small mono', text: item.targetId || '—' })
            ]),
            h('td', {}, [detailCell(item.detail)])
          ])))
        ])
      ]));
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

  replaceChildren(container, [listHost, pagerHost]);
  load();
}