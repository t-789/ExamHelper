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

export const FILE_FALLBACK_TEXT = '按批次处理中';

function fileListText(state = {}) {
  const files = Array.isArray(state.currentFiles)
    ? state.currentFiles.filter(Boolean).map(String).slice(0, 3)
    : [];
  const overflow = Math.max(0, Number(state.currentFileOverflow) || 0);
  if (!files.length) return '';
  return `${files.join('、')}${overflow > 0 ? ` 等 ${overflow} 个文件` : ''}`;
}

/**
 * 文件级文字与计数。只输出文字，不生成任何文件级图形进度条；
 * 文件计数不可用时回退为“按批次处理中”，片段进度仍独立展示。
 */
export function describeFileProgress(state = {}) {
  const available = state.fileProgressAvailable === true;
  const terminal = Boolean(state.terminal);
  const interrupted = Boolean(state.interrupted);
  const totalFiles = Math.max(0, Number(state.totalFiles) || 0);
  const processedFiles = Math.min(totalFiles, Math.max(0, Number(state.processedFiles) || 0));
  const failedFiles = Math.min(totalFiles || Infinity, Math.max(0, Number(state.failedFiles) || 0));
  const files = fileListText(state);

  if (!available) {
    return {
      available: false,
      text: terminal ? '按批次处理' : FILE_FALLBACK_TEXT
    };
  }
  if (interrupted) {
    return {
      available: true,
      text: files ? `上次处理到：${files}` : '上次处理到：当前批次'
    };
  }
  if (terminal) {
    const parts = [`已处理 ${processedFiles}/${totalFiles} 个文件`];
    if (processedFiles < totalFiles) parts.push(`剩余 ${totalFiles - processedFiles} 个`);
    if (failedFiles > 0) parts.push(`其中 ${failedFiles} 个文件部分批次回退规则摘要`);
    return { available: true, text: parts.join('，') };
  }
  return {
    available: true,
    text: files
      ? `正在处理 ${files}（${processedFiles}/${totalFiles} 个文件）`
      : `正在处理当前批次（${processedFiles}/${totalFiles} 个文件）`
  };
}

/** 片段显示值每秒向目标推进 1，保证用户看到 1→2→3 的连续变化，不超前于后端。 */
export function nextDisplayProcessed(current, target) {
  const from = Math.max(0, Number(current) || 0);
  const to = Math.max(0, Number(target) || 0);
  if (from >= to) return to;
  return Math.min(to, from + 1);
}

/** ETA 锚点递减：仅在收到新进度时重置锚点，两次刷新之间每秒减 1，最低 1 秒。 */
export function tickEta(anchorSeconds, anchorAtMs, nowMs) {
  if (anchorSeconds === null || anchorSeconds === undefined
      || !Number.isFinite(Number(anchorSeconds))) {
    return null;
  }
  const seconds = Math.max(1, Math.round(Number(anchorSeconds)));
  const at = Number(anchorAtMs);
  const now = Number(nowMs);
  if (!Number.isFinite(at) || !Number.isFinite(now)) return seconds;
  const elapsed = Math.max(0, Math.floor((now - at) / 1000));
  return Math.max(1, seconds - elapsed);
}

function anchorFor(view, state, clock) {
  if (!state || !state.running || view.etaMs === null) return null;
  return { seconds: Math.max(1, Math.ceil(view.etaMs / 1000)), at: clock() };
}

/**
 * 集成本地平滑与 ETA 锚点的状态机。runId 变化时必须清空旧锚点与平滑计数，
 * 否则续跑会把上次运行的 ETA/显示值带到本次运行。
 */
export function createProgressDisplay(clock = () => Date.now()) {
  let runId = '';
  let initialized = false;
  let processed = 0;
  let target = 0;
  let etaAnchor = null;

  function reset(state, view) {
    runId = String(state && state.runId || '');
    initialized = true;
    processed = view.processed;
    target = view.processed;
    etaAnchor = anchorFor(view, state, clock);
  }

  function adopt(state, view) {
    const nextRunId = String(state && state.runId || '');
    if (!initialized || nextRunId !== runId) {
      const runChanged = initialized;
      reset(state, view);
      return { runChanged, processed, target, etaAnchor };
    }
    const running = Boolean(state && state.running);
    if (view.processed !== target) {
      target = view.processed;
      etaAnchor = anchorFor(view, state, clock);
    }
    if (processed > view.processed) processed = view.processed;
    const phase = String(state && state.phase || '').toUpperCase();
    const chunkPhase = running && (phase === '' || phase === 'CHUNK_INDEX'
      || phase === 'INDEXING' || phase === 'SUMMARIZE');
    if (!chunkPhase || !running) processed = view.processed;
    if (!running) etaAnchor = null;
    return { runChanged: false, processed, target, etaAnchor };
  }

  function tick(view) {
    processed = nextDisplayProcessed(processed, view.processed);
    return processed;
  }

  return {
    adopt,
    tick,
    runId: () => runId,
    processed: () => processed,
    target: () => target,
    etaAnchor: () => etaAnchor
  };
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
  const fileProgress = describeFileProgress(state);
  return {
    total,
    processed,
    runProcessed,
    remaining,
    percent,
    files,
    fileProgress,
    fileText: fileProgress.text,
    elapsedLabel: formatUsed(elapsedMs),
    etaMs,
    etaLabel: etaMs === null ? '估算中' : formatEta(etaMs),
    stage: stageLabel(state.phase)
  };
}