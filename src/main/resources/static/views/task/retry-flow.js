export function canRetryTask(status) {
  return status === 'FAILED' || status === 'PARTIAL';
}
