import { tr } from '../../i18n.js';

export function canCancelTask(status) {
  return status === 'PENDING' || status === 'RUNNING';
}

export function taskCancelLabel(stopping) {
  return stopping ? tr('正在取消…', 'Cancelling…') : tr('取消生成', 'Cancel Generation');
}

export function stopReasonLabel(reason) {
  const value = String(reason || '').toUpperCase();
  if (value === 'USER_STOPPED') return tr('用户停止', 'Stopped by User');
  if (value === 'QUOTA_EXHAUSTED') return tr('额度耗尽', 'Quota Exhausted');
  if (value === 'BUDGET_EXHAUSTED') return tr('预算不足', 'Budget Exhausted');
  return '';
}

export function partialReasonText(reason) {
  const label = stopReasonLabel(reason);
  return label ? tr(`部分完成（${label}）`, `Partial (${label})`) : tr('部分完成', 'Partial');
}
/** 刷新后依据后端持久化的 cancelRequested/cancelRequestedAt 重建取消中间态。 */
export function restoreTaskCancelState(detail, now = Date.now()) {
  const status = detail && detail.task && detail.task.status;
  const requested = Boolean(detail && detail.cancelRequested);
  if (!requested || !canCancelTask(status)) {
    return { stopping: false, requestedAt: 0 };
  }
  const at = Number(detail && detail.cancelRequestedAt);
  return {
    stopping: true,
    requestedAt: Number.isFinite(at) && at > 0 ? at : now
  };
}

/** 把停止接口的 controlResult 映射为前端提示，避免把 ALREADY_DONE 误报为已受理。 */
export function cancelResponseNotice(response) {
  const control = String(response && response.controlResult || '').toUpperCase();
  const status = String(response && response.status || '').toUpperCase();
  if (control === 'ALREADY_DONE') return { kind: 'done', message: tr('任务已完成，无需取消', 'Task is already completed.') };
  if (control === 'ALREADY_PARTIAL') return { kind: 'partial', message: tr('任务已部分完成，无需重复取消', 'Task is already partially completed.') };
  if (control === 'NOT_RUNNING') {
    return { kind: 'idle', message: (response && response.message) || tr('任务未在运行，无需取消', 'Task is not currently running.') };
  }
  if (control === 'ALREADY_REQUESTED') {
    return { kind: 'requested', message: tr('停止请求已受理，等待当前章节完成', 'Stop already requested; waiting for current chapter.') };
  }
  if (control === 'ACCEPTED' && status === 'PARTIAL') {
    return { kind: 'partial', message: (response && response.message) || tr('排队中的任务已取消', 'Queued task cancelled.') };
  }
  return { kind: 'accepted', message: tr('已受理，将在当前章节完成后停止', 'Stop requested; will stop after the current chapter.') };
}