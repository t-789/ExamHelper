export const STAGE_LABELS = Object.freeze({
  CHUNK_INDEX: '片段索引',
  INDEXING: '片段索引',
  SUMMARIZE: '片段索引',
  KNOWLEDGE_MAP: '构建知识地图',
  EXAM_BLUEPRINT: '生成考试蓝图',
  STOPPED: '已停止'
});

function nonNegative(value) {
  const number = Number(value);
  if (!Number.isFinite(number) || number <= 0) return 0;
  return number;
}

export function estimateRemaining(progress = {}) {
  const elapsedMs = nonNegative(progress.elapsedMs);
  const runProcessed = nonNegative(progress.runProcessed);
  const total = nonNegative(progress.total);
  const processed = Math.min(total, nonNegative(progress.processed));
  const remaining = Math.max(0, total - processed);
  if (elapsedMs <= 0 || runProcessed <= 0 || total <= 0 || remaining <= 0) {
    return null;
  }
  return Math.round((elapsedMs / runProcessed) * remaining);
}

export function formatUsed(milliseconds) {
  const ms = nonNegative(milliseconds);
  if (ms <= 0) return '—';
  const seconds = Math.floor(ms / 1000);
  if (seconds < 60) return `${Math.max(1, seconds)} 秒`;
  if (seconds < 3600) {
    const minutes = Math.floor(seconds / 60);
    const rest = seconds % 60;
    return rest > 0 ? `${minutes} 分 ${rest} 秒` : `${minutes} 分钟`;
  }
  const hours = Math.floor(seconds / 3600);
  const minutes = Math.round((seconds % 3600) / 60);
  return minutes > 0 ? `${hours} 小时 ${minutes} 分钟` : `${hours} 小时`;
}

export function formatEta(milliseconds) {
  if (milliseconds === null || milliseconds === undefined || !Number.isFinite(Number(milliseconds))) {
    return '估算中';
  }
  const seconds = Math.max(1, Math.round(Number(milliseconds) / 1000));
  if (seconds < 60) return `约 ${seconds} 秒`;
  if (seconds < 3600) {
    const minutes = Math.floor(seconds / 60);
    const rest = seconds % 60;
    return rest > 0 ? `约 ${minutes} 分 ${rest} 秒` : `约 ${minutes} 分钟`;
  }
  const hours = Math.floor(seconds / 3600);
  const minutes = Math.round((seconds % 3600) / 60);
  return minutes > 0 ? `约 ${hours} 小时 ${minutes} 分钟` : `约 ${hours} 小时`;
}

export function stageLabel(phase) {
  return STAGE_LABELS[String(phase || '').toUpperCase()] || '';
}

export function progressView(state = {}) {
  const total = Math.max(0, Number(state.total) || 0);
  const processed = Math.min(total, Math.max(0, Number(state.processed) || 0));
  const runProcessed = Math.max(0, Number(state.runProcessed) || 0);
  const elapsedMs = Math.max(0, Number(state.elapsedMs) || 0);
  const remaining = Math.max(0, total - processed);
  const percent = total > 0 ? Math.floor((processed / total) * 100) : 0;
  const files = Array.isArray(state.currentFiles)
    ? state.currentFiles.filter(Boolean).map(String).slice(0, 3)
    : [];
  const etaMs = estimateRemaining({ elapsedMs, runProcessed, total, processed });
  return {
    total,
    processed,
    runProcessed,
    remaining,
    percent,
    files,
    elapsedLabel: formatUsed(elapsedMs),
    etaMs,
    etaLabel: etaMs === null ? '估算中' : formatEta(etaMs),
    stage: stageLabel(state.phase)
  };
}