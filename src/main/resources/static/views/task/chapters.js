import { h, replaceChildren } from '../../components/feedback.js';
import { chapterProgress, formatNumber, projectChapters } from '../../model.js';

function stateBadge(chapter) {
  const className = chapter.state === 'DONE' ? 'ok' : chapter.state === 'RUNNING' ? 'run' : 'skip';
  return h('span', { className: `badge ${className}`, text: chapter.label });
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
      h('p', { className: 'small memory-text', text: chapter.memory })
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

export function renderChapters(container, plan, sections, taskStatus, stopReason = '', openMemories = null) {
  const chapters = projectChapters(plan, sections, taskStatus, stopReason);
  const progress = chapterProgress(chapters);
  const children = [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: '按章生成进度' }),
      h('span', { className: 'muted small', text: progress.total ? `${progress.done} / ${progress.total} 章` : '' })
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
  children.push(h('div', { className: 'chapter-list' }, chapters.map(chapter => chapterRow(chapter, openMemories))));
  replaceChildren(container, children);
}
