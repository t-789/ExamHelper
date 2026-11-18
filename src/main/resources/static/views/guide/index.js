import { h, replaceChildren, showError, showLoading, toast } from '../../components/feedback.js';
import { friendlyError } from '../../components/errors.js';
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
import { downloadHtml, guideFileName } from './download.js';
import { partialReasonText, stopReasonLabel } from '../task/cancel-flow.js';

let mathJaxLoader = null;
const UNSAFE_LATEX = /\\(href|url|includegraphics|require|html|style|class|cssId)\b/;

function ensureMathJax() {
  if (window.MathJax && typeof window.MathJax.typesetPromise === 'function') {
    return Promise.resolve(window.MathJax);
  }
  if (mathJaxLoader) return mathJaxLoader;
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
    startup: { typeset: false }
  };
  mathJaxLoader = new Promise((resolve, reject) => {
    const script = document.createElement('script');
    script.src = '/vendor/mathjax/tex-svg.js';
    script.async = true;
    script.onload = () => resolve(window.MathJax);
    script.onerror = () => reject(new Error('mathjax load failed'));
    document.head.appendChild(script);
  });
  return mathJaxLoader;
}

function typesetGuide(shadow) {
  const text = shadow && shadow.textContent ? shadow.textContent : '';
  if (!text.includes('\\(') && !text.includes('\\[') && !text.includes('$')) return;
  if (UNSAFE_LATEX.test(text)) return;
  ensureMathJax()
    .then(mathJax => mathJax.typesetPromise([shadow]))
    .catch(() => {});
}

function guideStatusBadge(state) {
  switch (state.status) {
    case 'DONE':
      return h('span', { className: 'badge ok', text: '已完成' });
    case 'PARTIAL':
      return h('span', { className: 'badge low', text: '部分完成' });
    case 'FAILED':
      return h('span', { className: 'badge err', text: '生成失败 · 保留已完成章节' });
    case 'RUNNING':
      return h('span', { className: 'badge run', text: '仍在生成 · 可读已完成章节' });
    case 'PENDING':
      return h('span', { className: 'badge run', text: '等待开始' });
    default:
      return h('span', { className: 'badge skip', text: state.label || '未知状态' });
  }
}

function courseNameFromTitle(title) {
  return String(title || '').replace(/\s*·\s*期末复习指南\s*$/, '').trim() || '复习指南';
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
    shadow.appendChild(h('p', { className: 'muted', text: '指南正文为空。' }));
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
        text: '出处索引',
        onclick: () => focusGuideSection(shadow, 'sources')
      })
    ]));
  }
  extra.push(h('li', {}, [
    h('button', {
      type: 'button',
      className: 'link-button',
      text: '资料说明',
      onclick: () => focusGuideSection(shadow, 'notes')
    })
  ]));
  return h('div', {}, [
    h('h2', { text: '目录' }),
    h('ol', { className: 'guide-toc-list' }, items),
    h('div', { className: 'guide-toc-extra' }, [h('ol', { className: 'guide-toc-list' }, extra)])
  ]);
}

export async function renderGuide(ctx) {
  const { host, api, route, navigate } = ctx;
  const taskId = route.params.id;
  showLoading(host, '正在加载指南…');

  let detail;
  let html;
  try {
    detail = await api.get(`/api/tasks/${encodeURIComponent(taskId)}`);
    const task = detail.task || {};
    const state = projectTaskState(task.status);
    const hasSections = Array.isArray(detail.sections) && detail.sections.length > 0;
    if (!state.canOpenGuide && !hasSections) {
      showError(host, { message: `任务当前状态为「${state.label}」，指南尚未生成完成。` }, {
        title: '指南暂不可用',
        retryLabel: '返回任务',
        onRetry: () => navigate('task', { params: { id: taskId } })
      });
      return;
    }
    html = await api.getText(`/api/tasks/${encodeURIComponent(taskId)}/guide`);
  } catch (error) {
    const info = friendlyError(error, { title: '指南加载失败' });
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
    showError(host, { message: '指南内容无法安全解析，已停止展示。' }, {
      title: '指南解析失败',
      onRetry: () => renderGuide(ctx)
    });
    return;
  }

  const model = collectGuideModel(cleanDoc);
  const task = detail.task || {};
  const state = projectTaskState(task.status);
  const contentHost = h('div', { className: 'guide-content' });
  const shadow = buildShadowContent(contentHost, cleanDoc);
  typesetGuide(shadow);

  const matchInfo = h('span', { className: 'muted small', text: '' });
  const searchInput = h('input', {
    type: 'search',
    id: `guide-search-${taskId}`,
    placeholder: '搜索知识点、关键词…',
    'aria-label': '搜索指南内容'
  });
  let priority = 'all';

  function applyFilter() {
    applyTopicFilter(shadow, { term: searchInput.value, priority });
    const visible = countVisibleTopics(model.topics, searchInput.value, priority);
    matchInfo.textContent = model.topics.length
      ? visible === 0 ? '没有匹配的知识点' : `匹配 ${visible} / ${model.topics.length} 个知识点`
      : '';
  }

  searchInput.addEventListener('input', applyFilter);
  const priorityButtons = PRIORITIES.map(label => h('button', {
    type: 'button',
    className: 'small',
    text: label,
    onclick: event => {
      priority = priority === label ? 'all' : label;
      Array.from(event.currentTarget.parentElement.children).forEach(button => {
        button.classList.toggle('active', button === event.currentTarget && priority !== 'all');
      });
      applyFilter();
    }
  }));

  bindCitationLinks(shadow, api);

  const downloadButton = h('button', {
    type: 'button',
    className: 'primary',
    text: '下载 HTML',
    onclick: () => {
      const fileName = guideFileName(courseNameFromTitle(model.title), task.id, task.status);
      if (downloadHtml(html, fileName)) toast('已开始下载自包含 HTML');
    }
  });

  const children = [
    h('div', { className: 'page-head' }, [
      h('div', {}, [
        h('div', { className: 'row' }, [
          h('a', { className: 'small', href: `#/tasks/${encodeURIComponent(task.id)}`, text: '← 返回任务' }),
          guideStatusBadge(state)
        ]),
        h('h1', { text: model.title }),
        h('p', { className: 'muted small', text: `${model.request || task.request || ''} ${model.scope ? `· ${model.scope}` : ''}` }),
        h('p', { className: 'muted small', text: `生成于 ${formatDateTime(task.finishedAt || task.createdAt)}` })
      ]),
      h('div', { className: 'row' }, [downloadButton])
    ])
  ];

  const completed = Array.isArray(detail.sections) ? detail.sections.length : 0;
  if (state.status === 'RUNNING' || state.status === 'PENDING') {
    children.push(h('div', { className: 'notice notice-info', role: 'status' }, [
      h('strong', { text: `任务仍在生成，当前可读 ${completed} 章` }),
      h('p', {
        className: 'notice-message',
        text: '未完成章节会在生成后出现；这里只包含已完成内容。可刷新本页或返回任务页查看进度。'
      }),
      h('button', {
        type: 'button',
        className: 'small',
        text: '刷新指南',
        onclick: () => renderGuide(ctx)
      })
    ]));
  }

  if (state.status === 'PARTIAL') {
    const reason = stopReasonLabel(task.stopReason);
    children.push(h('div', { className: 'notice notice-warn', role: 'status' }, [
      h('strong', { text: `${partialReasonText(task.stopReason)}，仅包含已生成章节` }),
      h('p', {
        className: 'notice-message',
        text: reason === '用户停止'
          ? '用户已停止生成，未生成章节不包含在本指南中；已生成内容可正常阅读与下载，已消耗 token 仍计入额度。'
          : reason
            ? `任务因${reason}提前结束；未生成章节不包含在本指南中，已生成内容仍可阅读与下载。`
            : '未生成章节不包含在本指南中；已生成内容可正常阅读与下载。'
      }),
      task.error ? h('p', { className: 'small', text: `原因：${task.error}` }) : null
    ]));
  }

  if (state.status === 'FAILED') {
    children.push(h('div', { className: 'notice notice-warn', role: 'status' }, [
      h('strong', { text: '任务中途失败，仅包含已完成章节' }),
      h('p', {
        className: 'notice-message',
        text: (task.error || '未完成章节不包含在本指南中') + '；已完成内容仍可阅读与下载。'
      })
    ]));
  }

  children.push(h('div', { className: 'guide-toolbar card' }, [
    h('div', { className: 'row' }, [
      h('div', { className: 'grow' }, [searchInput]),
      h('div', { className: 'filters', role: 'group', 'aria-label': '优先级筛选' }, [
        h('button', {
          type: 'button',
          className: 'small active',
          text: '全部',
          onclick: event => {
            priority = 'all';
            Array.from(event.currentTarget.parentElement.children).forEach(button => button.classList.remove('active'));
            event.currentTarget.classList.add('active');
            applyFilter();
          }
        }),
        ...priorityButtons
      ]),
      matchInfo
    ])
  ]));

  children.push(h('div', { className: 'guide-shell' }, [
    h('aside', { className: 'card guide-toc' }, [tocList(model, shadow)]),
    h('section', { className: 'card guide-main' }, [contentHost])
  ]));

  replaceChildren(host, children);
  applyFilter();
}