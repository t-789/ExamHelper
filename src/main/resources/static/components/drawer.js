import { h } from './feedback.js';
import { tr } from '../i18n.js';

let activeDrawer = null;

export function openDrawer(options = {}) {
  closeDrawer();
  const previousFocus = document.activeElement;
  const body = h('div', { className: 'drawer-body' }, []);
  if (options.content) body.appendChild(options.content);

  const closeButton = h('button', {
    type: 'button',
    className: 'small drawer-close',
    text: tr('关闭', 'Close'),
    'aria-label': tr('关闭出处详情', 'Close source drawer'),
    onclick: () => closeDrawer()
  });
  const panel = h('aside', {
    className: 'drawer',
    role: 'dialog',
    'aria-modal': 'true',
    'aria-label': options.title || tr('详情', 'Details')
  }, [
    h('div', { className: 'drawer-head' }, [
      h('h2', { className: 'drawer-title', text: options.title || tr('详情', 'Details') }),
      closeButton
    ]),
    body
  ]);
  const overlay = h('div', { className: 'drawer-overlay', onclick: () => closeDrawer() });
  const root = h('div', { className: 'drawer-root' }, [overlay, panel]);

  function onKeydown(event) {
    if (event.key === 'Escape') {
      event.preventDefault();
      closeDrawer();
      return;
    }
    if (event.key !== 'Tab') return;
    const focusable = panel.querySelectorAll('button, [href], input, select, textarea, [tabindex]:not([tabindex="-1"])');
    if (!focusable.length) return;
    const first = focusable[0];
    const last = focusable[focusable.length - 1];
    if (event.shiftKey && document.activeElement === first) {
      event.preventDefault();
      last.focus();
    } else if (!event.shiftKey && document.activeElement === last) {
      event.preventDefault();
      first.focus();
    }
  }

  document.addEventListener('keydown', onKeydown);
  document.body.appendChild(root);
  activeDrawer = { root, previousFocus, onKeydown, onClose: options.onClose };
  closeButton.focus();
  return { body, close: closeDrawer };
}

export function closeDrawer() {
  if (!activeDrawer) return;
  const { root, previousFocus, onKeydown, onClose } = activeDrawer;
  activeDrawer = null;
  document.removeEventListener('keydown', onKeydown);
  root.remove();
  if (typeof onClose === 'function') onClose();
  if (previousFocus && typeof previousFocus.focus === 'function') previousFocus.focus();
}