import { h, replaceChildren, toast } from '../../components/feedback.js';
import { confirmAction } from '../../components/confirm-dialog.js';
import { friendlyError } from '../../components/errors.js';
import { formatNumber, normalizeGenerateRequest } from '../../model.js';

export function renderGenerate(container, ctx, course, options = {}) {
  const { api, store, navigate } = ctx;
  const courseId = course.id;
  const draftKey = `generate:${courseId}`;
  const lockKey = `generate:${courseId}`;
  const textarea = h('textarea', {
    id: `generate-request-${courseId}`,
    placeholder: '例如：重点讲第 3 章和第 5 章，多出计算题；第 1 章只做概念速查。留空则生成完整复习提纲。'
  });
  textarea.value = store.getDraft(draftKey) || '';
  const errorHost = h('div', { className: 'generate-error', 'aria-live': 'polite' });
  const button = h('button', { type: 'button', className: 'primary', text: '生成复习指南' });

  textarea.addEventListener('input', () => store.setDraft(draftKey, textarea.value));

  async function submit() {
    const raw = textarea.value;
    if (!normalizeGenerateRequest(raw).length) return;
    if (!raw.trim()) {
      const confirmed = await confirmAction({
        title: '使用默认复习要求？',
        message: '当前要求为空，将使用「生成完整复习提纲」。',
        confirmLabel: '继续生成',
        cancelLabel: '返回填写'
      });
      if (!confirmed) {
        textarea.focus();
        return;
      }
    }
    if (!store.acquire(lockKey)) return;
    button.disabled = true;
    button.textContent = '正在创建任务…';
    replaceChildren(errorHost, []);
    try {
      const task = await api.post(`/api/courses/${courseId}/tasks`, { request: raw.trim() });
      store.clearDraft(draftKey);
      toast('任务已创建，正在按章生成');
      if (typeof options.onCreated === 'function') options.onCreated(task);
      else navigate('task', { params: { id: task.id } });
    } catch (error) {
      const info = friendlyError(error, { title: '生成任务创建失败' });
      replaceChildren(errorHost, h('div', { className: 'notice notice-error', role: 'alert' }, [
        h('strong', { text: info.title }),
        h('p', { className: 'notice-message', text: info.message })
      ]));
    } finally {
      store.release(lockKey);
      button.disabled = false;
      button.textContent = '生成复习指南';
    }
  }

  button.addEventListener('click', submit);

  const stats = options.stats || {};
  replaceChildren(container, [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: '复习要求' }),
      h('span', { className: 'muted small', text: stats.baselineTokens ? `全量基线 ${formatNumber(stats.baselineTokens)} tokens` : '' })
    ]),
    h('div', { className: 'field' }, [
      h('label', { className: 'small muted', for: `generate-request-${courseId}`, text: '用自然语言描述你希望生成的复习资料' }),
      textarea,
      h('p', { className: 'muted small', text: '系统按章节循环生成，每章完成后压缩为跨章摘要，原文不会整份带入下一章。' })
    ]),
    button,
    errorHost
  ]);
}