import { h } from '../../components/feedback.js';
import { tr } from '../../i18n.js';

const STORAGE_PREFIX = 'examhelper:mastery:';

export function masteryStorageKey(taskId) {
  return `${STORAGE_PREFIX}${encodeURIComponent(String(taskId || 'default'))}`;
}

function defaultStorage() {
  try {
    return typeof localStorage !== 'undefined' ? localStorage : null;
  } catch (error) {
    return null;
  }
}

export function loadMasteredSet(taskId, storage = defaultStorage()) {
  const result = new Set();
  if (!storage || typeof storage.getItem !== 'function') return result;
  try {
    const raw = storage.getItem(masteryStorageKey(taskId));
    if (!raw) return result;
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) return result;
    parsed.forEach(item => {
      const idx = Number(item);
      if (Number.isInteger(idx) && idx >= 0) result.add(idx);
    });
  } catch (error) {
    return result;
  }
  return result;
}

export function saveMasteredSet(taskId, masteredSet, storage = defaultStorage()) {
  if (!storage || typeof storage.setItem !== 'function') return false;
  try {
    const list = Array.from(masteredSet || [])
      .filter(idx => Number.isInteger(idx) && idx >= 0)
      .sort((a, b) => a - b);
    storage.setItem(masteryStorageKey(taskId), JSON.stringify(list));
    return true;
  } catch (error) {
    return false;
  }
}

export function masteryStats(total, masteredSet) {
  const countTotal = Math.max(0, Number(total) || 0);
  if (!countTotal) return { mastered: 0, total: 0, remaining: 0 };
  let mastered = 0;
  if (masteredSet instanceof Set) {
    masteredSet.forEach(idx => {
      if (Number.isInteger(idx) && idx >= 0 && idx < countTotal) mastered += 1;
    });
  }
  return {
    mastered,
    total: countTotal,
    remaining: Math.max(0, countTotal - mastered)
  };
}

function syncTopicVisual(topic, button, done) {
  if (!topic || !button) return;
  topic.classList.toggle('mastered', done);
  button.classList.toggle('done', done);
  button.textContent = done ? tr('✓ 已掌握', '✓ Mastered') : tr('待复习', 'To Review');
  button.setAttribute('aria-pressed', done ? 'true' : 'false');
}

export function decorateGuideTopics(shadow, options = {}) {
  if (!shadow || typeof shadow.querySelectorAll !== 'function') return [];
  const masteredSet = options.masteredSet instanceof Set ? options.masteredSet : new Set();
  const isSelfTest = typeof options.isSelfTest === 'function' ? options.isSelfTest : () => false;
  const onToggle = typeof options.onToggle === 'function' ? options.onToggle : () => {};
  const topics = Array.from(shadow.querySelectorAll('main .topic'));

  topics.forEach((topic, idx) => {
    topic.setAttribute('data-topic-idx', String(idx));
    const h3 = typeof topic.querySelector === 'function' ? topic.querySelector('h3') : null;
    const head = h('div', { className: 'topic-head' });
    if (h3 && typeof topic.insertBefore === 'function') {
      topic.insertBefore(head, h3);
      head.appendChild(h3);
    } else if (typeof topic.insertBefore === 'function') {
      topic.insertBefore(head, topic.firstChild || null);
    } else {
      topic.appendChild(head);
    }

    const button = h('button', {
      type: 'button',
      className: 'topic-check',
      'aria-label': tr('标记知识点掌握状态', 'Toggle topic mastery')
    });
    syncTopicVisual(topic, button, masteredSet.has(idx));
    button.addEventListener('click', event => {
      if (event && typeof event.stopPropagation === 'function') event.stopPropagation();
      const next = !masteredSet.has(idx);
      if (next) masteredSet.add(idx);
      else masteredSet.delete(idx);
      syncTopicVisual(topic, button, next);
      onToggle(idx, next);
    });
    head.appendChild(button);

    const hint = h('p', {
      className: 'self-test-hint',
      text: tr('自测模式：点击卡片显示要点内容', 'Active Recall: click card to reveal key points')
    });
    if (typeof head.insertAdjacentElement === 'function') {
      head.insertAdjacentElement('afterend', hint);
    } else {
      topic.appendChild(hint);
    }

    topic.addEventListener('click', event => {
      if (!isSelfTest()) return;
      const target = event && event.target;
      if (target && typeof target.closest === 'function' && target.closest('a,button,summary,details')) {
        return;
      }
      topic.classList.toggle('revealed');
    });
  });

  return topics;
}

export function applySelfTestMode(shadow, enabled) {
  if (!shadow) return;
  const active = Boolean(enabled);
  const main = typeof shadow.querySelector === 'function' ? shadow.querySelector('main') : null;
  if (main && main.classList) {
    main.classList.toggle('self-test-mode', active);
  }
  if (!active && typeof shadow.querySelectorAll === 'function') {
    Array.from(shadow.querySelectorAll('main .topic.revealed')).forEach(topic => {
      topic.classList.remove('revealed');
    });
  }
  if (typeof shadow.querySelectorAll === 'function') {
    Array.from(shadow.querySelectorAll('details.practice-solution')).forEach(details => {
      details.open = !active;
      if (!active && typeof details.setAttribute === 'function') details.setAttribute('open', '');
      else if (active && typeof details.removeAttribute === 'function') details.removeAttribute('open');
    });
  }
}
