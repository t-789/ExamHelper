import { h, replaceChildren, toast } from './feedback.js';

let activeDialog = null;

export function inviteCountFromInput(value, max = 50) {
  const raw = String(value ?? '').trim();
  if (!/^\d+$/.test(raw)) return null;
  const count = Number(raw);
  if (count <= 0 || count > max) return null;
  return count;
}

export function batchView(batch) {
  const codes = Array.isArray(batch && batch.codes) ? batch.codes.filter(Boolean).map(String) : [];
  return {
    batchId: String(batch && batch.batchId || ''),
    codes,
    note: String(batch && batch.note || '明文仅本次返回，请立即分发'),
    count: codes.length
  };
}

async function copyText(text) {
  try {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch (error) {
    return false;
  }
  return false;
}

export function showInviteBatch(batch, options = {}) {
  const view = batchView(batch);
  if (!view.codes.length) {
    toast('没有可展示的邀请码');
    return null;
  }
  closeInviteBatch();
  const previousFocus = document.activeElement;
  const codeRows = view.codes.map((code, index) => h('li', { className: 'invite-code-item' }, [
    h('span', { className: 'mono invite-code', text: code }),
    h('button', {
      type: 'button',
      className: 'small',
      text: '复制',
      onclick: async event => {
        const copied = await copyText(code);
        if (copied) toast(`已复制第 ${index + 1} 个邀请码`);
        else {
          selectText(event.currentTarget.parentElement);
          toast('复制失败，已选中明文，请手动复制');
        }
      }
    })
  ]));

  const allButton = h('button', {
    type: 'button',
    className: 'primary',
    text: '复制全部',
    onclick: async () => {
      const copied = await copyText(view.codes.join('\n'));
      if (copied) toast('已复制全部邀请码');
      else toast('复制失败，请逐条手动复制');
    }
  });

  const dialog = h('dialog', { className: 'dialog invite-dialog' }, [
    h('div', { className: 'dialog-body' }, [
      h('h2', { className: 'dialog-title', text: '邀请码已生成' }),
      h('p', {
        className: 'notice-message',
        text: `批次 ${view.batchId} · 共 ${view.count} 个 · 永久有效 · 每个邀请码只能注册一个用户`
      }),
      h('p', { className: 'notice notice-warn', text: '明文仅本次显示。关闭后无法再次查看，请立即分发并妥善保管。' }),
      h('ul', { className: 'invite-code-list' }, codeRows)
    ]),
    h('div', { className: 'dialog-actions' }, [
      allButton,
      h('button', {
        type: 'button',
        className: 'small',
        text: '关闭并销毁明文',
        onclick: () => closeInviteBatch()
      })
    ])
  ]);

  dialog.addEventListener('cancel', event => {
    event.preventDefault();
    closeInviteBatch();
  });

  activeDialog = { dialog, previousFocus, onClose: options.onClose };
  document.body.appendChild(dialog);
  dialog.showModal();
  allButton.focus();
  return { close: closeInviteBatch, count: view.count };
}

function selectText(element) {
  const range = document.createRange();
  range.selectNodeContents(element);
  const selection = window.getSelection();
  if (selection) {
    selection.removeAllRanges();
    selection.addRange(range);
  }
}

export function closeInviteBatch() {
  if (!activeDialog) return;
  const { dialog, previousFocus, onClose } = activeDialog;
  activeDialog = null;
  dialog.remove();
  if (previousFocus && typeof previousFocus.focus === 'function') previousFocus.focus();
  if (typeof onClose === 'function') onClose();
}

export function clearInvitePlaintext(container) {
  if (container) replaceChildren(container, []);
}