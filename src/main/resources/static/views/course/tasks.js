import { h, replaceChildren, toast } from '../../components/feedback.js';
import { confirmAction } from '../../components/confirm-dialog.js';
import { friendlyError } from '../../components/errors.js';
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
      h('div', { className: 'name', text: task.request || '复习提纲' }),
      h('div', {
        className: 'muted small',
        text: `${formatDateTime(task.createdAt)} · ${formatNumber(totals.total)} tokens${item.sections ? ` · ${formatNumber(item.sections)} 章` : ''}`
      })
    ]),
    badge(task.status),
    h('span', { className: 'muted', text: '→' })
  ];
  if (options.api && canRetryTask(task.status)) {
    const retry = h('button', {
      type: 'button', className: 'small primary', text: '继续生成',
      onclick: async () => {
        if (retry.disabled) return;
        retry.disabled = true;
        retry.textContent = '正在继续…';
        try {
          await options.api.post(`/api/tasks/${encodeURIComponent(task.id)}/retry`, {});
          toast('已继续生成，已完成章节会保留');
          if (options.onChanged) await options.onChanged();
        } catch (error) { toast(friendlyError(error, { title: '继续生成失败' }).message); }
        finally { retry.disabled = false; retry.textContent = '继续生成'; }
      }
    });
    children.push(retry);
  }
  if (options.api && ['DONE', 'FAILED', 'PARTIAL'].includes(task.status)) {
    const button = h('button', {
      type: 'button', className: 'small danger', text: '删除',
      'aria-label': `删除任务：${task.request || '复习提纲'}`,
      onclick: async () => {
        if (button.disabled) return;
        button.disabled = true;
        try {
          const confirmed = await confirmAction({
            title: '确认删除历史任务？',
            message: '将永久删除该任务及生成的指南，课程资料会保留。已消耗 token 不退还。',
            confirmLabel: '删除任务', cancelLabel: '保留任务', danger: true
          });
          if (!confirmed) return;
          await options.api.del(`/api/tasks/${encodeURIComponent(task.id)}`);
          toast('任务已删除');
          if (options.onChanged) await options.onChanged();
        } catch (error) { toast(friendlyError(error, { title: '删除失败' }).message); }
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
      h('h2', { text: '历史任务' }),
      h('span', { className: 'muted small', text: list.length ? `共 ${formatNumber(list.length)} 个任务` : '' })
    ])
  ];
  if (!list.length) {
    children.push(h('p', { className: 'muted small', text: '还没有生成任务。填写复习要求后创建第一个任务。' }));
  } else {
    children.push(h('div', { className: 'task-list' }, list.map(item => taskListItem(item, options))));
  }
  replaceChildren(container, children);
}
