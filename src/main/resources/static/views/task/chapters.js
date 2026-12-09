import { h, replaceChildren } from '../../components/feedback.js';
import { hasMathDelimiters, typesetMathElements } from '../../components/mathjax.js';
import { tr } from '../../i18n.js';
import { chapterProgress, formatNumber, projectChapters } from '../../model.js';

const HTML_ENTITY_RE = /&(lt|gt|quot|#39|apos|nbsp|amp);/g;
const HTML_ENTITIES = {
  lt: '<',
  gt: '>',
  quot: '"',
  '#39': "'",
  apos: "'",
  nbsp: ' ',
  amp: '&'
};
const BARE_LATEX_CMD = /\\(?:sum|int|iint|iiint|oint|prod|lim|frac|dfrac|tfrac|sqrt|le|leq|ge|geq|neq|ne|approx|equiv|sim|simeq|cong|propto|infty|cdot|times|pm|mp|div|partial|nabla|forall|exists|in|notin|subset|subseteq|supset|cup|cap|varnothing|emptyset|to|rightarrow|leftarrow|Rightarrow|Leftarrow|leftrightarrow|Leftrightarrow|bar|overline|hat|widehat|tilde|vec|mathbf|mathrm|mathcal|mathbb|text|quad|qquad|left|right|binom|ldots|cdots|dots|alpha|beta|gamma|delta|epsilon|varepsilon|zeta|eta|theta|vartheta|iota|kappa|lambda|mu|nu|xi|pi|rho|sigma|tau|upsilon|phi|varphi|chi|psi|omega|Gamma|Delta|Theta|Lambda|Xi|Pi|Sigma|Phi|Psi|Omega|sin|cos|tan|cot|sec|csc|ln|log|exp|max|min|sup|inf|Pr|det|dim|ker|deg|arg|mid)(?![A-Za-z])|\\[,;!]/;
const TRAILING_CITATIONS_RE = /^(.*?)(\s*(?:\[S\d+\]\s*)+)$/;

export function decodeMemoryEntities(raw) {
  return String(raw ?? '').replace(HTML_ENTITY_RE, (_match, name) => HTML_ENTITIES[name] ?? _match);
}

function hasBalancedBraces(text) {
  let depth = 0;
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i];
    if (ch === '\\') {
      i += 1;
      continue;
    }
    if (ch === '{') depth += 1;
    else if (ch === '}') {
      depth -= 1;
      if (depth < 0) return false;
    }
  }
  return depth === 0;
}

function isEscaped(text, index) {
  let backslashes = 0;
  for (let i = index - 1; i >= 0 && text[i] === '\\'; i -= 1) {
    backslashes += 1;
  }
  return (backslashes & 1) === 1;
}

function findUnclosedMathStart(text) {
  const n = text.length;
  let i = 0;
  while (i < n) {
    const ch = text[i];
    if (ch === '$' && text[i + 1] === '$' && !isEscaped(text, i)) {
      let end = -1;
      for (let j = i + 2; j + 1 < n; j += 1) {
        if (text[j] === '$' && text[j + 1] === '$' && !isEscaped(text, j)) {
          end = j;
          break;
        }
      }
      if (end < 0) return i;
      i = end + 2;
      continue;
    }
    if (ch === '\\' && !isEscaped(text, i)) {
      const next = text[i + 1];
      if (next === '(' || next === '[') {
        const close = next === '[' ? ']' : ')';
        let end = -1;
        for (let j = i + 2; j + 1 < n; j += 1) {
          if (text[j] === '\\' && text[j + 1] === close && !isEscaped(text, j)) {
            end = j;
            break;
          }
        }
        if (end < 0) return i;
        i = end + 2;
        continue;
      }
    }
    i += 1;
  }
  return -1;
}

export function stripUnclosedTrailingMath(raw) {
  const text = String(raw ?? '');
  const openPos = findUnclosedMathStart(text);
  if (openPos <= 0) return text;
  const prefix = text.slice(0, openPos).replace(/[\s，,；;：:]+$/, '');
  return prefix ? `${prefix}…` : text;
}

export function formatMemoryMathText(raw, options = {}) {
  const decoded = stripUnclosedTrailingMath(decodeMemoryEntities(raw));
  if (!options.wrapBareLatex) return decoded;
  const trimmed = decoded.trim();
  if (!trimmed || hasMathDelimiters(trimmed) || trimmed.endsWith('…') || trimmed.endsWith('...')) {
    return decoded;
  }
  if (!BARE_LATEX_CMD.test(trimmed) || !hasBalancedBraces(trimmed)) {
    return decoded;
  }
  const citationMatch = trimmed.match(TRAILING_CITATIONS_RE);
  const body = (citationMatch ? citationMatch[1] : trimmed).trim();
  const suffix = citationMatch ? citationMatch[2] : '';
  if (!body) return decoded;
  const stripped = body
    .replace(/\\text\{[^{}]*\}/g, '')
    .replace(/\\[a-zA-Z]+/g, '');
  if (/[\u4e00-\u9fff]/.test(stripped)) return decoded;
  if (/\b[A-Za-z]{3,}\s+[A-Za-z]{3,}\s+[A-Za-z]{3,}\b/.test(stripped)) return decoded;
  return `\\(${body}\\)${suffix}`;
}

export function typesetMemoryDetails(details, deps = {}) {
  if (!details || typeof details.querySelectorAll !== 'function') {
    return Promise.resolve(false);
  }
  const targets = Array.from(details.querySelectorAll('[data-math-item]'));
  if (!targets.length) return Promise.resolve(false);
  return typesetMathElements(targets, deps);
}

function stateBadge(chapter) {
  const className = chapter.state === 'DONE' ? 'ok' : chapter.state === 'RUNNING' ? 'run' : 'skip';
  return h('span', { className: `badge ${className}`, text: chapter.label });
}

function memoryFields() {
  return [
    { key: 'concepts', label: tr('核心概念', 'Core Concepts'), kind: 'tags' },
    { key: 'formulas', label: tr('关键公式与要点', 'Key Frameworks & Rules'), kind: 'list' },
    { key: 'traps', label: tr('易错点与提示', 'Common Misconceptions'), kind: 'list' },
    { key: 'carryForward', label: tr('跨章衔接', 'Cross-Chapter Links'), kind: 'list' },
    { key: 'gaps', label: tr('待补缺口', 'Open Gaps'), kind: 'list' },
    { key: 'usedSlots', label: tr('已引用出处槽位', 'Cited Source Slots'), kind: 'tags', unique: true }
  ];
}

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
  const fields = memoryFields();
  const hasKnownKey = fields.some(field => Object.prototype.hasOwnProperty.call(parsed, field.key));
  if (!hasKnownKey) return null;

  const groups = fields.map(field => ({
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
    return h('p', {
      className: 'small memory-text',
      'data-math-item': '1',
      text: formatMemoryMathText(raw)
    });
  }
  return h('div', { className: 'memory-structured' }, structured.groups.map(group => {
    const isFormulaGroup = group.key === 'formulas';
    const allowMath = group.key !== 'usedSlots';
    return h('div', { className: 'memory-group' }, [
      h('div', { className: 'memory-group-title', text: group.label }),
      group.kind === 'tags'
        ? h('div', { className: 'memory-tags' }, group.items.map(item => h('span', {
            className: 'memory-tag',
            'data-math-item': allowMath ? '1' : null,
            text: allowMath ? formatMemoryMathText(item) : item
          })))
        : h('ul', { className: 'memory-list' }, group.items.map(item => h('li', {
            'data-math-item': '1',
            text: formatMemoryMathText(item, { wrapBareLatex: isFormulaGroup })
          })))
    ]);
  }));
}

export function chapterRow(chapter, openMemories = null, deps = {}) {
  const children = [
    h('div', { className: 'grow' }, [
      h('div', { className: 'chapter-title', text: `${chapter.idx + 1}. ${chapter.title}` }),
      h('div', {
        className: 'muted small',
        text: chapter.state === 'DONE'
          ? tr(
            `输入 ${formatNumber(chapter.inputTokens)} tokens · 输出 ${formatNumber(chapter.outputTokens)} tokens`,
            `Prompt ${formatNumber(chapter.inputTokens)} tokens · Output ${formatNumber(chapter.outputTokens)} tokens`
          )
          : tr('尚未产生用量', 'No token usage yet')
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
      h('summary', { className: 'small', text: tr('跨章摘要（section_memory，非课件原文）', 'Cross-Chapter Memory (section_memory, compressed summary)') }),
      renderMemoryContent(chapter.memory)
    ]);
    details.open = isOpen;
    details.addEventListener('toggle', () => {
      const expanded = Boolean(details.open || details.hasAttribute('open'));
      if (openMemories instanceof Set) {
        if (expanded) openMemories.add(key);
        else openMemories.delete(key);
      }
      if (expanded) {
        typesetMemoryDetails(details, deps);
      }
    });
    if (isOpen) {
      typesetMemoryDetails(details, deps);
    }
    children.push(details);
  } else if (chapter.state === 'DONE') {
    children.push(h('span', { className: 'muted small', text: tr('尚未产生跨章摘要', 'No section memory yet') }));
  }
  return h('div', { className: 'chapter-item', 'data-chapter': chapter.title }, children);
}

function renderGlobalSkeleton(skeleton, openPanels = null, deps = {}) {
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
    h('summary', { className: 'small', text: tr('全课知识骨架（预置跨章上下文，供并行各章衔接）', 'Course-Wide Outline (shared context for parallel chapter writing)') }),
    h('ul', { className: 'memory-list' }, lines.map(line => h('li', {
      'data-math-item': '1',
      text: formatMemoryMathText(line.replace(/^[-•]\s*/, ''))
    })))
  ]);
  details.open = isOpen;
  details.addEventListener('toggle', () => {
    const expanded = Boolean(details.open || details.hasAttribute('open'));
    if (openPanels instanceof Set) {
      if (expanded) openPanels.add(key);
      else openPanels.delete(key);
    }
    if (expanded) {
      typesetMemoryDetails(details, deps);
    }
  });
  if (isOpen) {
    typesetMemoryDetails(details, deps);
  }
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
  openPanels = null,
  deps = {}
) {
  const chapters = projectChapters(plan, sections, taskStatus, stopReason, runningIndices);
  const progress = chapterProgress(chapters);
  const runningCount = chapters.filter(c => c.state === 'RUNNING').length;
  const countLabel = progress.total
    ? tr(
      `${progress.done} / ${progress.total} 章${runningCount > 1 ? ` · ${runningCount} 章并行生成中` : ''}`,
      `${progress.done} / ${progress.total} chapters${runningCount > 1 ? ` · ${runningCount} running in parallel` : ''}`
    )
    : '';
  const children = [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: tr('按章生成进度', 'Chapter-by-Chapter Progress') }),
      h('span', { className: 'muted small', text: countLabel })
    ])
  ];
  if (!chapters.length) {
    children.push(h('p', { className: 'muted small', text: tr('任务计划尚未生成，章节会在开始生成后出现。', 'Plan is being initialized; chapters will appear shortly.') }));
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
  const skeletonCard = renderGlobalSkeleton(plan && plan.globalSkeleton, openPanels, deps);
  if (skeletonCard) {
    children.push(skeletonCard);
  }
  children.push(h('div', { className: 'chapter-list' }, chapters.map(chapter => chapterRow(chapter, openMemories, deps))));
  replaceChildren(container, children);
}
