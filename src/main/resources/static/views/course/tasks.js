import { h, replaceChildren, toast } from '../../components/feedback.js';
import { confirmAction } from '../../components/confirm-dialog.js';
import { friendlyError } from '../../components/errors.js';
import { tr } from '../../i18n.js';
import { computeTokenTotals, formatDateTime, formatNumber, projectTaskState } from '../../model.js';
import { canRetryTask } from '../task/retry-flow.js';

function badge(status) {
  const state = projectTaskState(status);
  const className = state.status === 'DONE' ? 'ok' : state.status === 'PARTIAL' ? 'low' : state.status === 'FAILED' ? 'err' : state.status === 'RUNNING' ? 'run' : 'skip';
  return h('span', { className: `badge ${className}`, text: state.label });
}

export function taskListItem(item, options = {}) {
  const task = item.task || item;
  const totals = computeTokenTotals(item.tokens || {});
  const children = [
    h('a', { className: 'grow', href: `#/tasks/${encodeURIComponent(task.id)}` }, [
      h('div', { className: 'name', text: task.request || tr('复习提纲', 'Study Guide') }),
      h('div', {
        className: 'muted small',
        text: `${formatDateTime(task.createdAt)} · ${formatNumber(totals.total)} tokens${item.sections ? tr(` · ${formatNumber(item.sections)} 章`, ` · ${formatNumber(item.sections)} ch.`) : ''}`
      })
    ]),
    badge(task.status),
    h('span', { className: 'muted', text: '→' })
  ];
  if (options.api && canRetryTask(task.status)) {
    const retry = h('button', {
      type: 'button', className: 'small primary', text: tr('继续生成', 'Resume'),
      onclick: async () => {
        if (retry.disabled) return;
        retry.disabled = true;
        retry.textContent = tr('正在继续…', 'Resuming…');
        try {
          await options.api.post(`/api/tasks/${encodeURIComponent(task.id)}/retry`, {});
          toast(tr('已继续生成，已完成章节会保留', 'Resuming generation; completed chapters are preserved.'));
          if (options.onChanged) await options.onChanged();
        } catch (error) { toast(friendlyError(error, { title: tr('继续生成失败', 'Resume failed') }).message); }
        finally { retry.disabled = false; retry.textContent = tr('继续生成', 'Resume'); }
      }
    });
    children.push(retry);
  }
  if (options.api && ['DONE', 'FAILED', 'PARTIAL'].includes(task.status)) {
    const button = h('button', {
      type: 'button', className: 'small danger', text: tr('删除', 'Delete'),
      'aria-label': tr(`删除任务：${task.request || '复习提纲'}`, `Delete task: ${task.request || 'Study Guide'}`),
      onclick: async () => {
        if (button.disabled) return;
        button.disabled = true;
        try {
          const confirmed = await confirmAction({
            title: tr('确认删除历史任务？', 'Delete this task?'),
            message: tr(
              '将永久删除该任务及生成的指南，课程资料会保留。已消耗 token 不退还。',
              'This permanently deletes the task and generated guide. Course files remain intact; consumed tokens are not refunded.'
            ),
            confirmLabel: tr('删除任务', 'Delete Task'),
            cancelLabel: tr('保留任务', 'Keep Task'),
            danger: true
          });
          if (!confirmed) return;
          await options.api.del(`/api/tasks/${encodeURIComponent(task.id)}`);
          toast(tr('任务已删除', 'Task deleted'));
          if (options.onChanged) await options.onChanged();
        } catch (error) { toast(friendlyError(error, { title: tr('删除失败', 'Delete failed') }).message); }
        finally { button.disabled = false; }
      }
    });
    children.push(button);
  }
  return h('div', { className: 'task-item' }, children);
}

export function renderTasks(container, tasks, options = {}) {
  const list = Array.isArray(tasks) ? tasks : [];
  const children = [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: tr('历史任务', 'Generation History') }),
      h('span', { className: 'muted small', text: list.length ? tr(`共 ${formatNumber(list.length)} 个任务`, `${formatNumber(list.length)} task(s)`) : '' })
    ])
  ];
  if (!list.length) {
    children.push(h('p', {
      className: 'muted small',
      text: tr('还没有生成任务。填写复习要求后创建第一个任务。', 'No generation tasks yet. Configure your study plan above to start.')
    }));
  } else {
    children.push(h('div', { className: 'task-list' }, list.map(item => taskListItem(item, options))));
  }
  replaceChildren(container, children);
}
