import { h, replaceChildren, showError, showLoading, toast } from '../../components/feedback.js';
import { friendlyError } from '../../components/errors.js';
import { priorityLabel, tr } from '../../i18n.js';
import { formatDateTime, isRunningTaskStatus, projectTaskState } from '../../model.js';
import { sanitizeGuideHtml } from './sanitize.js';
import {
  applyTopicFilter,
  collectGuideModel,
  countVisibleTopics,
  focusGuideSection,
  PRIORITIES
} from './navigation.js';
import { bindCitationLinks } from './citations.js';
import { downloadHtml, exportGuidePdf, guideFileName } from './download.js';
import {
  applySelfTestMode,
  decorateGuideTopics,
  loadMasteredSet,
  masteryStats,
  saveMasteredSet
} from './study.js';
import { partialReasonText, stopReasonLabel } from '../task/cancel-flow.js';

let mathJaxLoader = null;
const UNSAFE_LATEX = /\\(href|url|includegraphics|require|html|style|class|cssId)\b/;
const SKIP_MATH_TAGS = new Set(['PRE', 'CODE', 'SCRIPT', 'STYLE', 'NOSCRIPT', 'TEXTAREA']);

function ensureMathJax() {
  if (window.MathJax && typeof window.MathJax.typesetPromise === 'function') {
    const ready = window.MathJax.startup && window.MathJax.startup.promise;
    return ready ? Promise.resolve(ready).then(() => window.MathJax) : Promise.resolve(window.MathJax);
  }
  if (mathJaxLoader) return mathJaxLoader;
  mathJaxLoader = new Promise((resolve, reject) => {
    window.MathJax = {
      tex: {
        inlineMath: [['\\(', '\\)'], ['$', '$']],
        displayMath: [['\\[', '\\]'], ['$$', '$$']]
      },
      svg: { fontCache: 'local' },
      options: {
        enableMenu: false,
        skipHtmlTags: ['script', 'noscript', 'style', 'textarea', 'pre', 'code']
      },
      startup: {
        typeset: false,
        ready() {
          window.MathJax.startup.defaultReady();
          const promise = window.MathJax.startup.promise;
          Promise.resolve(promise)
            .then(() => resolve(window.MathJax))
            .catch(error => {
              mathJaxLoader = null;
              reject(error);
            });
        }
      }
    };
    const script = document.createElement('script');
    script.src = '/vendor/mathjax/tex-svg.js';
    script.async = true;
    script.onerror = () => {
      mathJaxLoader = null;
      reject(new Error('mathjax load failed'));
    };
    document.head.appendChild(script);
  });
  return mathJaxLoader;
}

function getId(node) {
  if (!node) return '';
  if (typeof node.getAttribute === 'function') {
    const attr = node.getAttribute('id');
    if (attr) return String(attr);
  }
  return node.id ? String(node.id) : '';
}

function findById(root, targetId) {
  if (!root || !targetId) return null;
  if (typeof root.getElementById === 'function') {
    const direct = root.getElementById(targetId);
    if (direct) return direct;
  }
  const visit = node => {
    if (!node || node.nodeType !== 1) return null;
    if (getId(node) === targetId) return node;
    for (const child of Array.from(node.children || node.childNodes || [])) {
      const found = visit(child);
      if (found) return found;
    }
    return null;
  };
  for (const child of Array.from(root.children || root.childNodes || [])) {
    const found = visit(child);
    if (found) return found;
  }
  return null;
}

export function collectRenderableMathText(root) {
  if (!root) return '';
  const chunks = [];
  const visit = node => {
    if (!node) return;
    if (node.nodeType === 3) {
      if (node.textContent) chunks.push(String(node.textContent));
      return;
    }
    if (node.nodeType === 1) {
      const tag = String(node.tagName || '').toUpperCase();
      if (SKIP_MATH_TAGS.has(tag) || getId(node) === 'sources') return;
    }
    const children = Array.from(node.childNodes && node.childNodes.length ? node.childNodes : (node.children || []));
    if (!children.length && node.nodeType === 1 && node.textContent) {
      chunks.push(String(node.textContent));
      return;
    }
    children.forEach(visit);
  };
  visit(root);
  return chunks.join('');
}

export function syncMathJaxStyles(shadow, mathJax, doc = globalThis.document) {
  if (!shadow || !doc) return false;
  let styleNode = typeof doc.getElementById === 'function' ? doc.getElementById('MJX-SVG-styles') : null;
  if (!styleNode && mathJax && mathJax.startup && mathJax.startup.output
    && typeof mathJax.startup.output.styleSheet === 'function' && mathJax.startup.document) {
    styleNode = mathJax.startup.output.styleSheet(mathJax.startup.document);
  }
  if (!styleNode) return false;
  const existing = findById(shadow, 'MJX-SVG-styles');
  if (existing && typeof existing.remove === 'function') {
    existing.remove();
  }
  let cloned;
  if (typeof styleNode.cloneNode === 'function') {
    cloned = styleNode.cloneNode(true);
  } else {
    cloned = doc.createElement('style');
    if (typeof cloned.setAttribute === 'function') cloned.setAttribute('id', 'MJX-SVG-styles');
    cloned.id = 'MJX-SVG-styles';
    cloned.textContent = styleNode.textContent || '';
  }
  if (typeof shadow.insertBefore === 'function') {
    shadow.insertBefore(cloned, shadow.firstChild || null);
  } else if (typeof shadow.appendChild === 'function') {
    shadow.appendChild(cloned);
  }
  return true;
}

export function typesetGuide(shadow, deps = {}) {
  if (!shadow) return Promise.resolve(false);
  const target = (typeof shadow.querySelector === 'function' && shadow.querySelector('main')) || shadow;
  const text = collectRenderableMathText(target);
  if (!text.includes('\\(') && !text.includes('\\[') && !text.includes('$')) {
    return Promise.resolve(false);
  }
  if (UNSAFE_LATEX.test(text)) return Promise.resolve(false);
  const loader = typeof deps.ensureMathJax === 'function' ? deps.ensureMathJax : ensureMathJax;
  const doc = deps.document || globalThis.document;
  return Promise.resolve(loader())
    .then(mathJax => {
      if (!mathJax || typeof mathJax.typesetPromise !== 'function') return false;
      return Promise.resolve(mathJax.typesetPromise([target])).then(() => {
        syncMathJaxStyles(shadow, mathJax, doc);
        return true;
      });
    })
    .catch(() => false);
}

function guideStatusBadge(state) {
  switch (state.status) {
    case 'DONE':
      return h('span', { className: 'badge ok', text: tr('已完成', 'Completed') });
    case 'PARTIAL':
      return h('span', { className: 'badge low', text: tr('部分完成', 'Partial') });
    case 'FAILED':
      return h('span', { className: 'badge err', text: tr('生成失败 · 保留已完成章节', 'Failed · Completed Chapters Preserved') });
    case 'RUNNING':
      return h('span', { className: 'badge run', text: tr('仍在生成 · 可读已完成章节', 'Generating · Completed Chapters Readable') });
    case 'PENDING':
      return h('span', { className: 'badge run', text: tr('等待开始', 'Queued') });
    default:
      return h('span', { className: 'badge skip', text: state.label || tr('未知状态', 'Unknown') });
  }
}

function courseNameFromTitle(title) {
  return String(title || '').replace(/\s*·\s*(期末复习指南|Study Guide)\s*$/i, '').trim() || tr('复习指南', 'Study Guide');
}

function buildShadowContent(container, cleanDoc) {
  const shadow = container.attachShadow({ mode: 'open' });
  cleanDoc.querySelectorAll('head style').forEach(style => {
    shadow.appendChild(document.importNode(style, true));
  });
  const main = cleanDoc.querySelector('main');
  if (main) {
    shadow.appendChild(document.importNode(main, true));
  } else {
    shadow.appendChild(h('p', { className: 'muted', text: tr('指南正文为空。', 'Study guide body is empty.') }));
  }
  const notes = cleanDoc.querySelector('#notes');
  if (notes) {
    shadow.appendChild(document.importNode(notes, true));
  }
  return shadow;
}

function tocList(model, shadow) {
  const items = model.toc.map(item => h('li', {}, [
    h('button', {
      type: 'button',
      className: 'link-button',
      text: item.label,
      onclick: () => focusGuideSection(shadow, item.id)
    })
  ]));
  const extra = [];
  if (model.hasSources) {
    extra.push(h('li', {}, [
      h('button', {
        type: 'button',
        className: 'link-button',
        text: tr('出处索引', 'Source Index'),
        onclick: () => focusGuideSection(shadow, 'sources')
      })
    ]));
  }
  extra.push(h('li', {}, [
    h('button', {
      type: 'button',
      className: 'link-button',
      text: tr('资料说明', 'Material Notes'),
      onclick: () => focusGuideSection(shadow, 'notes')
    })
  ]));
  return h('div', {}, [
    h('h2', { text: tr('目录', 'Contents') }),
    h('ol', { className: 'guide-toc-list' }, items),
    h('div', { className: 'guide-toc-extra' }, [h('ol', { className: 'guide-toc-list' }, extra)])
  ]);
}

export async function renderGuide(ctx) {
  const { host, api, route, navigate } = ctx;
  const taskId = route.params.id;
  showLoading(host, tr('正在加载指南…', 'Loading study guide…'));

  let detail;
  let html;
  try {
    detail = await api.get(`/api/tasks/${encodeURIComponent(taskId)}`);
    const task = detail.task || {};
    const state = projectTaskState(task.status);
    const hasSections = Array.isArray(detail.sections) && detail.sections.length > 0;
    if (!state.canOpenGuide && !hasSections) {
      showError(host, { message: tr(`任务当前状态为「${state.label}」，指南尚未生成完成。`, `Task status is "${state.label}". The study guide is not ready yet.`) }, {
        title: tr('指南暂不可用', 'Guide Unavailable'),
        retryLabel: tr('返回任务', 'Back to Task'),
        onRetry: () => navigate('task', { params: { id: taskId } })
      });
      return;
    }
    html = await api.getText(`/api/tasks/${encodeURIComponent(taskId)}/guide`);
  } catch (error) {
    const info = friendlyError(error, { title: tr('指南加载失败', 'Failed to load study guide') });
    showError(host, error, {
      title: info.title,
      hint: info.detail || info.message,
      onRetry: () => renderGuide(ctx)
    });
    return;
  }

  let cleanDoc;
  try {
    cleanDoc = sanitizeGuideHtml(html);
  } catch (error) {
    showError(host, { message: tr('指南内容无法安全解析，已停止展示。', 'Unable to safely parse guide HTML.') }, {
      title: tr('指南解析失败', 'Guide Parse Failed'),
      onRetry: () => renderGuide(ctx)
    });
    return;
  }

  const model = collectGuideModel(cleanDoc);
  const task = detail.task || {};
  const state = projectTaskState(task.status);
  const contentHost = h('div', { className: 'guide-content' });
  const shadow = buildShadowContent(contentHost, cleanDoc);

  const masteredSet = loadMasteredSet(taskId);
  let priority = 'all';
  let unmasteredOnly = false;
  let selfTest = false;

  const matchInfo = h('span', { className: 'muted small', text: '' });
  const masteryInfo = h('span', { className: 'muted small guide-mastery-info', text: '' });
  const searchInput = h('input', {
    type: 'search',
    id: `guide-search-${taskId}`,
    placeholder: tr('搜索知识点、关键词…', 'Search concepts, arguments, keywords…'),
    'aria-label': tr('搜索指南内容', 'Search guide content')
  });

  function updateMasteryInfo() {
    const stats = masteryStats(model.topics.length, masteredSet);
    masteryInfo.textContent = stats.total
      ? tr(`已掌握 ${stats.mastered} / ${stats.total}`, `Mastered ${stats.mastered} / ${stats.total}`)
      : '';
  }

  function applyFilter() {
    applyTopicFilter(shadow, {
      term: searchInput.value,
      priority,
      unmasteredOnly,
      masteredSet
    });
    const visible = countVisibleTopics(model.topics, searchInput.value, priority, unmasteredOnly, masteredSet);
    matchInfo.textContent = model.topics.length
      ? visible === 0
        ? tr('没有匹配的知识点', 'No matching topics')
        : tr(`匹配 ${visible} / ${model.topics.length} 个知识点`, `Showing ${visible} / ${model.topics.length} topics`)
      : '';
  }

  decorateGuideTopics(shadow, {
    masteredSet,
    isSelfTest: () => selfTest,
    onToggle: () => {
      saveMasteredSet(taskId, masteredSet);
      updateMasteryInfo();
      applyFilter();
    }
  });
  updateMasteryInfo();

  searchInput.addEventListener('input', applyFilter);
  const priorityButtons = PRIORITIES.map(label => h('button', {
    type: 'button',
    className: 'small',
    text: priorityLabel(label),
    onclick: event => {
      priority = priority === label ? 'all' : label;
      Array.from(event.currentTarget.parentElement.children).forEach(button => {
        button.classList.toggle('active', button === event.currentTarget && priority !== 'all');
      });
      applyFilter();
    }
  }));

  const unmasteredButton = h('button', {
    type: 'button',
    className: 'small',
    text: tr('只看未掌握', 'Unmastered Only'),
    onclick: () => {
      unmasteredOnly = !unmasteredOnly;
      unmasteredButton.classList.toggle('active', unmasteredOnly);
      unmasteredButton.setAttribute('aria-pressed', unmasteredOnly ? 'true' : 'false');
      applyFilter();
    }
  });

  const selfTestButton = h('button', {
    type: 'button',
    className: 'small',
    text: tr('自测模式', 'Active Recall Mode'),
    onclick: () => {
      selfTest = !selfTest;
      selfTestButton.classList.toggle('active', selfTest);
      selfTestButton.setAttribute('aria-pressed', selfTest ? 'true' : 'false');
      applySelfTestMode(shadow, selfTest);
      toast(selfTest
        ? tr('已开启自测模式，点击知识点或答案查看详情', 'Active Recall enabled — click any topic card or solution to reveal.')
        : tr('已退出自测模式', 'Active Recall disabled'));
    }
  });

  bindCitationLinks(shadow, api);

  const downloadButton = h('button', {
    type: 'button',
    className: 'primary',
    text: tr('下载 HTML', 'Download HTML'),
    onclick: () => {
      const fileName = guideFileName(courseNameFromTitle(model.title), task.id, task.status);
      if (downloadHtml(html, fileName)) toast(tr('已开始下载自包含 HTML', 'Downloading standalone HTML guide'));
    }
  });

  const pdfButton = h('button', {
    type: 'button',
    text: tr('另存为 PDF', 'Export PDF'),
    onclick: () => {
      const pdfTitle = guideFileName(courseNameFromTitle(model.title), task.id, task.status).replace(/\.html$/i, '');
      if (exportGuidePdf(html, pdfTitle)) {
        toast(tr('请在弹出窗口中选择“存储为 PDF”', 'Choose "Save as PDF" in the print dialog'));
      } else {
        toast(tr('当前环境不支持导出 PDF，可下载 HTML 后用浏览器导出', 'PDF export is unavailable here; download the HTML file and print from your browser.'), 'error');
      }
    }
  });

  const children = [
    h('div', { className: 'page-head' }, [
      h('div', {}, [
        h('div', { className: 'row' }, [
          h('a', { className: 'small', href: `#/tasks/${encodeURIComponent(task.id)}`, text: tr('← 返回任务', '← Back to Task') }),
          guideStatusBadge(state)
        ]),
        h('h1', { text: model.title }),
        h('p', { className: 'muted small', text: `${model.request || task.request || ''} ${model.scope ? `· ${model.scope}` : ''}` }),
        h('p', { className: 'muted small', text: tr(`生成于 ${formatDateTime(task.finishedAt || task.createdAt)}`, `Generated ${formatDateTime(task.finishedAt || task.createdAt)}`) })
      ]),
      h('div', { className: 'row' }, [downloadButton, pdfButton])
    ])
  ];

  const completed = Array.isArray(detail.sections) ? detail.sections.length : 0;
  if (state.status === 'RUNNING' || state.status === 'PENDING') {
    children.push(h('div', { className: 'notice notice-info', role: 'status' }, [
      h('strong', { text: tr(`任务仍在生成，当前可读 ${completed} 章`, `Still generating — ${completed} chapter(s) ready to read`) }),
      h('p', {
        className: 'notice-message',
        text: tr(
          '未完成章节会在生成后出现；这里只包含已完成内容。可刷新本页或返回任务页查看进度。',
          'Remaining chapters will appear as they finish. Refresh this page or return to the task view for live progress.'
        )
      }),
      h('button', {
        type: 'button',
        className: 'small',
        text: tr('刷新指南', 'Refresh Guide'),
        onclick: () => renderGuide(ctx)
      })
    ]));
  }

  if (state.status === 'PARTIAL') {
    const reason = stopReasonLabel(task.stopReason);
    children.push(h('div', { className: 'notice notice-warn', role: 'status' }, [
      h('strong', { text: tr(`${partialReasonText(task.stopReason)}，仅包含已生成章节`, `${partialReasonText(task.stopReason)} — showing completed chapters only`) }),
      h('p', {
        className: 'notice-message',
        text: String(task.stopReason || '').toUpperCase() === 'USER_STOPPED'
          ? tr(
            '用户已停止生成，未生成章节不包含在本指南中；已生成内容可正常阅读与下载，已消耗 token 仍计入额度。',
            'Generation was stopped by the user. Completed chapters remain readable and downloadable.'
          )
          : reason
            ? tr(
              `任务因${reason}提前结束；未生成章节不包含在本指南中，已生成内容仍可阅读与下载。`,
              `Task stopped early (${reason}). Completed chapters remain readable and downloadable.`
            )
            : tr('未生成章节不包含在本指南中；已生成内容可正常阅读与下载。', 'Completed chapters remain readable and downloadable.')
      }),
      task.error ? h('p', { className: 'small', text: tr(`原因：${task.error}`, `Details: ${task.error}`) }) : null
    ]));
  }

  if (state.status === 'FAILED') {
    children.push(h('div', { className: 'notice notice-warn', role: 'status' }, [
      h('strong', { text: tr('任务中途失败，仅包含已完成章节', 'Task interrupted — showing completed chapters only') }),
      h('p', {
        className: 'notice-message',
        text: tr(
          `${task.error || '未完成章节不包含在本指南中'}；已完成内容仍可阅读与下载。`,
          `${task.error || 'Unfinished chapters are omitted'}; completed chapters remain readable and downloadable.`
        )
      })
    ]));
  }

  children.push(h('div', { className: 'guide-toolbar card' }, [
    h('div', { className: 'row' }, [
      h('div', { className: 'grow' }, [searchInput]),
      h('div', { className: 'filters', role: 'group', 'aria-label': tr('优先级筛选', 'Filter by priority') }, [
        h('button', {
          type: 'button',
          className: 'small active',
          text: tr('全部', 'All'),
          onclick: event => {
            priority = 'all';
            Array.from(event.currentTarget.parentElement.children).forEach(button => button.classList.remove('active'));
            event.currentTarget.classList.add('active');
            applyFilter();
          }
        }),
        ...priorityButtons
      ]),
      h('div', { className: 'filters study-filters', role: 'group', 'aria-label': tr('复习工具', 'Study tools') }, [
        unmasteredButton,
        selfTestButton
      ]),
      masteryInfo,
      matchInfo
    ])
  ]));

  children.push(h('div', { className: 'guide-shell' }, [
    h('aside', { className: 'card guide-toc' }, [tocList(model, shadow)]),
    h('section', { className: 'card guide-main' }, [contentHost])
  ]));

  replaceChildren(host, children);
  applyFilter();
  typesetGuide(shadow);
}