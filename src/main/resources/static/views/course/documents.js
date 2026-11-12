import { h, replaceChildren } from '../../components/feedback.js';
import { DOCUMENT_STATUS, formatNumber } from '../../model.js';

const STATUS_ORDER = ['OK', 'LOW_TEXT', 'SKIPPED', 'ERROR', 'PROCESSING'];

function statusBadge(status) {
  const key = STATUS_ORDER.includes(status) ? status : 'SKIPPED';
  const className = key === 'OK' ? 'ok' : key === 'LOW_TEXT' ? 'low' : key === 'ERROR' ? 'err' : key === 'PROCESSING' ? 'run' : 'skip';
  return h('span', { className: `badge ${className}`, text: DOCUMENT_STATUS[key] || key });
}

export function documentSections(documents) {
  const list = Array.isArray(documents) ? documents : [];
  const groups = {};
  STATUS_ORDER.forEach(status => { groups[status] = []; });
  list.forEach(document => {
    const status = STATUS_ORDER.includes(document.status) ? document.status : 'SKIPPED';
    groups[status].push(document);
  });
  return groups;
}

export function documentRow(document) {
  const meta = [
    document.ext ? String(document.ext).toUpperCase() : '',
    document.pages ? `${formatNumber(document.pages)} 页` : '',
    document.cleanChars ? `${formatNumber(document.cleanChars)} 字符` : ''
  ].filter(Boolean).join(' · ');
  const children = [
    h('div', { className: 'grow' }, [
      h('div', { className: 'path', text: document.relPath || '未知文件' }),
      h('div', { className: 'muted small', text: meta })
    ]),
    statusBadge(document.status)
  ];
  if (document.status === 'LOW_TEXT') {
    children.push(h('span', { className: 'badge low', text: `${formatNumber(document.lowTextPages)} 页低文本` }));
  }
  if (document.skipReason) {
    children.push(h('span', { className: 'muted small', text: document.skipReason }));
  }
  return h('div', { className: 'doc-item' }, children);
}

export function renderDocuments(container, documents, options = {}) {
  const list = Array.isArray(documents) ? documents : [];
  if (!list.length) {
    replaceChildren(container, h('p', {
      className: 'muted small',
      text: options.emptyText || '尚未导入资料。上传 zip 后，这里会列出成功、跳过与失败的文件及原因。'
    }));
    return;
  }
  replaceChildren(container, h('div', { className: 'doc-list' }, list.map(documentRow)));
}

export function renderDocumentsWithFilters(container, documents) {
  const list = Array.isArray(documents) ? documents : [];
  const groups = documentSections(list);
  const warnCount = groups.LOW_TEXT.length + groups.SKIPPED.length + groups.ERROR.length;
  const listHost = h('div', { className: 'doc-list-host' });
  const filters = h('div', { className: 'filters', role: 'group', 'aria-label': '资料状态筛选' });
  let active = 'ALL';

  const options = [
    { key: 'ALL', label: `全部 ${list.length}` },
    { key: 'OK', label: `已解析 ${groups.OK.length}` },
    { key: 'LOW_TEXT', label: `低文本 ${groups.LOW_TEXT.length}` },
    { key: 'SKIPPED', label: `已跳过 ${groups.SKIPPED.length}` },
    { key: 'ERROR', label: `失败 ${groups.ERROR.length}` }
  ];

  function draw() {
    const filtered = active === 'ALL' ? list : list.filter(document => document.status === active);
    renderDocuments(listHost, filtered, { emptyText: '该分类下没有文件。' });
    Array.from(filters.children).forEach(button => {
      button.classList.toggle('active', button.dataset.status === active);
      button.setAttribute('aria-pressed', button.dataset.status === active ? 'true' : 'false');
    });
  }

  options.forEach(option => {
    const button = h('button', {
      type: 'button',
      className: 'small',
      'data-status': option.key,
      text: option.label,
      onclick: () => {
        active = option.key;
        draw();
      }
    });
    filters.appendChild(button);
  });

  replaceChildren(container, [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: '资料清单' }),
      h('span', {
        className: 'muted small',
        text: `共 ${formatNumber(list.length)} 份 · 可用 ${formatNumber(groups.OK.length)} · 需注意 ${formatNumber(warnCount)}`
      })
    ]),
    filters,
    listHost
  ]);
  draw();
}