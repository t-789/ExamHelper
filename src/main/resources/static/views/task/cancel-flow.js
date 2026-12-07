export function canCancelTask(status) {
  return status === 'PENDING' || status === 'RUNNING';
}

export function taskCancelLabel(stopping) {
  return stopping ? '正在取消…' : '取消生成';
}

export function stopReasonLabel(reason) {
  const value = String(reason || '').toUpperCase();
  if (value === 'USER_STOPPED') return '用户停止';
  if (value === 'QUOTA_EXHAUSTED') return '额度耗尽';
  if (value === 'BUDGET_EXHAUSTED') return '预算不足';
  return '';
}

export function partialReasonText(reason) {
  const label = stopReasonLabel(reason);
  return label ? `部分完成（${label}）` : '部分完成';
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
  if (control === 'ALREADY_DONE') return { kind: 'done', message: '任务已完成，无需取消' };
  if (control === 'ALREADY_PARTIAL') return { kind: 'partial', message: '任务已部分完成，无需重复取消' };
  if (control === 'NOT_RUNNING') {
    return { kind: 'idle', message: (response && response.message) || '任务未在运行，无需取消' };
  }
  if (control === 'ALREADY_REQUESTED') {
    return { kind: 'requested', message: '停止请求已受理，等待当前章节完成' };
  }
  if (control === 'ACCEPTED' && status === 'PARTIAL') {
    return { kind: 'partial', message: (response && response.message) || '排队中的任务已取消' };
  }
  return { kind: 'accepted', message: '已受理，将在当前章节完成后停止' };
}