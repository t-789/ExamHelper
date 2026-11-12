import { h, replaceChildren } from './feedback.js';

export function renderResultCard(container, options = {}) {
  const kind = options.kind || 'success';
  const details = Array.isArray(options.details) ? options.details : [];
  const children = [
    h('strong', { text: options.title || '操作完成' })
  ];
  if (options.message) children.push(h('p', { className: 'notice-message', text: options.message }));
  if (details.length) {
    children.push(h('dl', { className: 'result-detail' }, details.flatMap(item => [
      h('dt', { text: item.label }),
      h('dd', { text: String(item.value ?? '—') })
    ])));
  }
  replaceChildren(container, h('div', { className: `notice notice-${kind}`, role: kind === 'error' ? 'alert' : 'status' }, children));
  return container;
}