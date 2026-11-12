import { h, replaceChildren } from '../../components/feedback.js';
import { friendlyError } from '../../components/errors.js';
import { inviteCountFromInput, showInviteBatch } from '../../components/invite-batch-dialog.js';
import { validatePositiveInteger } from '../../model.js';

export function renderInviteCreate(container, ctx, options = {}) {
  const input = h('input', {
    type: 'text',
    inputmode: 'numeric',
    value: '1',
    'aria-label': '生成数量'
  });
  const errorHost = h('p', { className: 'field-error', role: 'alert', hidden: 'hidden' });
  const button = h('button', { type: 'button', className: 'primary', text: '生成邀请码' });

  async function submit() {
    const validation = validatePositiveInteger(input.value, { label: '生成数量', max: 50 });
    if (validation) {
      errorHost.textContent = validation;
      errorHost.hidden = false;
      input.focus();
      return;
    }
    const count = inviteCountFromInput(input.value);
    if (!count) {
      errorHost.textContent = '生成数量必须为 1–50 的整数';
      errorHost.hidden = false;
      return;
    }
    errorHost.hidden = true;
    if (!ctx.store.acquire('invite:create')) return;
    button.disabled = true;
    button.textContent = '生成中…';
    try {
      const batch = await ctx.api.post('/api/admin/invites', { count });
      showInviteBatch(batch, {
        onClose: () => {
          if (typeof options.onCreated === 'function') options.onCreated();
        }
      });
      input.value = '1';
    } catch (error) {
      const info = friendlyError(error, { title: '邀请码生成失败' });
      errorHost.textContent = info.message;
      errorHost.hidden = false;
    } finally {
      ctx.store.release('invite:create');
      button.disabled = false;
      button.textContent = '生成邀请码';
    }
  }

  button.addEventListener('click', submit);
  input.addEventListener('keydown', event => {
    if (event.key === 'Enter') submit();
  });

  replaceChildren(container, [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: '生成邀请码' }),
      h('span', { className: 'muted small', text: '永久有效 · 一码一用户' })
    ]),
    h('p', { className: 'muted small', text: '邀请码只用于注册，不携带任何额度。生成后明文仅显示一次。' }),
    h('div', { className: 'row' }, [
      h('div', { className: 'field' }, [
        h('label', { className: 'small muted', for: 'invite-count', text: '数量（1–50）' }),
        input
      ]),
      button
    ]),
    errorHost
  ]);
}

