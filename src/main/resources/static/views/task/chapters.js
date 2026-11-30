import { h, replaceChildren } from '../../components/feedback.js';
import { chapterProgress, formatNumber, projectChapters } from '../../model.js';

function stateBadge(chapter) {
  const className = chapter.state === 'DONE' ? 'ok' : chapter.state === 'RUNNING' ? 'run' : 'skip';
  return h('span', { className: `badge ${className}`, text: chapter.label });
}

const MEMORY_FIELDS = [
  { key: 'concepts', label: '核心概念', kind: 'tags' },
  { key: 'formulas', label: '关键公式与要点', kind: 'list' },
  { key: 'traps', label: '易错点与提示', kind: 'list' },
  { key: 'carryForward', label: '跨章衔接', kind: 'list' },
  { key: 'gaps', label: '待补缺口', kind: 'list' },
  { key: 'usedSlots', label: '已引用出处槽位', kind: 'tags', unique: true }
];

function cleanItems(rawList, unique = false) {
  if (!Array.isArray(rawList)) return [];
  const list = rawList
    .map(item => String(item ?? '').trim())
    .filter(Boolean);
  return unique ? Array.from(new Set(list)) : list;
}

export function parseSectionMemory(raw) {
  const text = String(raw ?? '').trim();
  if (!text || !text.startsWith('{')) return null;
  let parsed;
  try {
    parsed = JSON.parse(text);
  } catch (error) {
    return null;
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return null;
  const hasKnownKey = MEMORY_FIELDS.some(field => Object.prototype.hasOwnProperty.call(parsed, field.key));
  if (!hasKnownKey) return null;

  const groups = MEMORY_FIELDS.map(field => ({
    key: field.key,
    label: field.label,
    kind: field.kind,
    items: cleanItems(parsed[field.key], field.unique)
  })).filter(group => group.items.length > 0);

  return {
    chapter: String(parsed.chapter ?? '').trim(),
    groups
  };
}

function renderMemoryContent(raw) {
  const structured = parseSectionMemory(raw);
  if (!structured || !structured.groups.length) {
    return h('p', { className: 'small memory-text', text: raw });
  }
  return h('div', { className: 'memory-structured' }, structured.groups.map(group => h('div', { className: 'memory-group' }, [
    h('div', { className: 'memory-group-title', text: group.label }),
    group.kind === 'tags'
      ? h('div', { className: 'memory-tags' }, group.items.map(item => h('span', { className: 'memory-tag', text: item })))
      : h('ul', { className: 'memory-list' }, group.items.map(item => h('li', { text: item })))
  ])));
}

export function chapterRow(chapter, openMemories = null) {
  const children = [
    h('div', { className: 'grow' }, [
      h('div', { className: 'chapter-title', text: `${chapter.idx + 1}. ${chapter.title}` }),
      h('div', {
        className: 'muted small',
        text: chapter.state === 'DONE'
          ? `输入 ${formatNumber(chapter.inputTokens)} tokens · 输出 ${formatNumber(chapter.outputTokens)} tokens`
          : '尚未产生用量'
      })
    ]),
    stateBadge(chapter)
  ];
  if (chapter.memory) {
    const key = String(chapter.idx);
    const isOpen = openMemories instanceof Set && openMemories.has(key);
    const details = h('details', {
      className: 'chapter-memory',
      'data-memory-key': key,
      open: isOpen ? '' : null
    }, [
      h('summary', { className: 'small', text: '跨章摘要（section_memory，非课件原文）' }),
      renderMemoryContent(chapter.memory)
    ]);
    details.open = isOpen;
    details.addEventListener('toggle', () => {
      if (!(openMemories instanceof Set)) return;
      const expanded = details.open || details.hasAttribute('open');
      if (expanded) openMemories.add(key);
      else openMemories.delete(key);
    });
    children.push(details);
  } else if (chapter.state === 'DONE') {
    children.push(h('span', { className: 'muted small', text: '尚未产生跨章摘要' }));
  }
  return h('div', { className: 'chapter-item', 'data-chapter': chapter.title }, children);
}

function renderGlobalSkeleton(skeleton, openPanels = null) {
  const lines = String(skeleton ?? '')
    .split('\n')
    .map(line => line.trim())
    .filter(Boolean);
  if (!lines.length) return null;
  const key = 'global-skeleton';
  const isOpen = openPanels instanceof Set && openPanels.has(key);
  const details = h('details', {
    className: 'chapter-memory',
    'data-panel-key': key,
    open: isOpen ? '' : null
  }, [
    h('summary', { className: 'small', text: '全课知识骨架（预置跨章上下文，供并行各章衔接）' }),
    h('ul', { className: 'memory-list' }, lines.map(line => h('li', { text: line.replace(/^[-•]\s*/, '') })))
  ]);
  details.open = isOpen;
  details.addEventListener('toggle', () => {
    if (!(openPanels instanceof Set)) return;
    const expanded = Boolean(details.open || details.hasAttribute('open'));
    if (expanded) openPanels.add(key);
    else openPanels.delete(key);
  });
  return details;
}

export function renderChapters(
  container,
  plan,
  sections,
  taskStatus,
  stopReason = '',
  openMemories = null,
  runningIndices = null,
  openPanels = null
) {
  const chapters = projectChapters(plan, sections, taskStatus, stopReason, runningIndices);
  const progress = chapterProgress(chapters);
  const runningCount = chapters.filter(c => c.state === 'RUNNING').length;
  const countLabel = progress.total
    ? `${progress.done} / ${progress.total} 章${runningCount > 1 ? ` · ${runningCount} 章并行生成中` : ''}`
    : '';
  const children = [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: '按章生成进度' }),
      h('span', { className: 'muted small', text: countLabel })
    ])
  ];
  if (!chapters.length) {
    children.push(h('p', { className: 'muted small', text: '任务计划尚未生成，章节会在开始生成后出现。' }));
    replaceChildren(container, children);
    return;
  }
  children.push(h('div', {
    className: 'progress',
    role: 'progressbar',
    'aria-valuemin': '0',
    'aria-valuemax': '100',
    'aria-valuenow': String(Math.round(progress.ratio * 100))
  }, [h('span', { style: `width:${Math.round(progress.ratio * 100)}%` })]));
  const skeletonCard = renderGlobalSkeleton(plan && plan.globalSkeleton, openPanels);
  if (skeletonCard) {
    children.push(skeletonCard);
  }
  children.push(h('div', { className: 'chapter-list' }, chapters.map(chapter => chapterRow(chapter, openMemories))));
  replaceChildren(container, children);
}
