import { h, replaceChildren } from '../../components/feedback.js';
import { openDrawer } from '../../components/drawer.js';
import { formatNumber } from '../../model.js';
import { extractSourceChunkId } from './sanitize.js';

const LOCATION_UNIT = Object.freeze({
  PAGE: '页',
  SLIDE: '张',
  PARAGRAPH: '段',
  SHEET: '张',
  OTHER: '处'
});

export function locationLabel(chunk) {
  if (!chunk) return '位置未知';
  const unit = LOCATION_UNIT[String(chunk.locKind || '').toUpperCase()] || '处';
  const start = Number(chunk.locStart);
  const end = Number(chunk.locEnd);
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
  const displayText = payload.displayText || chunk.text || '该片段没有可展示的原文。';
  return h('div', { className: 'citation-detail' }, [
    h('dl', { className: 'citation-meta' }, [
      h('dt', { text: '文件' }),
      h('dd', { className: 'path', text: document.relPath || '来源文件缺失' }),
      h('dt', { text: '位置' }),
      h('dd', { text: locationLabel(chunk) }),
      h('dt', { text: '类型' }),
      h('dd', { text: document.ext ? String(document.ext).toUpperCase() : '—' })
    ]),
    (summary || knowledgePoints.length) ? h('h3', { text: '本页摘要' }) : null,
    summary ? h('p', { className: 'citation-summary', text: summary }) : null,
    knowledgePoints.length ? h('div', { className: 'kp-tags' },
      knowledgePoints.map(kp => h('span', { className: 'kp-tag', text: String(kp) }))
    ) : null,
    h('h3', { text: '原文片段' }),
    payload.hasFormulaGap ? h('p', {
      className: 'small muted citation-formula-note',
      text: '提示：本页包含公式或图示，自动抽取文本可能不完整，请对照原课件核对。'
    }) : null,
    h('pre', { className: 'citation-text', text: displayText })
  ].filter(Boolean));
}

export function questionUnitContent(unit) {
  const source = unit || {};
  const locations = Array.isArray(source.locations) ? source.locations : [];
  return h('div', { className: 'citation-detail' }, [
    h('dl', { className: 'citation-meta' }, [
      h('dt', { text: '资料类别' }),
      h('dd', { text: source.sourceRole === 'EXAM' ? '真题试卷' : '练习作业' }),
      h('dt', { text: '文件' }),
      h('dd', { className: 'path', text: source.documentPath || '来源文件缺失' }),
      h('dt', { text: '位置' }),
      h('dd', { text: locations.length
        ? locations.map(location => locationLabel(location)).join('、')
        : '位置未知' })
    ]),
    h('h3', { text: '完整题目原文' }),
    h('pre', { className: 'citation-text', text: source.fullText || '该题目没有可展示的原文。' }),
    source.answerText ? h('h3', { text: '原答案' }) : null,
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
    title: sourceKind === 'P' ? '题库原文出处' : '原文出处',
    content: h('p', { className: 'muted small', text: '正在加载原文…' })
  });
  try {
    const payload = unitId
      ? await api.get(`/api/question-units/${encodeURIComponent(unitId)}`)
      : await api.get(`/api/chunks/${encodeURIComponent(chunkId)}`);
    replaceChildren(drawer.body, unitId ? questionUnitContent(payload) : citationContent(payload));
  } catch (error) {
    replaceChildren(drawer.body, h('div', { className: 'notice notice-error', role: 'alert' }, [
      h('strong', { text: '原文加载失败' }),
      h('p', { className: 'notice-message', text: (error && error.message) || '请稍后重试。' }),
      h('button', {
        type: 'button',
        className: 'small',
        text: '重试',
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