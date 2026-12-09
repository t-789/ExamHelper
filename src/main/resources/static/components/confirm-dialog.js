import { h } from './feedback.js';
import { tr } from '../i18n.js';

let activeDialog = null;

export function hasCancelAction(options = {}) {
  return options.cancelLabel !== null;
}

export function confirmAction(options = {}) {
  const title = options.title || tr('请确认', 'Please Confirm');
  const message = options.message || '';
  const confirmLabel = options.confirmLabel || tr('确认', 'Confirm');
  const cancelLabel = hasCancelAction(options) ? (options.cancelLabel || tr('取消', 'Cancel')) : null;

  return new Promise(resolve => {
    const previousFocus = document.activeElement;
    const dialog = h('dialog', { className: 'dialog' }, [
      h('div', { className: 'dialog-body' }, [
        h('h2', { className: 'dialog-title', text: title }),
        message ? h('p', { className: 'dialog-message', text: message }) : null
      ]),
      h('div', { className: 'dialog-actions' }, [
        cancelLabel === null ? null : h('button', {
          type: 'button',
          className: 'small',
          text: cancelLabel,
          onclick: () => close(false)
        }),
        h('button', {
          type: 'button',
          className: options.danger ? 'primary danger-solid' : 'primary',
          text: confirmLabel,
          onclick: () => close(true)
        })
      ])
    ]);

    function close(value) {
      if (activeDialog === dialog) activeDialog = null;
      dialog.close();
      dialog.remove();
      if (previousFocus && typeof previousFocus.focus === 'function') previousFocus.focus();
      resolve(value);
    }

    dialog.addEventListener('cancel', event => {
      event.preventDefault();
      close(false);
    });

    activeDialog = dialog;
    document.body.appendChild(dialog);
    dialog.showModal();
    const confirmButton = dialog.querySelector('.dialog-actions .primary');
    if (confirmButton) confirmButton.focus();
  });
}

export function closeActiveDialog() {
  if (!activeDialog) return;
  const dialog = activeDialog;
  activeDialog = null;
  dialog.close();
  dialog.remove();
}