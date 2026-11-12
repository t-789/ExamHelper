import { h, replaceChildren } from './feedback.js';

export function reviewSummary(review) {
  const source = review || {};
  const summary = source.summary || {};
  const findings = Array.isArray(source.findings) ? source.findings : [];
  const unresolvedFatal = findings.filter(item => !item.resolved && item.severity === 'FATAL').length;
  const unresolvedWarning = findings.filter(item => !item.resolved && item.severity !== 'FATAL').length;
  const resolved = findings.filter(item => Boolean(item.resolved)).length;
  return {
    fatal: Number(summary.fatal ?? unresolvedFatal),
    warning: Number(summary.warning ?? unresolvedWarning),
    rewritten: Number(summary.rewritten ?? 0),
    llmReviewed: Boolean(summary.llmReviewed),
    findings,
    resolved,
    unresolvedFatal,
    unresolvedWarning,
    empty: findings.length === 0
  };
}

function severityBadge(finding) {
  const severity = String(finding.severity || '').toUpperCase();
  const className = severity === 'FATAL' ? 'err' : 'low';
  return h('span', { className: `badge ${className}`, text: severity === 'FATAL' ? '致命' : '警告' });
}

function findingRow(finding, onLocate) {
  const children = [
    h('div', { className: 'grow' }, [
      h('div', { className: 'row' }, [
        severityBadge(finding),
        finding.rule ? h('span', { className: 'mono small', text: finding.rule }) : null,
        h('span', { className: 'muted small', text: finding.source === 'LLM' ? 'LLM 复核' : '规则' }),
        finding.slot ? h('span', { className: 'muted small', text: `槽位 ${finding.slot}` }) : null
      ]),
      h('p', { className: 'small', text: finding.message || '未提供说明' }),
      finding.chapter ? h('p', { className: 'muted small', text: `章节：${finding.chapter}` }) : null
    ])
  ];
  if (finding.chapter && typeof onLocate === 'function') {
    children.push(h('button', {
      type: 'button',
      className: 'small',
      text: '定位章节',
      onclick: () => onLocate(finding.chapter)
    }));
  }
  return h('div', { className: 'finding-item' }, children);
}

export function renderReview(container, review, options = {}) {
  const summary = reviewSummary(review);
  const children = [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: '质检结果' }),
      h('span', {
        className: 'muted small',
        text: `未解决：致命 ${summary.fatal} · 警告 ${summary.warning} · 已修复 ${summary.resolved} · 重写 ${summary.rewritten} 次`
      })
    ])
  ];

  if (summary.empty) {
    children.push(h('p', { className: 'muted small', text: '未发现问题。' }));
  } else {
    children.push(h('p', {
      className: 'muted small',
      text: summary.llmReviewed ? '已执行 LLM 逐章复核。' : '仅执行规则质检（未启用或未发生 LLM 复核）。'
    }));
    const unresolvedFatal = summary.findings.filter(item => !item.resolved && item.severity === 'FATAL');
    const unresolvedWarning = summary.findings.filter(item => !item.resolved && item.severity !== 'FATAL');
    const resolved = summary.findings.filter(item => item.resolved);
    if (unresolvedFatal.length) {
      children.push(h('h3', { text: '未解决 · 致命' }));
      children.push(h('div', { className: 'finding-list' }, unresolvedFatal.map(item => findingRow(item, options.onLocate))));
    }
    if (unresolvedWarning.length) {
      children.push(h('h3', { text: '未解决 · 警告' }));
      children.push(h('div', { className: 'finding-list' }, unresolvedWarning.map(item => findingRow(item, options.onLocate))));
    }
    if (resolved.length) {
      children.push(h('details', {}, [
        h('summary', { className: 'small', text: `已修复 ${resolved.length} 项` }),
        h('div', { className: 'finding-list' }, resolved.map(item => findingRow(item, options.onLocate)))
      ]));
    }
  }

  replaceChildren(container, children);
}