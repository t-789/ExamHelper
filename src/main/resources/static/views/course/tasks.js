import { h, replaceChildren } from '../../components/feedback.js';
import { computeTokenTotals, formatDateTime, formatNumber, projectTaskState } from '../../model.js';

function badge(status) {
  const state = projectTaskState(status);
  const className = state.status === 'DONE' ? 'ok' : state.status === 'PARTIAL' ? 'low' : state.status === 'FAILED' ? 'err' : state.status === 'RUNNING' ? 'run' : 'skip';
  return h('span', { className: `badge ${className}`, text: state.label });
}

export function taskListItem(item) {
  const task = item.task || item;
  const totals = computeTokenTotals(item.tokens || {});
  return h('a', { className: 'task-item', href: `#/tasks/${encodeURIComponent(task.id)}` }, [
    h('div', { className: 'grow' }, [
      h('div', { className: 'name', text: task.request || '复习提纲' }),
      h('div', {
        className: 'muted small',
        text: `${formatDateTime(task.createdAt)} · ${formatNumber(totals.total)} tokens${item.sections ? ` · ${formatNumber(item.sections)} 章` : ''}`
      })
    ]),
    badge(task.status),
    h('span', { className: 'muted', text: '→' })
  ]);
}

export function renderTasks(container, tasks) {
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
    children.push(h('div', { className: 'task-list' }, list.map(taskListItem)));
  }
  replaceChildren(container, children);
}