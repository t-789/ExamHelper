import { h, replaceChildren, toast } from '../../components/feedback.js';
import { docStatusLabel, tr } from '../../i18n.js';
import { formatNumber } from '../../model.js';

const STATUS_ORDER = ['OK', 'LOW_TEXT', 'SKIPPED', 'ERROR', 'PROCESSING'];
export const AUTO_COLLAPSE_THRESHOLD = 5;

function roleLabel(role) {
  const key = String(role || 'LECTURE').toUpperCase();
  if (key === 'EXAM') return tr('真题试卷', 'Past Exam');
  if (key === 'HOMEWORK') return tr('练习作业', 'Homework');
  if (key === 'OTHER') return tr('其他', 'Other');
  return tr('教学资料', 'Lecture / Reading');
}

function roleBadge(role) {
  const key = String(role || 'LECTURE').toUpperCase();
  return h('span', {
    className: `badge role-${key.toLowerCase()}`,
    text: roleLabel(key)
  });
}

function statusBadge(status) {
  const key = STATUS_ORDER.includes(status) ? status : 'SKIPPED';
  const className = key === 'OK' ? 'ok' : key === 'LOW_TEXT' ? 'low' : key === 'ERROR' ? 'err' : key === 'PROCESSING' ? 'run' : 'skip';
  return h('span', { className: `badge ${className}`, text: docStatusLabel(key) || key });
}

/** 仅 ERROR 且后端确认来源存在、无活动重试时提供重试入口。 */
export function isRetryAvailable(document) {
  if (!document) return false;
  const status = String(document.status || '').toUpperCase();
  const retryStatus = String(document.retryStatus || '').toUpperCase();
  return status === 'ERROR' && document.retryable === true && retryStatus !== 'RETRYING';
}

export function isRetryInProgress(document) {
  return Boolean(document && String(document.retryStatus || '').toUpperCase() === 'RETRYING');
}

export function retryButtonLabel(retrying) {
  return retrying ? tr('重试中…', 'Retrying…') : tr('重试', 'Retry');
}

export function retryCompletionText(document) {
  const status = String(document && document.retryStatus || '').toUpperCase();
  if (status === 'OK') return tr('重试成功，资料已恢复', 'Retry succeeded; file parsed.');
  if (status === 'LOW_TEXT') return tr('重试完成，但文本不足；目前暂不支持 OCR', 'Retry completed with low extractable text (OCR not yet supported).');
  if (status === 'ERROR') return tr('重试仍未成功，请查看失败原因', 'Retry failed; check the error message.');
  return tr('重试完成', 'Retry complete');
}

export function applyDocumentUpdate(documents, fresh) {
  const list = Array.isArray(documents) ? documents : [];
  if (!fresh || !fresh.id) return list;
  let replaced = false;
  const next = list.map(document => {
    if (document && document.id === fresh.id) {
      replaced = true;
      return fresh;
    }
    return document;
  });
  return replaced ? next : [...next, fresh];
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

export function documentRow(document, options = {}) {
  const meta = [
    document.ext ? String(document.ext).toUpperCase() : '',
    document.pages ? tr(`${formatNumber(document.pages)} 页`, `${formatNumber(document.pages)} pages`) : '',
    document.cleanChars ? tr(`${formatNumber(document.cleanChars)} 字符`, `${formatNumber(document.cleanChars)} chars`) : ''
  ].filter(Boolean).join(' · ');
  const children = [
    h('div', { className: 'grow' }, [
      h('div', { className: 'path', text: document.relPath || tr('未知文件', 'Unknown File') }),
      h('div', { className: 'muted small', text: meta })
    ]),
    roleBadge(document.role),
    statusBadge(document.status)
  ];
  if (document.status === 'LOW_TEXT') {
    children.push(h('span', { className: 'badge low', text: tr(`${formatNumber(document.lowTextPages)} 页低文本`, `${formatNumber(document.lowTextPages)} low-text pages`) }));
  }
  if (document.skipReason) {
    const prefix = document.status === 'ERROR' ? tr('失败原因：', 'Error: ') : '';
    const ocrNote = document.status === 'LOW_TEXT' && !document.skipReason.includes('暂不支持')
      ? tr('；目前暂不支持 OCR', '; OCR is not currently supported') : '';
    children.push(h('span', { className: 'muted small', text: `${prefix}${document.skipReason}${ocrNote}` }));
  }
  if (document.lastRetryError && document.lastRetryError !== document.skipReason) {
    children.push(h('span', { className: 'muted small', text: tr(`最近重试：${document.lastRetryError}`, `Last retry: ${document.lastRetryError}`) }));
  }
  if (isRetryInProgress(document)) {
    children.push(h('span', { className: 'badge run', text: tr('重试中', 'Retrying') }));
  }
  if (isRetryAvailable(document)) {
    const retrying = Boolean(options.retrying);
    children.push(h('button', {
      type: 'button',
      className: 'small',
      text: retryButtonLabel(retrying),
      disabled: retrying,
      onclick: event => {
        event.stopPropagation();
        if (typeof options.onRetry === 'function') options.onRetry(document);
      }
    }));
  } else if (document.status === 'ERROR' && document.retryHint) {
    children.push(h('span', { className: 'muted small', text: document.retryHint }));
  }
  return h('div', { className: 'doc-item', 'data-doc-id': document.id || '' }, children);
}

export function renderDocuments(container, documents, options = {}) {
  const list = Array.isArray(documents) ? documents : [];
  if (!list.length) {
    replaceChildren(container, h('p', {
      className: 'muted small',
      text: options.emptyText || tr(
        '尚未导入资料。上传 zip 后，这里会列出成功、跳过与失败的文件及原因。',
        'No materials imported yet. Upload a .zip archive to inspect parsed, skipped, and low-text files.'
      )
    }));
    return;
  }
  replaceChildren(container, h('div', { className: 'doc-list' }, list.map(document => {
    const rowOptions = options.rowOptions || {};
    const retrying = typeof rowOptions.isRetrying === 'function'
      ? rowOptions.isRetrying(document)
      : rowOptions.retrying;
    return documentRow(document, { ...rowOptions, retrying });
  })));
}

/**
 * 重试期间只以 1000ms 查询目标文档，不轮询全量 documents 清单。
 * 结束条件由 retryStatus 决定：不再是 RETRYING 即停止。
 */
export function pollRetriedDocument(options = {}) {
  const { polling, api, courseId, docId, onUpdate, onDone } = options;
  return polling.start(`doc-retry:${docId}`, async () => {
    let fresh;
    try {
      fresh = await api.getDocument(courseId, docId);
    } catch (error) {
      const status = Number(error && error.status || 0);
      if (status === 404 || status === 410) {
        if (typeof onDone === 'function') onDone(null, error);
        return false;
      }
      throw error;
    }
    if (typeof onUpdate === 'function') onUpdate(fresh);
    if (isRetryInProgress(fresh)) return undefined;
    if (typeof onDone === 'function') onDone(fresh);
    return false;
  });
}

function idempotencyKey(documentId) {
  const cryptoImpl = globalThis.crypto;
  if (cryptoImpl && typeof cryptoImpl.randomUUID === 'function') return cryptoImpl.randomUUID();
  return `retry-${String(documentId || 'doc')}-${Date.now()}-${Math.random().toString(16).slice(2)}`;
}

export function renderDocumentsWithFilters(container, documents, options = {}) {
  let list = Array.isArray(documents) ? documents : [];
  const retrying = new Set();
  const groups = () => documentSections(list);
  const warnCount = () => {
    const current = groups();
    return current.LOW_TEXT.length + current.SKIPPED.length + current.ERROR.length;
  };
  const listHost = h('div', { className: 'doc-list-host' });
  const filters = h('div', { className: 'filters', role: 'group', 'aria-label': tr('资料状态筛选', 'Filter files by status') });
  const summary = h('span', { className: 'muted small' });
  let expanded = options.defaultExpanded !== undefined
    ? Boolean(options.defaultExpanded)
    : list.length <= AUTO_COLLAPSE_THRESHOLD;
  const toggleButton = h('button', {
    type: 'button',
    className: 'small',
    onclick: () => {
      expanded = !expanded;
      draw();
    }
  });
  let active = 'ALL';

  function drawSummary() {
    const current = groups();
    summary.textContent = tr(
      `共 ${formatNumber(list.length)} 份 · 可用 ${formatNumber(current.OK.length)} · 需注意 ${formatNumber(warnCount())}`,
      `${formatNumber(list.length)} total · ${formatNumber(current.OK.length)} usable · ${formatNumber(warnCount())} need attention`
    );
  }

  const filterOptions = [
    { key: 'ALL', label: tr('全部', 'All') },
    { key: 'OK', label: tr('已解析', 'Parsed') },
    { key: 'LOW_TEXT', label: tr('低文本', 'Low Text') },
    { key: 'SKIPPED', label: tr('已跳过', 'Skipped') },
    { key: 'ERROR', label: tr('失败', 'Failed') }
  ];

  function draw() {
    const current = groups();
    const hasDocs = list.length > 0;
    toggleButton.hidden = !hasDocs;
    if (hasDocs) {
      toggleButton.textContent = expanded
        ? tr('收起清单', 'Collapse')
        : tr(`展开清单（${formatNumber(list.length)}）`, `Expand (${formatNumber(list.length)})`);
      toggleButton.setAttribute('aria-expanded', expanded ? 'true' : 'false');
    }
    if (!expanded && hasDocs) {
      listHost.hidden = true;
      replaceChildren(listHost, []);
    } else {
      listHost.hidden = false;
      const filtered = active === 'ALL' ? list : list.filter(document => document.status === active);
      renderDocuments(listHost, filtered, {
        emptyText: tr('该分类下没有文件。', 'No files in this category.'),
        rowOptions: {
          onRetry: retryDocument,
          isRetrying: document => retrying.has(document.id),
          retrying: undefined
        }
      });
    }
    Array.from(filters.children).forEach(button => {
      const count = button.dataset.status === 'ALL' ? list.length : (current[button.dataset.status] || []).length;
      button.textContent = `${filterOptions.find(item => item.key === button.dataset.status).label} ${count}`;
      button.classList.toggle('active', button.dataset.status === active);
      button.setAttribute('aria-pressed', button.dataset.status === active ? 'true' : 'false');
    });
    drawSummary();
  }

  function updateDocument(fresh) {
    if (!fresh) return;
    list = applyDocumentUpdate(list, fresh);
    if (isRetryInProgress(fresh)) retrying.add(fresh.id);
    else retrying.delete(fresh.id);
    draw();
  }

  async function retryDocument(document) {
    if (!isRetryAvailable(document) || !options.api) return;
    const docId = document.id;
    if (retrying.has(docId)) return;
    retrying.add(docId);
    draw();
    let response;
    try {
      response = await options.api.retryDocument(
        document.courseId,
        docId,
        idempotencyKey(docId)
      );
    } catch (error) {
      retrying.delete(docId);
      toast((error && error.message) || '重试请求失败，请稍后再试');
      await refreshDocument(document.courseId, docId);
      draw();
      return;
    }
    if (response && response.document) updateDocument(response.document);
    const started = response && isRetryInProgress(response.document);
    if (!started) {
      retrying.delete(docId);
      toast(retryCompletionText(response && response.document));
      draw();
      return;
    }
    if (options.polling) {
      pollRetriedDocument({
        polling: options.polling,
        api: options.api,
        courseId: document.courseId,
        docId,
        onUpdate: updateDocument,
        onDone: fresh => {
          retrying.delete(docId);
          if (fresh) {
            updateDocument(fresh);
            toast(retryCompletionText(fresh));
          } else {
            draw();
            toast('目标资料已不可访问，已停止重试查询');
          }
        }
      });
    }
  }

  async function refreshDocument(courseId, docId) {
    if (!options.api || typeof options.api.getDocument !== 'function') return;
    try {
      const fresh = await options.api.getDocument(courseId, docId);
      updateDocument(fresh);
    } catch (error) {
      // 读取失败不伪造新状态，保留原列表。
    }
  }

  filterOptions.forEach(option => {
    const button = h('button', {
      type: 'button',
      className: 'small',
      'data-status': option.key,
      text: option.label,
      onclick: () => {
        active = option.key;
        expanded = true;
        draw();
      }
    });
    filters.appendChild(button);
  });

  replaceChildren(container, [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: tr('资料清单', 'Course Files') }),
      h('div', { className: 'row doc-head-actions' }, [summary, toggleButton])
    ]),
    filters,
    listHost
  ]);
  draw();
}
