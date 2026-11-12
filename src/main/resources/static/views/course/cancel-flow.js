export const STOP_SOFT_TIMEOUT_MS = 30000;

export function cancelButtonLabel(stopping) {
  return stopping ? '正在中断…' : '中断索引';
}

export function shouldShowSoftTimeout(options = {}) {
  const stopping = Boolean(options.stopping);
  const requestedAt = Number(options.requestedAt);
  const now = Number(options.now ?? Date.now());
  const timeout = Number.isFinite(Number(options.timeout))
    ? Number(options.timeout)
    : STOP_SOFT_TIMEOUT_MS;
  if (!stopping || !Number.isFinite(requestedAt) || requestedAt <= 0 || !Number.isFinite(now)) {
    return false;
  }
  return now - requestedAt >= timeout;
}

export function rebuildStoppingState(status, stopRequested) {
  return String(status || '').toUpperCase() === 'RUNNING' && Boolean(stopRequested);
}