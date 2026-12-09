const STORAGE_KEY = 'examhelper:lang';

function defaultStorage() {
  try {
    return typeof localStorage !== 'undefined' ? localStorage : null;
  } catch (error) {
    return null;
  }
}

function readInitialLang() {
  const storage = defaultStorage();
  if (!storage || typeof storage.getItem !== 'function') return 'zh';
  try {
    const saved = String(storage.getItem(STORAGE_KEY) || '').trim().toLowerCase();
    return saved === 'en' ? 'en' : 'zh';
  } catch (error) {
    return 'zh';
  }
}

let currentLang = readInitialLang();
const listeners = new Set();

export function normalizeLang(lang) {
  return String(lang || '').trim().toLowerCase() === 'en' ? 'en' : 'zh';
}

export function getLang() {
  return currentLang;
}

export function isEn() {
  return currentLang === 'en';
}

export function setLang(lang, storage = defaultStorage()) {
  const next = normalizeLang(lang);
  const changed = next !== currentLang;
  currentLang = next;
  if (storage && typeof storage.setItem === 'function') {
    try {
      storage.setItem(STORAGE_KEY, next);
    } catch (error) {
      // ignore storage failures in private mode
    }
  }
  applyDocumentLang();
  if (changed) {
    listeners.forEach(listener => listener(next));
  }
  return next;
}

export function toggleLang(storage = defaultStorage()) {
  return setLang(currentLang === 'en' ? 'zh' : 'en', storage);
}

export function onLangChange(listener) {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

export function applyDocumentLang(doc = typeof document !== 'undefined' ? document : null) {
  if (!doc) return;
  if (doc.documentElement && typeof doc.documentElement.setAttribute === 'function') {
    doc.documentElement.setAttribute('lang', currentLang === 'en' ? 'en' : 'zh-CN');
  }
  doc.title = currentLang === 'en'
    ? 'ExamHelper · Source-Grounded Study Companion'
    : 'ExamHelper · 期末复习智能体';
}

export function tr(zh, en) {
  return currentLang === 'en' ? en : zh;
}

const COURSE_TYPE_EN = Object.freeze({
  HARD: 'Core Technical Course',
  PASS: 'Pass-Focused Course',
  LOOKUP: 'Open-Book Reference',
  HUMANITIES: 'Humanities / Ethics Seminar'
});

const COURSE_TYPE_ZH = Object.freeze({
  HARD: '硬核核心课',
  PASS: '及格导向课',
  LOOKUP: '开卷查阅课',
  HUMANITIES: '人文/伦理讨论课'
});

export function courseTypeLabel(type) {
  const key = String(type || '').toUpperCase();
  return (isEn() ? COURSE_TYPE_EN[key] : COURSE_TYPE_ZH[key]) || type || tr('未分类', 'Uncategorized');
}

const DOC_STATUS_EN = Object.freeze({
  OK: 'Parsed',
  SKIPPED: 'Skipped',
  LOW_TEXT: 'Low Text',
  ERROR: 'Failed',
  PROCESSING: 'Processing'
});

const DOC_STATUS_ZH = Object.freeze({
  OK: '已解析',
  SKIPPED: '已跳过',
  LOW_TEXT: '需 OCR',
  ERROR: '失败',
  PROCESSING: '处理中'
});

export function docStatusLabel(status) {
  const key = String(status || '').toUpperCase();
  return (isEn() ? DOC_STATUS_EN[key] : DOC_STATUS_ZH[key]) || status || '';
}

const TASK_STATUS_EN = Object.freeze({
  PENDING: 'Queued',
  RUNNING: 'Generating',
  DONE: 'Completed',
  PARTIAL: 'Partial',
  FAILED: 'Failed',
  UNKNOWN: 'Unknown'
});

const TASK_STATUS_ZH = Object.freeze({
  PENDING: '等待生成',
  RUNNING: '生成中',
  DONE: '已完成',
  PARTIAL: '部分完成',
  FAILED: '失败',
  UNKNOWN: '未知状态'
});

export function taskStatusLabel(status) {
  const key = String(status || '').toUpperCase();
  return (isEn() ? TASK_STATUS_EN[key] : TASK_STATUS_ZH[key]) || status || '';
}

const PRIORITY_EN = Object.freeze({
  必会: 'Core',
  常考: 'High-Freq',
  了解: 'Context',
  查表定位: 'Ref'
});

export function priorityLabel(priority) {
  const key = String(priority || '').trim();
  if (!isEn()) return key;
  return PRIORITY_EN[key] || key;
}
