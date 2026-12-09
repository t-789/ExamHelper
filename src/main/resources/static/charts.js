import { h } from './components/feedback.js';
import { tr } from './i18n.js';
import { formatNumber } from './model.js';

export function niceMax(values) {
  const list = (Array.isArray(values) ? values : [])
    .map(value => Number(value))
    .filter(value => Number.isFinite(value) && value > 0);
  if (!list.length) return 0;
  const max = Math.max(...list);
  const magnitude = 10 ** Math.floor(Math.log10(max));
  const normalized = max / magnitude;
  const step = normalized <= 1 ? 1 : normalized <= 2 ? 2 : normalized <= 5 ? 5 : 10;
  return step * magnitude;
}

export function createBarChart(items, options = {}) {
  const data = (Array.isArray(items) ? items : [])
    .map(item => ({
      label: String(item.label ?? ''),
      value: Number(item.value) || 0,
      hint: item.hint ? String(item.hint) : ''
    }))
    .filter(item => Number.isFinite(item.value));
  if (!data.length) {
    return h('p', { className: 'muted small', text: options.emptyText || '暂无图表数据。' });
  }
  const width = 640;
  const rowHeight = 34;
  const labelWidth = 150;
  const valueWidth = 90;
  const height = data.length * rowHeight + 24;
  const max = niceMax(data.map(item => item.value));
  const plotWidth = Math.max(0, width - labelWidth - valueWidth - 16);
  const bars = data.map((item, index) => {
    const ratio = max > 0 ? Math.max(0, Math.min(1, item.value / max)) : 0;
    const barWidth = Math.round(plotWidth * ratio);
    const y = 12 + index * rowHeight;
    return h('g', {}, [
      h('text', {
        x: '0',
        y: String(y + 16),
        'font-size': '12',
        fill: '#475569',
        text: item.label.length > 18 ? `${item.label.slice(0, 17)}…` : item.label
      }),
      h('rect', {
        x: String(labelWidth),
        y: String(y + 6),
        width: String(Math.max(1, barWidth)),
        height: '16',
        rx: '4',
        fill: '#0f766e'
      }),
      h('text', {
        x: String(labelWidth + plotWidth + 6),
        y: String(y + 18),
        'font-size': '12',
        fill: '#1f2933',
        text: formatNumber(item.value)
      })
    ]);
  });
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  svg.setAttribute('viewBox', `0 0 ${width} ${height}`);
  svg.setAttribute('role', 'img');
  svg.setAttribute('aria-label', options.title || 'token 用量柱状图');
  svg.setAttribute('class', 'bar-chart');
  bars.forEach(bar => svg.appendChild(bar));
  return svg;
}

export function chartTable(items, options = {}) {
  const data = Array.isArray(items) ? items : [];
  if (!data.length) return null;
  return h('div', { className: 'table-wrap' }, [
    h('table', {}, [
      h('thead', {}, [
        h('tr', {}, [
          h('th', { text: options.labelHeader || tr('分组', 'Group') }),
          h('th', { text: tr('输入 tokens', 'Prompt Tokens') }),
          h('th', { text: tr('输出 tokens', 'Completion Tokens') }),
          h('th', { text: tr('调用次数', 'Calls') })
        ])
      ]),
      h('tbody', {}, data.map(item => h('tr', {}, [
        h('td', { text: String(item.label ?? item.key ?? '') }),
        h('td', { text: formatNumber(item.input ?? item.promptTokens ?? 0) }),
        h('td', { text: formatNumber(item.output ?? item.completionTokens ?? 0) }),
        h('td', { text: formatNumber(item.calls ?? 0) })
      ])))
    ])
  ]);
}