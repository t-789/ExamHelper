export const COURSE_TYPES = Object.freeze({
  HARD: '硬核核心课',
  PASS: '及格导向课',
  LOOKUP: '开卷查阅课'
});

export const DOCUMENT_STATUS = Object.freeze({
  OK: '已解析',
  SKIPPED: '已跳过',
  LOW_TEXT: '需 OCR',
  ERROR: '失败',
  PROCESSING: '处理中'
});

export const TASK_STATUS = Object.freeze({
  PENDING: '排队中',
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
  if (!value) return '请输入课程名称';
  if (value.length > 60) return '课程名称不能超过 60 个字符';
  return null;
}

export function isZipFileName(name) {
  return /\.zip$/i.test(String(name ?? '').trim());
}

export function validateCourseType(type) {
  return Object.prototype.hasOwnProperty.call(COURSE_TYPES, type) ? null : '请选择课程类型';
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
  if (!raw) return '请输入用户名';
  if (!/^[a-zA-Z0-9_]{4,32}$/.test(raw)) return '用户名需为 4–32 位字母、数字或下划线';
  return null;
}

export function validatePassword(value, username = '') {
  const raw = String(value ?? '');
  if (!raw) return '请输入密码';
  if (raw.length < 8) return '密码至少 8 位';
  if (!/[a-zA-Z]/.test(raw) || !/\d/.test(raw)) return '密码需同时包含字母和数字';
  if (username && raw.toLowerCase() === String(username).trim().toLowerCase()) return '密码不能与用户名相同';
  return null;
}

export function validateLoginForm(values = {}) {
  const errors = {};
  const username = String(values.username ?? '').trim();
  if (!username) errors.username = '请输入用户名';
  if (!String(values.password ?? '')) errors.password = '请输入密码';
  return errors;
}

export function validateRegisterForm(values = {}) {
  const errors = {};
  const username = String(values.username ?? '').trim();
  const usernameError = validateUsername(username);
  if (usernameError) errors.username = usernameError;
  const displayName = String(values.displayName ?? '').trim();
  if (!displayName) errors.displayName = '请输入显示名称';
  else if (displayName.length > 32) errors.displayName = '显示名称不能超过 32 个字符';
  const passwordError = validatePassword(values.password, username);
  if (passwordError) errors.password = passwordError;
  const confirmPassword = String(values.confirmPassword ?? '');
  if (!confirmPassword) errors.confirmPassword = '请再次输入密码';
  else if (confirmPassword !== String(values.password ?? '')) {
    errors.confirmPassword = '两次输入的密码不一致';
  }
  const inviteCode = String(values.inviteCode ?? '').trim();
  if (!inviteCode) errors.inviteCode = '请输入邀请码';
  else if (inviteCode.length !== 8) errors.inviteCode = '邀请码应为 8 位';
  return errors;
}

export function toRegisterPayload(values = {}) {
  return {
    username: String(values.username ?? '').trim(),
    password: String(values.password ?? ''),
    displayName: String(values.displayName ?? '').trim(),
    inviteCode: String(values.inviteCode ?? '').trim().toUpperCase()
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
    label: TASK_STATUS[normalized],
    terminal: isTerminalTaskStatus(normalized),
    canOpenGuide: normalized === 'DONE' || normalized === 'PARTIAL'
  };
}

function chapterTitle(chapter, index) {
  const title = chapter && (chapter.title ?? chapter.chapter ?? chapter.name);
  return String(title ?? '').trim() || `第 ${index + 1} 章`;
}

function notGeneratedLabel(stopReason) {
  const reason = String(stopReason || '').toUpperCase();
  if (reason === 'USER_STOPPED') return '未生成（已停止）';
  if (reason === 'QUOTA_EXHAUSTED') return '未生成（额度不足）';
  if (reason === 'BUDGET_EXHAUSTED') return '未生成（预算不足）';
  return '未生成';
}

export function projectChapters(plan, sections, taskStatus, stopReason = '') {
  const chapters = Array.isArray(plan && plan.chapters) ? plan.chapters : [];
  const list = Array.isArray(sections) ? sections : [];
  const sectionByChapter = new Map();
  for (const section of list) {
    if (section && section.chapter) sectionByChapter.set(String(section.chapter), section);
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
  let nextPending = -1;
  const projected = ordered.map((item, order) => {
    const uniqueTitle = titleCount.get(item.title) === 1;
    const section = (uniqueTitle ? sectionByChapter.get(item.title) : null) || list[item.idx] || null;
    let state;
    if (section) {
      state = 'DONE';
    } else if (normalizedStatus === 'RUNNING' && nextPending === -1) {
      nextPending = order;
      state = 'RUNNING';
    } else {
      state = 'PENDING';
    }
    return {
      idx: item.idx,
      title: item.title,
      state,
      label: state === 'DONE' ? '已完成' : state === 'RUNNING' ? '生成中' : '未开始',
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
      : { ...item, state: 'PENDING', label: '未生成' }));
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

export function projectIndexState(state) {
  const source = state || {};
  const status = String(source.status || 'IDLE').toUpperCase();
  const total = toFiniteInteger(source.total);
  const processed = Math.min(total, toFiniteInteger(source.processed));
  const runProcessed = toFiniteInteger(source.runProcessed);
  const skipped = toFiniteInteger(source.skipped);
  const promptTokens = toFiniteNonNegative(
    source.promptTokens ?? source.prompt_tokens ?? 0
  );
  const completionTokens = toFiniteNonNegative(
    source.completionTokens ?? source.completion_tokens ?? 0
  );
  return {
    status,
    phase: String(source.phase || status),
    total,
    processed,
    runProcessed,
    skipped,
    failed: toFiniteInteger(source.failed),
    ratio: total > 0 ? Math.min(1, processed / total) : 0,
    promptTokens,
    completionTokens,
    hasTokenUsage: promptTokens > 0 || completionTokens > 0,
    mapVersion: toFiniteInteger(source.mapVersion),
    mapComplete: Boolean(source.mapComplete),
    currentFiles: Array.isArray(source.currentFiles)
      ? source.currentFiles.filter(Boolean).map(String).slice(0, 3)
      : [],
    batchIndex: toFiniteInteger(source.batchIndex),
    batchCount: toFiniteInteger(source.batchCount),
    elapsedMs: toFiniteInteger(source.elapsedMs),
    stopRequested: Boolean(source.stopRequested),
    stopReason: source.stopReason ? String(source.stopReason) : '',
    terminal: status === 'DONE' || status === 'FAILED' || status === 'PARTIAL',
    failedStatus: status === 'FAILED',
    partial: status === 'PARTIAL',
    running: status === 'RUNNING'
  };
}

export function quotaSummary(quota) {
  const source = quota || {};
  const limit = toFiniteNonNegative(source.effectiveDailyLimit);
  const used = toFiniteNonNegative(source.usedToday);
  const remaining = source.remaining === undefined || source.remaining === null
    ? Math.max(0, limit - used)
    : toFiniteNonNegative(source.remaining);
  return {
    date: source.date ? String(source.date) : '',
    limit,
    used,
    remaining,
    ratio: limit > 0 ? Math.min(1, used / limit) : 0,
    available: limit > 0 || used > 0 || remaining > 0
  };
}

export function normalizeGenerateRequest(text) {
  return String(text ?? '').trim() || '生成完整复习提纲';
}

export function isRunningTaskStatus(status) {
  const normalized = normalizeTaskStatus(status);
  return normalized === 'PENDING' || normalized === 'RUNNING';
}