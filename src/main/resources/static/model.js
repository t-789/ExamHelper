import { taskStatusLabel, tr } from './i18n.js';

export const COURSE_TYPES = Object.freeze({
  HARD: '硬核核心课',
  PASS: '及格导向课',
  LOOKUP: '开卷查阅课',
  HUMANITIES: '人文/伦理讨论课'
});

export const DOCUMENT_STATUS = Object.freeze({
  OK: '已解析',
  SKIPPED: '已跳过',
  LOW_TEXT: '需 OCR',
  ERROR: '失败',
  PROCESSING: '处理中'
});

export const TASK_STATUS = Object.freeze({
  PENDING: '等待生成',
  RUNNING: '生成中',
  DONE: '已完成',
  PARTIAL: '部分完成',
  FAILED: '失败',
  UNKNOWN: '未知状态'
});

export const CHAPTER_STATE = Object.freeze({
  PENDING: '未开始',
  RUNNING: '生成中',
  DONE: '已完成',
  NOT_GENERATED: '未生成'
});

export const INDEX_STATUS = Object.freeze({
  IDLE: '未建立索引',
  RUNNING: '索引中',
  INTERRUPTED: '已中断',
  PARTIAL: '部分完成',
  DONE: '已完成',
  FAILED: '失败'
});

export const SNAPSHOT_STATUS = Object.freeze({
  SAVED: '已保存',
  STALE: '未确认保存',
  UNAVAILABLE: '不可用'
});

const INDEX_STATUS_VALUES = new Set(Object.keys(INDEX_STATUS));
const SNAPSHOT_STATUS_VALUES = new Set(Object.keys(SNAPSHOT_STATUS));

export const STOP_REASON_TEXT = Object.freeze({
  USER_STOPPED: '用户停止',
  QUOTA_EXHAUSTED: '额度耗尽',
  BUDGET_EXHAUSTED: '预算不足'
});

const TASK_STATUS_ALIASES = Object.freeze({
  PENDING: 'PENDING',
  QUEUED: 'PENDING',
  RUNNING: 'RUNNING',
  PROCESSING: 'RUNNING',
  DONE: 'DONE',
  SUCCESS: 'DONE',
  PARTIAL: 'PARTIAL',
  FAILED: 'FAILED',
  ERROR: 'FAILED'
});

export function toFiniteNonNegative(value) {
  const number = typeof value === 'number' ? value : Number(value);
  if (!Number.isFinite(number) || number <= 0) return 0;
  return number;
}

export function toFiniteInteger(value) {
  const number = Number(value);
  if (!Number.isFinite(number) || number < 0) return 0;
  return Math.floor(number);
}

export function formatNumber(value) {
  return toFiniteNonNegative(value).toLocaleString('zh-CN');
}

export function formatPercent(ratio, digits = 1) {
  const value = Number(ratio);
  if (!Number.isFinite(value)) return '—';
  return `${(value * 100).toFixed(digits)}%`;
}

export function formatDateTime(millis) {
  const value = Number(millis);
  if (!Number.isFinite(value) || value <= 0) return '—';
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return '—';
  const pad = n => String(n).padStart(2, '0');
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

export function normalizeTaskStatus(status) {
  return TASK_STATUS_ALIASES[String(status || '').toUpperCase()] || 'UNKNOWN';
}

export function isTerminalTaskStatus(status) {
  const normalized = normalizeTaskStatus(status);
  return normalized === 'DONE' || normalized === 'PARTIAL' || normalized === 'FAILED';
}

export function validateCourseName(name) {
  const value = String(name ?? '').trim();
  if (!value) return tr('请输入课程名称', 'Please enter a course name');
  if (value.length > 60) return tr('课程名称不能超过 60 个字符', 'Course name must be at most 60 characters');
  return null;
}

export function isZipFileName(name) {
  return /\.zip$/i.test(String(name ?? '').trim());
}

export function validateCourseType(type) {
  return Object.prototype.hasOwnProperty.call(COURSE_TYPES, type) ? null : tr('请选择课程类型', 'Please choose a course type');
}

export function validatePositiveInteger(value, options = {}) {
  const label = options.label || '数量';
  const max = options.max || 1000;
  const raw = String(value ?? '').trim();
  if (!raw) return `请输入${label}`;
  if (!/^\d+$/.test(raw)) return `${label}必须是正整数`;
  const number = Number(raw);
  if (number <= 0) return `${label}必须大于 0`;
  if (number > max) return `${label}不能超过 ${max}`;
  return null;
}

export function validateNonNegativeInteger(value, options = {}) {
  const label = options.label || '额度';
  const raw = String(value ?? '').trim();
  if (!raw) return `请输入${label}`;
  if (!/^\d+$/.test(raw)) return `${label}必须是非负整数`;
  if (Number(raw) > 1000000000) return `${label}超出允许范围`;
  return null;
}

export function validateUsername(value) {
  const raw = String(value ?? '').trim();
  if (!raw) return tr('请输入用户名', 'Please enter a username');
  if (!/^[a-zA-Z0-9_]{4,32}$/.test(raw)) {
    return tr('用户名需为 4–32 位字母、数字或下划线', 'Username must be 4–32 letters, digits, or underscores');
  }
  return null;
}

export function validatePassword(value, username = '') {
  const raw = String(value ?? '');
  if (!raw) return tr('请输入密码', 'Please enter a password');
  if (raw.length < 8) return tr('密码至少 8 位', 'Password must be at least 8 characters');
  if (!/[a-zA-Z]/.test(raw) || !/\d/.test(raw)) {
    return tr('密码需同时包含字母和数字', 'Password must include both letters and digits');
  }
  if (username && raw.toLowerCase() === String(username).trim().toLowerCase()) {
    return tr('密码不能与用户名相同', 'Password cannot match username');
  }
  return null;
}

export function validateLoginForm(values = {}) {
  const errors = {};
  const username = String(values.username ?? '').trim();
  if (!username) errors.username = tr('请输入用户名', 'Please enter a username');
  if (!String(values.password ?? '')) errors.password = tr('请输入密码', 'Please enter a password');
  return errors;
}

export function validateRegisterForm(values = {}) {
  const errors = {};
  const username = String(values.username ?? '').trim();
  const usernameError = validateUsername(username);
  if (usernameError) errors.username = usernameError;
  const displayName = String(values.displayName ?? '').trim();
  if (!displayName) errors.displayName = tr('请输入显示名称', 'Please enter a display name');
  else if (displayName.length > 32) {
    errors.displayName = tr('显示名称不能超过 32 个字符', 'Display name must be at most 32 characters');
  }
  const passwordError = validatePassword(values.password, username);
  if (passwordError) errors.password = passwordError;
  const confirmPassword = String(values.confirmPassword ?? '');
  if (!confirmPassword) errors.confirmPassword = tr('请再次输入密码', 'Please re-enter your password');
  else if (confirmPassword !== String(values.password ?? '')) {
    errors.confirmPassword = tr('两次输入的密码不一致', 'Passwords do not match');
  }
  return errors;
}

export function toRegisterPayload(values = {}) {
  return {
    username: String(values.username ?? '').trim(),
    password: String(values.password ?? ''),
    displayName: String(values.displayName ?? '').trim()
  };
}

export function shouldKeepAuthDraft(fieldName) {
  return String(fieldName ?? '') !== 'confirmPassword';
}

export function hasErrors(errors) {
  return Object.keys(errors || {}).length > 0;
}

export function projectTaskState(status) {
  const normalized = normalizeTaskStatus(status);
  return {
    status: normalized,
    label: taskStatusLabel(normalized),
    terminal: isTerminalTaskStatus(normalized),
    canOpenGuide: normalized === 'DONE' || normalized === 'PARTIAL'
  };
}

function chapterTitle(chapter, index) {
  const title = chapter && (chapter.title ?? chapter.chapter ?? chapter.name);
  return String(title ?? '').trim() || tr(`第 ${index + 1} 章`, `Chapter ${index + 1}`);
}

function notGeneratedLabel(stopReason) {
  const reason = String(stopReason || '').toUpperCase();
  if (reason === 'USER_STOPPED') return tr('未生成（已停止）', 'Not Generated (Stopped)');
  if (reason === 'QUOTA_EXHAUSTED') return tr('未生成（额度不足）', 'Not Generated (Quota Exhausted)');
  if (reason === 'BUDGET_EXHAUSTED') return tr('未生成（预算不足）', 'Not Generated (Budget Exhausted)');
  return tr('未生成', 'Not Generated');
}

export function projectChapters(plan, sections, taskStatus, stopReason = '', runningIndices = null) {
  const chapters = Array.isArray(plan && plan.chapters) ? plan.chapters : [];
  const list = Array.isArray(sections) ? sections : [];
  const sectionByChapter = new Map();
  const sectionByIdx = new Map();
  let hasExplicitIdx = false;
  for (const section of list) {
    if (!section) continue;
    if (section.chapter) sectionByChapter.set(String(section.chapter), section);
    if (section.idx !== undefined && section.idx !== null && Number.isFinite(Number(section.idx))) {
      hasExplicitIdx = true;
      sectionByIdx.set(Number(section.idx), section);
    }
  }
  const ordered = chapters
    .map((chapter, index) => ({
      chapter,
      index,
      idx: Number.isFinite(Number(chapter && chapter.idx)) ? Number(chapter.idx) : index,
      title: chapterTitle(chapter, index)
    }))
    .sort((a, b) => a.idx - b.idx);
  const normalizedStatus = normalizeTaskStatus(taskStatus);
  const titleCount = new Map();
  ordered.forEach(item => titleCount.set(item.title, (titleCount.get(item.title) || 0) + 1));
  const runningSet = new Set(
    Array.isArray(runningIndices)
      ? runningIndices.map(n => Number(n)).filter(Number.isFinite)
      : []
  );
  let nextPending = -1;
  const projected = ordered.map((item, order) => {
    const uniqueTitle = titleCount.get(item.title) === 1;
    const section = sectionByIdx.get(item.idx)
      || (uniqueTitle ? sectionByChapter.get(item.title) : null)
      || (!hasExplicitIdx ? list[item.idx] : null)
      || null;
    let state;
    if (section) {
      state = 'DONE';
    } else if (normalizedStatus === 'RUNNING') {
      if (runningSet.size > 0) {
        state = runningSet.has(item.idx) ? 'RUNNING' : 'PENDING';
      } else if (nextPending === -1) {
        nextPending = order;
        state = 'RUNNING';
      } else {
        state = 'PENDING';
      }
    } else {
      state = 'PENDING';
    }
    return {
      idx: item.idx,
      title: item.title,
      state,
      label: state === 'DONE' ? tr('已完成', 'Done') : state === 'RUNNING' ? tr('生成中', 'Generating') : tr('未开始', 'Pending'),
      inputTokens: section ? toFiniteNonNegative(section.inputTokens) : 0,
      outputTokens: section ? toFiniteNonNegative(section.outputTokens) : 0,
      memory: section ? String(section.memory ?? '') : ''
    };
  });
  if (normalizedStatus === 'DONE' || normalizedStatus === 'PARTIAL') {
    return projected.map(item => (item.state === 'DONE'
      ? item
      : { ...item, state: 'PENDING', label: notGeneratedLabel(stopReason) }));
  }
  if (normalizedStatus === 'FAILED') {
    return projected.map(item => (item.state === 'DONE'
      ? item
      : { ...item, state: 'PENDING', label: tr('未生成', 'Not Generated') }));
  }
  return projected;
}

export function computeTokenTotals(tokens) {
  const source = tokens || {};
  const input = toFiniteNonNegative(
    source.promptTokens ?? source.inputTokens ?? source.prompt_tokens ?? 0
  );
  const cacheHit = toFiniteNonNegative(
    source.promptCacheHitTokens ?? source.cacheHitTokens ?? source.prompt_cache_hit_tokens ?? 0
  );
  const output = toFiniteNonNegative(
    source.completionTokens ?? source.outputTokens ?? source.completion_tokens ?? 0
  );
  const calls = toFiniteNonNegative(source.calls ?? source.callCount ?? 0);
  return {
    input,
    cacheHit,
    output,
    total: input + output,
    calls,
    cacheHitRate: input > 0 ? cacheHit / input : 0
  };
}

export function savingRate(actualTokens, baselineTokens) {
  const actual = toFiniteNonNegative(actualTokens);
  const baseline = toFiniteNonNegative(baselineTokens);
  if (baseline <= 0) return null;
  return (baseline - actual) / baseline;
}

export function chapterProgress(chapters) {
  const list = Array.isArray(chapters) ? chapters : [];
  if (!list.length) return { done: 0, total: 0, ratio: 0 };
  const done = list.filter(item => item && item.state === 'DONE').length;
  return { done, total: list.length, ratio: done / list.length };
}
export function projectImportState(state) {
  const source = state || {};
  const status = String(source.status || 'IDLE').toUpperCase();
  const total = toFiniteInteger(source.total);
  const done = toFiniteInteger(source.done);
  return {
    status,
    phase: String(source.phase || status),
    message: String(source.message || ''),
    total,
    done: total > 0 ? Math.min(done, total) : done,
    ratio: total > 0 ? Math.min(1, done / total) : 0,
    terminal: status === 'DONE' || status === 'FAILED',
    failed: status === 'FAILED',
    running: status === 'RUNNING'
  };
}

export function normalizeIndexStatus(status) {
  const value = String(status || '').toUpperCase();
  return INDEX_STATUS_VALUES.has(value) ? value : 'IDLE';
}

/** 读取计数字段时保留“缺失 / 非法 / 合法”三态，避免把后端异常悄悄修正成 0。 */
function readCount(value) {
  if (value === undefined || value === null || value === '') {
    return { present: false, valid: false, value: 0 };
  }
  const number = Number(value);
  if (!Number.isFinite(number) || number < 0) {
    return { present: true, valid: false, value: 0 };
  }
  return { present: true, valid: true, value: Math.floor(number) };
}

export function projectFileProgress(source = {}) {
  const total = readCount(source.totalFiles);
  const processed = readCount(source.processedFiles);
  const failed = readCount(source.failedFiles);
  const overflow = readCount(source.currentFileOverflow);
  const flagAvailable = source.fileProgressAvailable === true;
  const processedOverflow = processed.valid && total.valid && processed.value > total.value;
  const failedOverflow = failed.present && failed.valid && total.valid && failed.value > total.value;
  const countsValid = total.present && total.valid && total.value > 0
    && processed.present && processed.valid && !processedOverflow
    && (!failed.present || (failed.valid && !failedOverflow))
    && (!overflow.present || overflow.valid);
  const available = flagAvailable && countsValid;
  return {
    available,
    totalFiles: total.value,
    processedFiles: Math.min(total.value > 0 ? total.value : processed.value, processed.value),
    failedFiles: total.value > 0 ? Math.min(total.value, failed.value) : failed.value,
    currentFileOverflow: Math.max(0, overflow.value),
    suspect: flagAvailable && !countsValid
  };
}

export function indexGateMessage(state) {
  const status = normalizeIndexStatus(state && state.status);
  if (status === 'RUNNING') return tr('索引正在处理中，请等待完成后再生成复习资料。', 'Indexing is in progress. Please wait until it finishes before generating.');
  if (status === 'PARTIAL') return tr('索引未完整完成，请继续或重新索引后再生成复习资料。', 'Indexing is incomplete. Please resume or re-run indexing before generating.');
  if (status === 'FAILED') return tr('上次索引失败，请重新索引后再生成复习资料。', 'The previous indexing run failed. Please re-index before generating.');
  if (status === 'DONE') return '';
  return tr('当前课程尚未建立索引，请先在课程页完成索引后再生成复习资料。', 'This course has not been indexed yet. Please build the index first.');
}

export function projectIndexState(state) {
  const source = state || {};
  const status = normalizeIndexStatus(source.status);
  const totalInfo = readCount(source.total);
  const processedInfo = readCount(source.processed);
  const runProcessedInfo = readCount(source.runProcessed);
  const total = totalInfo.value;
  const processed = Math.min(total, processedInfo.value);
  const runProcessed = Math.min(total, runProcessedInfo.value);
  const skipped = toFiniteInteger(source.skipped);
  const promptTokens = toFiniteNonNegative(
    source.promptTokens ?? source.prompt_tokens ?? 0
  );
  const completionTokens = toFiniteNonNegative(
    source.completionTokens ?? source.completion_tokens ?? 0
  );
  const snapshotValue = String(source.snapshotStatus || 'SAVED').toUpperCase();
  const snapshotStatus = SNAPSHOT_STATUS_VALUES.has(snapshotValue) ? snapshotValue : 'UNAVAILABLE';
  const fileProgress = projectFileProgress(source);
  const mapComplete = Boolean(source.mapComplete);
  const currentFiles = Array.isArray(source.currentFiles)
    ? source.currentFiles.filter(Boolean).map(String).slice(0, 3)
    : [];
  const stopReasonValue = String(source.stopReason || '').toUpperCase();
  return {
    jobId: source.jobId ? String(source.jobId) : '',
    runId: source.runId ? String(source.runId) : '',
    status,
    statusLabel: INDEX_STATUS[status],
    phase: String(source.phase || status),
    total,
    processed,
    runProcessed,
    skipped,
    failed: toFiniteInteger(source.failed),
    ratio: total > 0 ? Math.min(1, processed / total) : 0,
    countsClamped: (processedInfo.present && (!processedInfo.valid || processedInfo.value > total))
      || (totalInfo.present && !totalInfo.valid)
      || (runProcessedInfo.present && (!runProcessedInfo.valid || runProcessedInfo.value > total)),
    promptTokens,
    completionTokens,
    hasTokenUsage: promptTokens > 0 || completionTokens > 0,
    mapVersion: toFiniteInteger(source.mapVersion),
    mapComplete,
    mapCompleteAnomaly: status === 'DONE' && !mapComplete,
    currentFiles,
    currentFileOverflow: fileProgress.currentFileOverflow,
    fileProgress,
    totalFiles: fileProgress.totalFiles,
    processedFiles: fileProgress.processedFiles,
    failedFiles: fileProgress.failedFiles,
    fileProgressAvailable: fileProgress.available,
    batchIndex: toFiniteInteger(source.batchIndex),
    batchCount: toFiniteInteger(source.batchCount),
    elapsedMs: toFiniteInteger(source.elapsedMs),
    stopRequested: Boolean(source.stopRequested),
    stopReason: stopReasonValue,
    snapshotStatus,
    snapshotSaved: snapshotStatus === 'SAVED',
    snapshotRevision: toFiniteInteger(source.snapshotRevision),
    snapshotSavedAt: toFiniteInteger(source.snapshotSavedAt),
    lastError: source.lastError ? String(source.lastError) : '',
    terminal: status === 'DONE' || status === 'FAILED' || status === 'PARTIAL',
    failedStatus: status === 'FAILED',
    partial: status === 'PARTIAL',
    interrupted: status === 'INTERRUPTED',
    running: status === 'RUNNING',
    canResume: status === 'INTERRUPTED' || status === 'PARTIAL',
    executionActive: status === 'RUNNING'
  };
}

export function shouldStopIndexPolling(state) {
  return Boolean(state && (state.terminal || state.interrupted));
}

export function indexPartialText(stopReason) {
  const reason = String(stopReason || '').toUpperCase();
  const label = reason === 'USER_STOPPED' ? tr('用户停止', 'Stopped by User')
    : reason === 'QUOTA_EXHAUSTED' ? tr('额度耗尽', 'Quota Exhausted')
      : reason === 'BUDGET_EXHAUSTED' ? tr('预算不足', 'Budget Exhausted')
        : '';
  return label ? tr(`部分完成（${label}）`, `Partial (${label})`) : tr('部分完成', 'Partial');
}

export function indexInterruptedText(state) {
  return tr(
    `可继续索引（已完成 ${formatNumber(state && state.processed)} 个片段）`,
    `Resumable (${formatNumber(state && state.processed)} chunks completed)`
  );
}

export function indexSnapshotWarning(state) {
  if (!state || state.snapshotSaved !== false) return '';
  return tr(
    '进度未确认保存，已完成成果以系统对账为准；当前显示不代表已保存或已完成。',
    'Progress snapshot is not yet confirmed saved; completed chunks will be reconciled by the server.'
  );
}

export function indexLoadErrorText(error) {
  const status = Number(error && error.status || 0);
  const code = String(error && error.code || '').toUpperCase();
  if (status === 503 || code === 'INDEX_STATE_UNAVAILABLE') {
    return tr(
      '进度状态暂时不可用，正在按原节奏重试读取；进度未确认保存，已完成成果以系统对账为准。',
      'Index status is temporarily unavailable; retrying automatically.'
    );
  }
  return '';
}

export function indexActionErrorText(error) {
  const status = Number(error && error.status || 0);
  const code = String(error && error.code || '').toUpperCase();
  if (code === 'QUOTA_EXCEEDED') return tr('今日额度不足，暂时无法继续索引。', 'Daily quota exhausted; cannot continue indexing.');
  if (code === 'INDEX_CAPACITY_EXCEEDED') return tr('当前并行索引较多，请稍后重试。', 'Indexing queue is busy; please try again shortly.');
  if (code === 'INDEX_BUDGET_EXHAUSTED') return tr('索引预算不足，无法继续；提高预算后可继续。', 'Indexing budget exhausted.');
  if (code === 'INDEX_RUNNING') return tr('索引已在运行，正在刷新进度。', 'Indexing is already running; refreshing progress.');
  if (code === 'INDEX_STOPPING') return tr('正在停止当前批次，请稍后继续索引。', 'Stopping current batch; please wait before resuming.');
  if (code === 'COURSE_CONTENT_CHANGING') return tr('课程资料正在变更，请稍后再试。', 'Course materials are being updated; please wait.');
  if (code === 'UPLOAD_SESSION_EXPIRED' || status === 410) return tr('上传会话已失效，请重新上传。', 'Upload session expired; please upload again.');
  if (status === 429) return tr('当前并行索引较多，请稍后重试。', 'Indexing queue is busy; please try again shortly.');
  return '';
}

export function quotaSummary(quota) {
  const source = quota || {};
  const limit = toFiniteNonNegative(source.effectiveDailyLimit);
  const used = toFiniteNonNegative(source.usedToday);
  const remaining = source.remaining === undefined || source.remaining === null
    ? Math.max(0, limit - used)
    : toFiniteNonNegative(source.remaining);
  const server = source.server || {};
  const serverLimit = toFiniteNonNegative(server.dailyLimit);
  const serverUsed = toFiniteNonNegative(server.used);
  const serverRemaining = server.remaining === undefined || server.remaining === null
    ? Math.max(0, serverLimit - serverUsed)
    : toFiniteNonNegative(server.remaining);
  return {
    date: source.date ? String(source.date) : '',
    limit,
    used,
    remaining,
    ratio: limit > 0 ? Math.min(1, used / limit) : 0,
    available: limit > 0 || used > 0 || remaining > 0,
    server: {
      date: server.date ? String(server.date) : '',
      limit: serverLimit,
      used: serverUsed,
      remaining: serverRemaining,
      ratio: serverLimit > 0 ? Math.min(1, serverUsed / serverLimit) : 0,
      available: serverLimit > 0 || serverUsed > 0 || serverRemaining > 0
    }
  };
}

export function normalizeGenerateRequest(text) {
  return String(text ?? '').trim() || '生成完整复习提纲';
}

export function isRunningTaskStatus(status) {
  const normalized = normalizeTaskStatus(status);
  return normalized === 'PENDING' || normalized === 'RUNNING';
}