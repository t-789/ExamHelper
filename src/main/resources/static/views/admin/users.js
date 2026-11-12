import { h, replaceChildren, showEmpty, showError, showLoading } from '../../components/feedback.js';
import { friendlyError } from '../../components/errors.js';
import { formatDateTime, formatNumber } from '../../model.js';

const STATUS_OPTIONS = [
  { value: '', label: '全部状态' },
  { value: 'ACTIVE', label: '正常' },
  { value: 'DISABLED', label: '已停用' }
];

export function userStatusBadge(status) {
  const className = status === 'ACTIVE' ? 'ok' : 'err';
  return h('span', { className: `badge ${className}`, text: status === 'ACTIVE' ? '正常' : '已停用' });
}

export function normalizeUserFilters(values = {}) {
  const status = String(values.status || '');
  return {
    page: Math.max(1, Number(values.page) || 1),
    q: String(values.q ?? '').trim(),
    status: status === 'ACTIVE' || status === 'DISABLED' ? status : ''
  };
}

export function buildUsersQuery(filters, size = 20) {
  const normalized = normalizeUserFilters(filters);
  const params = new URLSearchParams();
  params.set('page', String(normalized.page));
  params.set('size', String(size));
  if (normalized.q) params.set('q', normalized.q);
  if (normalized.status) params.set('status', normalized.status);
  return params.toString();
}

function readFilters(ctx) {
  const view = ctx.store.get().view || {};
  return normalizeUserFilters(view.adminUsers || {});
}

function saveFilters(ctx, filters) {
  ctx.store.setView({ adminUsers: { ...filters } });
}

export async function renderUsers(container, ctx) {
  const filters = readFilters(ctx);
  const searchInput = h('input', {
    type: 'search',
    value: filters.q,
    placeholder: '搜索用户名或显示名称',
    'aria-label': '搜索用户'
  });
  const statusSelect = h('select', { 'aria-label': '按状态筛选' }, STATUS_OPTIONS.map(option => {
    const element = h('option', { value: option.value, text: option.label });
    if (option.value === filters.status) element.selected = true;
    return element;
  }));
  const listHost = h('div');
  const pagerHost = h('div', { className: 'row' });

  async function load() {
    saveFilters(ctx, filters);
    showLoading(listHost, '正在加载用户…');
    try {
      const params = new URLSearchParams({
        page: String(filters.page),
        size: '20'
      });
      if (filters.q.trim()) params.set('q', filters.q.trim());
      if (filters.status) params.set('status', filters.status);
      const data = await ctx.api.get(`/api/admin/users?${params.toString()}`);
      drawList(data);
    } catch (error) {
      const info = friendlyError(error, { title: '用户列表加载失败' });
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
    if (!items.length) {
      showEmpty(listHost, { title: '没有符合条件的用户', hint: '调整搜索词或状态筛选后重试。' });
    } else {
      replaceChildren(listHost, h('div', { className: 'table-wrap' }, [
        h('table', {}, [
          h('thead', {}, [h('tr', {}, [
            h('th', { text: '用户' }),
            h('th', { text: '角色' }),
            h('th', { text: '状态' }),
            h('th', { text: '今日已用 / 额度' }),
            h('th', { text: '累计用量' }),
            h('th', { text: '最近登录' }),
            h('th', { text: '' })
          ])]),
          h('tbody', {}, items.map(user => h('tr', {}, [
            h('td', {}, [
              h('div', { text: user.displayName || user.username }),
              h('div', { className: 'muted small mono', text: user.username })
            ]),
            h('td', { text: user.role === 'ADMIN' ? '管理员' : '学生' }),
            h('td', {}, [userStatusBadge(user.status)]),
            h('td', { text: `${formatNumber(user.usedToday)} / ${formatNumber(user.effectiveDailyLimit)}` }),
            h('td', { text: formatNumber(user.totalUsed) }),
            h('td', { text: formatDateTime(user.lastLoginAt) }),
            h('td', {}, [
              h('a', { className: 'small', href: `#/admin/users/${encodeURIComponent(user.id)}`, text: '详情' })
            ])
          ])))
        ])
      ]));
    }
    replaceChildren(pagerHost, [
      h('button', {
        type: 'button',
        className: 'small',
        text: '上一页',
        disabled: page <= 1,
        onclick: () => {
          filters.page = Math.max(1, page - 1);
          load();
        }
      }),
      h('span', { className: 'muted small', text: `第 ${page} / ${pages} 页 · 共 ${formatNumber(total)} 人` }),
      h('button', {
        type: 'button',
        className: 'small',
        text: '下一页',
        disabled: page >= pages,
        onclick: () => {
          filters.page = Math.min(pages, page + 1);
          load();
        }
      })
    ]);
  }

  function submitSearch() {
    filters.q = searchInput.value;
    filters.status = statusSelect.value;
    filters.page = 1;
    load();
  }

  searchInput.addEventListener('keydown', event => {
    if (event.key === 'Enter') submitSearch();
  });

  replaceChildren(container, h('section', { className: 'card' }, [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: '用户列表' }),
      h('span', { className: 'muted small', text: '密码、哈希与会话标识不会出现在此列表' })
    ]),
    h('div', { className: 'admin-filters' }, [
      h('div', { className: 'grow' }, [searchInput]),
      statusSelect,
      h('button', { type: 'button', className: 'primary', text: '搜索', onclick: submitSearch })
    ]),
    listHost,
    pagerHost
  ]));
  load();
}