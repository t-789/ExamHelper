import { tr } from '../i18n.js';

export function h(tag, attributes = {}, children = []) {
  const element = document.createElement(tag);
  Object.entries(attributes || {}).forEach(([key, value]) => {
    if (value === undefined || value === null || value === false) return;
    if (key === 'className') {
      element.className = String(value);
      return;
    }
    if (key === 'text') {
      element.textContent = String(value);
      return;
    }
    if (key === 'dataset') {
      Object.entries(value).forEach(([dataKey, dataValue]) => {
        element.dataset[dataKey] = String(dataValue);
      });
      return;
    }
    if (key.startsWith('on') && typeof value === 'function') {
      element.addEventListener(key.slice(2).toLowerCase(), value);
      return;
    }
    element.setAttribute(key, String(value));
  });
  const list = Array.isArray(children) ? children : [children];
  list.forEach(child => {
    if (child === null || child === undefined || child === false) return;
    if (Array.isArray(child)) {
      child.forEach(item => item && element.appendChild(item));
      return;
    }
    element.appendChild(typeof child === 'string' ? document.createTextNode(child) : child);
  });
  return element;
}

export function replaceChildren(host, nodes) {
  host.replaceChildren();
  const list = Array.isArray(nodes) ? nodes : [nodes];
  list.forEach(node => {
    if (node) host.appendChild(node);
  });
  return host;
}

export function showLoading(host, message = tr('正在加载…', 'Loading…')) {
  return replaceChildren(host, h('div', { className: 'state state-loading', role: 'status' }, [
    h('span', { className: 'spinner', 'aria-hidden': 'true' }),
    h('span', { text: message })
  ]));
}

export function showEmpty(host, options = {}) {
  const title = options.title || tr('暂无内容', 'Nothing here yet');
  const children = [h('p', { className: 'state-title', text: title })];
  if (options.hint) children.push(h('p', { className: 'muted small', text: options.hint }));
  if (options.actionLabel && typeof options.onAction === 'function') {
    children.push(h('button', {
      type: 'button',
      className: 'primary',
      text: options.actionLabel,
      onclick: options.onAction
    }));
  }
  return replaceChildren(host, h('div', { className: 'state state-empty' }, children));
}

export function showNotice(host, options = {}) {
  const kind = options.kind || 'info';
  const children = [];
  if (options.title) children.push(h('strong', { className: 'notice-title', text: options.title }));
  if (options.message) children.push(h('p', { className: 'notice-message', text: options.message }));
  if (options.actionLabel && typeof options.onAction === 'function') {
    children.push(h('button', {
      type: 'button',
      className: 'small',
      text: options.actionLabel,
      onclick: options.onAction
    }));
  }
  return replaceChildren(host, h('div', { className: `notice notice-${kind}`, role: kind === 'error' ? 'alert' : 'status' }, children));
}

export function showError(host, error, options = {}) {
  const title = options.title || tr('加载失败', 'Failed to load');
  const message = (error && error.message) || tr('发生了未知错误', 'An unexpected error occurred');
  const children = [
    h('strong', { className: 'notice-title', text: title }),
    h('p', { className: 'notice-message', text: message })
  ];
  if (options.hint) children.push(h('p', { className: 'muted small', text: options.hint }));
  if (typeof options.onRetry === 'function') {
    children.push(h('button', {
      type: 'button',
      className: 'small',
      text: options.retryLabel || tr('重新加载', 'Retry'),
      onclick: options.onRetry
    }));
  }
  return replaceChildren(host, h('div', { className: 'notice notice-error', role: 'alert' }, children));
}

export function toast(message, options = {}) {
  const text = String(message || '');
  if (!text) return;
  let element = document.querySelector('.toast');
  if (!element) {
    element = document.createElement('div');
    element.className = 'toast';
    element.setAttribute('role', 'status');
    document.body.appendChild(element);
  }
  element.textContent = text;
  element.dataset.kind = options.kind || 'info';
  element.classList.add('show');
  clearTimeout(element._timer);
  element._timer = setTimeout(() => element.classList.remove('show'), options.duration || 2600);
}