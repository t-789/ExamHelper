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