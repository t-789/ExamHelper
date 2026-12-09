import { h, replaceChildren } from '../../components/feedback.js';
import { openDrawer } from '../../components/drawer.js';
import { isEn, tr } from '../../i18n.js';
import { formatNumber } from '../../model.js';
import { extractSourceChunkId } from './sanitize.js';

const LOCATION_UNIT = Object.freeze({
  PAGE: '页',
  SLIDE: '张',
  PARAGRAPH: '段',
  SHEET: '张',
  OTHER: '处'
});

const LOCATION_UNIT_EN = Object.freeze({
  PAGE: 'p.',
  SLIDE: 'slide',
  PARAGRAPH: 'para.',
  SHEET: 'sheet',
  OTHER: 'loc.'
});

export function locationLabel(chunk) {
  if (!chunk) return tr('位置未知', 'Unknown location');
  const key = String(chunk.locKind || '').toUpperCase();
  const start = Number(chunk.locStart);
  const end = Number(chunk.locEnd);
  if (isEn()) {
    const unit = LOCATION_UNIT_EN[key] || 'loc.';
    if (!Number.isFinite(start)) return `Unknown (${unit})`;
    if (!Number.isFinite(end) || end === start) return `${unit} ${start}`;
    return `${unit} ${start}–${end}`;
  }
  const unit = LOCATION_UNIT[key] || '处';
  if (!Number.isFinite(start)) return `位置未知（${unit}）`;
  if (!Number.isFinite(end) || end === start) return `第 ${start} ${unit}`;
  return `第 ${start}–${end} ${unit}`;
}

export function citationContent(payload = {}) {
  const chunk = payload.chunk || {};
  const document = payload.document || {};
  const knowledgePoints = Array.isArray(payload.knowledgePoints)
    ? payload.knowledgePoints.filter(Boolean).slice(0, 5)
    : [];
  const summary = chunk.summary ? String(chunk.summary).trim() : '';
  const displayText = payload.displayText || chunk.text || tr('该片段没有可展示的原文。', 'No extractable passage text.');
  return h('div', { className: 'citation-detail' }, [
    h('dl', { className: 'citation-meta' }, [
      h('dt', { text: tr('文件', 'File') }),
      h('dd', { className: 'path', text: document.relPath || tr('来源文件缺失', 'Source file missing') }),
      h('dt', { text: tr('位置', 'Location') }),
      h('dd', { text: locationLabel(chunk) }),
      h('dt', { text: tr('类型', 'Format') }),
      h('dd', { text: document.ext ? String(document.ext).toUpperCase() : '—' })
    ]),
    (summary || knowledgePoints.length) ? h('h3', { text: tr('本页摘要', 'Page Summary') }) : null,
    summary ? h('p', { className: 'citation-summary', text: summary }) : null,
    knowledgePoints.length ? h('div', { className: 'kp-tags' },
      knowledgePoints.map(kp => h('span', { className: 'kp-tag', text: String(kp) }))
    ) : null,
    h('h3', { text: tr('原文片段', 'Extracted Passage') }),
    payload.hasFormulaGap ? h('p', {
      className: 'small muted citation-formula-note',
      text: tr(
        '提示：本页包含公式或图示，自动抽取文本可能不完整，请对照原课件核对。',
        'Note: This page contains equations or diagrams; extracted text may be incomplete—verify against the original slide.'
      )
    }) : null,
    h('pre', { className: 'citation-text', text: displayText })
  ].filter(Boolean));
}

export function questionUnitContent(unit) {
  const source = unit || {};
  const locations = Array.isArray(source.locations) ? source.locations : [];
  return h('div', { className: 'citation-detail' }, [
    h('dl', { className: 'citation-meta' }, [
      h('dt', { text: tr('资料类别', 'Category') }),
      h('dd', { text: source.sourceRole === 'EXAM' ? tr('真题试卷', 'Past Exam') : tr('练习作业', 'Homework') }),
      h('dt', { text: tr('文件', 'File') }),
      h('dd', { className: 'path', text: source.documentPath || tr('来源文件缺失', 'Source file missing') }),
      h('dt', { text: tr('位置', 'Location') }),
      h('dd', { text: locations.length
        ? locations.map(location => locationLabel(location)).join(tr('、', ', '))
        : tr('位置未知', 'Unknown location') })
    ]),
    h('h3', { text: tr('完整题目原文', 'Full Question Excerpt') }),
    h('pre', { className: 'citation-text', text: source.fullText || tr('该题目没有可展示的原文。', 'No question excerpt available.') }),
    source.answerText ? h('h3', { text: tr('原答案', 'Original Answer') }) : null,
    source.answerText ? h('pre', { className: 'citation-text', text: source.answerText }) : null
  ].filter(Boolean));
}

function sourceTarget(href) {
  const value = String(href || '');
  const p = /^#src-p-(.+)$/.exec(value);
  if (p) return { kind: 'P', id: decodeURIComponent(p[1]) };
  const s = /^#src-(.+)$/.exec(value);
  if (s) return { kind: 'S', id: decodeURIComponent(s[1]) };
  return null;
}

export async function openCitation(options = {}) {
  const { api, chunkId, unitId, sourceKind } = options;
  if (!chunkId && !unitId) return null;
  const drawer = openDrawer({
    title: sourceKind === 'P' ? tr('题库原文出处', 'Question Bank Source') : tr('原文出处', 'Source Passage'),
    content: h('p', { className: 'muted small', text: tr('正在加载原文…', 'Loading source passage…') })
  });
  try {
    const payload = unitId
      ? await api.get(`/api/question-units/${encodeURIComponent(unitId)}`)
      : await api.get(`/api/chunks/${encodeURIComponent(chunkId)}`);
    replaceChildren(drawer.body, unitId ? questionUnitContent(payload) : citationContent(payload));
  } catch (error) {
    replaceChildren(drawer.body, h('div', { className: 'notice notice-error', role: 'alert' }, [
      h('strong', { text: tr('原文加载失败', 'Failed to load source') }),
      h('p', { className: 'notice-message', text: (error && error.message) || tr('请稍后重试。', 'Please try again.') }),
      h('button', {
        type: 'button',
        className: 'small',
        text: tr('重试', 'Retry'),
        onclick: () => openCitation(options)
      })
    ]));
  }
  return drawer;
}

export function bindCitationLinks(root, api) {
  if (!root) return;
  root.querySelectorAll('a[href^="#src-"]').forEach(link => {
    link.addEventListener('click', event => {
      event.preventDefault();
      const target = sourceTarget(link.getAttribute('href'));
      if (!target) return;
      openCitation({
        api,
        chunkId: target.kind === 'S' ? target.id : undefined,
        unitId: target.kind === 'P' ? target.id : undefined,
        sourceKind: target.kind,
        trigger: link
      });
    });
  });
}

export function citationSummary(citations) {
  const list = Array.isArray(citations) ? citations : [];
  return {
    count: list.length,
    withLocation: list.filter(item => item && Number.isFinite(Number(item.locStart))).length,
    missing: list.filter(item => !item || !item.chunkId).length,
    totalTokens: list.reduce((sum, item) => sum + Number(item && item.estTokens || 0), 0),
    formattedTokens: formatNumber(list.reduce((sum, item) => sum + Number(item && item.estTokens || 0), 0))
  };
}