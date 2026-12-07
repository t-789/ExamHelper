import { h, replaceChildren, toast } from '../../components/feedback.js';
import { confirmAction } from '../../components/confirm-dialog.js';
import { friendlyError } from '../../components/errors.js';
import { indexGateMessage } from '../../model.js';

const DEPTH_OPTIONS = [
  { value: 'brief', label: '速览（要点速查）' },
  { value: 'standard', label: '标准（提纲 + 方法）' },
  { value: 'deep', label: '详解（推导与例题）' }
];

export const MAX_PRACTICE_TOTAL = 20;
export const MAX_SELF_PRACTICE_TOTAL = 5;

export function computePracticeLimit(courseType, selectedCount, bankCount) {
  const chapters = Math.max(0, Number(selectedCount) || 0);
  const bank = Math.max(0, Number(bankCount) || 0);
  const type = String(courseType || 'HARD').toUpperCase();
  if (type === 'LOOKUP') {
    return {
      bankCount: bank,
      max: 0,
      suggested: 0,
      selfMode: false,
      hint: '开卷查阅课以出处索引和概念定位为主，不配练习题'
    };
  }
  if (bank > 0) {
    const max = Math.min(MAX_PRACTICE_TOTAL, bank);
    const suggested = chapters > 0 ? Math.min(max, Math.max(1, chapters * 2)) : 0;
    const hint = bank > MAX_PRACTICE_TOTAL
      ? `已识别 ${bank} 道去重题库题，单次最多生成 ${max} 道（建议 ${suggested} 道）`
      : `已识别 ${bank} 道去重题库题，最多可生成 ${max} 道（建议 ${suggested} 道）`;
    return { bankCount: bank, max, suggested, selfMode: false, hint };
  }
  const max = chapters > 0 ? MAX_SELF_PRACTICE_TOTAL : 0;
  const suggested = chapters > 0 ? Math.min(max, chapters * 2) : 0;
  const hint = chapters > 0
    ? `未检测到题库题目，将依据讲义自编；最多 ${max} 道（建议 ${suggested} 道）`
    : '未检测到题库题目，请先选择章节';
  return { bankCount: 0, max, suggested, selfMode: true, hint };
}

const CN_DIGITS = { 一: 1, 二: 2, 三: 3, 四: 4, 五: 5, 六: 6, 七: 7, 八: 8, 九: 9, 十: 10 };

/** 从归一化章节名解析章号；3-1、第三章、chap3 均可。无章号返回 0。 */
export function chapterNumber(name) {
  const text = String(name ?? '').trim();
  if (!text) return 0;
  let match = text.match(/^第\s*([一二三四五六七八九十\d]+)\s*章/);
  if (match) return toNumber(match[1]);
  match = text.match(/^chap(\d+)/i);
  if (match) return Number(match[1]);
  match = text.match(/^(\d{1,2})\s*[-_.]\s*(\d{1,2})(?=\s|[\u4e00-\u9fa5]|$)/);
  if (match) return Number(match[1]);
  match = text.match(/^(\d{1,2})(?=[^\d-])/);
  if (match) return Number(match[1]);
  return 0;
}

function toNumber(text) {
  if (/^\d+$/.test(text)) return Number(text);
  if (text === '十') return 10;
  let value = 0;
  if (text.includes('十')) {
    const [tens, units] = text.split('十');
    value = (tens ? CN_DIGITS[tens] : 1) * 10;
    if (units) value += CN_DIGITS[units] || 0;
    return value;
  }
  return CN_DIGITS[text] || 0;
}

export function planSummary(chapters, selectedIndexes, practiceTotal) {
  const list = Array.isArray(chapters) ? chapters : [];
  const chosen = list.filter((item, index) => selectedIndexes.has(index));
  const documents = chosen.reduce((sum, item) => sum + Number(item.documents || 0), 0);
  const count = Math.max(0, Number(practiceTotal) || 0);
  const scope = chosen.length === 0 ? '未选择章节'
    : chosen.length === list.length ? '全部章节'
      : chosen.map(item => item.name).join('、');
  const practice = count > 0 ? `共 ${count} 道练习题` : '不配练习题';
  return `本次计划：${scope} · ${documents} 份可用资料 · ${practice}`;
}

export function renderGenerate(container, ctx, course, options = {}) {
  const { api, store, navigate } = ctx;
  const courseId = course.id;
  const draftKey = `generate:${courseId}`;
  const lockKey = `generate:${courseId}`;
  const chapterList = Array.isArray(options.chapters) ? options.chapters : [];
  const documents = Array.isArray(options.documents) ? options.documents : [];
  const selected = new Set(chapterList.map((_, index) => index));

  const textarea = h('textarea', {
    id: `generate-request-${courseId}`,
    placeholder: '可选：补充内容偏好，例如“多讲戴维南定理的适用条件”。范围与题量以上面的选择为准。'
  });
  textarea.value = store.getDraft(draftKey) || '';
  textarea.addEventListener('input', () => store.setDraft(draftKey, textarea.value));

  const depthSelect = h('select', { id: `generate-depth-${courseId}` },
    DEPTH_OPTIONS.map(option => h('option', { value: option.value, text: option.label })));
  depthSelect.value = 'standard';

  const practiceInput = h('input', {
    id: `generate-practice-${courseId}`,
    type: 'number',
    min: '0',
    max: String(MAX_PRACTICE_TOTAL),
    step: '1',
    value: '0'
  });
  const practiceHint = h('p', { className: 'muted small field-hint' });

  const errorHost = h('div', { className: 'generate-error', 'aria-live': 'polite' });
  const summary = h('p', { className: 'muted small' });
  const button = h('button', { type: 'button', className: 'primary', text: '生成复习指南' });

  const chapterBoxes = chapterList.map((chapter, index) => {
    const box = h('input', { type: 'checkbox' });
    box.checked = selected.has(index);
    box.addEventListener('change', () => {
      if (box.checked) selected.add(index); else selected.delete(index);
      refresh();
    });
    return h('label', { className: 'check-row' }, [
      box,
      h('span', { text: chapter.name }),
      h('span', {
        className: 'muted small',
        text: ` · ${Number(chapter.documents || 0)} 份资料`
      })
    ]);
  });

  let planned = null;
  let previewError = '';
  let previewSeq = 0;
  let previewTimer = null;
  let resolving = false;
  let knownBankCount = Math.max(0, Number(options.stats && options.stats.questionUnits) || 0);

  function currentLimit() {
    return computePracticeLimit(course.type, selected.size, knownBankCount);
  }

  function syncPracticeControl() {
    const limit = currentLimit();
    const isLookup = String(course.type || '').toUpperCase() === 'LOOKUP';
    practiceInput.max = String(limit.max);
    practiceInput.setAttribute('max', String(limit.max));
    practiceInput.disabled = isLookup;
    if (isLookup) {
      practiceInput.value = '0';
    }
    practiceHint.textContent = limit.hint;
    return limit;
  }

  function practiceTotal() {
    const raw = Number(practiceInput.value);
    return Number.isFinite(raw) ? Math.max(0, raw) : 0;
  }

  function overLimitMessage(limit) {
    const requested = practiceTotal();
    if (String(course.type || '').toUpperCase() === 'LOOKUP') return '';
    if (selected.size === 0 || requested <= limit.max) return '';
    return limit.bankCount > 0
      ? `练习题最多可生成 ${limit.max} 道（已识别 ${limit.bankCount} 道题库题，建议 ${limit.suggested} 道）。`
      : `当前未检测到题库题目，依讲义自编最多可生成 ${limit.max} 道（建议 ${limit.suggested} 道）。`;
  }

  function chosenNames() {
    return chapterList.filter((_, index) => selected.has(index)).map(chapter => chapter.name);
  }

  function body() {
    return {
      request: textarea.value.trim(),
      chapterNames: chosenNames(),
      depth: depthSelect.value,
      practiceTotal: practiceTotal()
    };
  }

  function setError(message, tone = 'error') {
    if (!message) {
      replaceChildren(errorHost, []);
      return;
    }
    replaceChildren(errorHost, h('div', {
      className: `notice notice-${tone === 'warn' ? 'warn' : 'error'}`,
      role: tone === 'warn' ? 'status' : 'alert'
    }, [
      h('strong', { text: tone === 'warn' ? '请先修正计划' : '计划校验失败' }),
      h('p', { className: 'notice-message', text: message })
    ]));
  }

  function renderPlan(plan) {
    if (plan && plan.practiceLimit && Number.isFinite(Number(plan.practiceLimit.bankCount))) {
      knownBankCount = Math.max(0, Number(plan.practiceLimit.bankCount));
      syncPracticeControl();
    }
    const names = (plan.chapters || []).map(item => item.chapter);
    const documents = chapterList
      .filter(chapter => names.includes(chapter.name))
      .reduce((sum, chapter) => sum + Number(chapter.documents || 0), 0);
    const total = Number(plan.practiceTotal || 0);
    const conflicts = Array.isArray(plan.conflicts) ? plan.conflicts : [];
    const missing = Array.isArray(plan.missing) ? plan.missing : [];
    let text = `本次计划：${names.length ? names.join('、') : '未选择章节'}`
      + ` · ${documents} 份可用资料`
      + ` · ${total > 0 ? `共 ${total} 道练习题` : '不配练习题'}`;
    if (missing.length) {
      text += ` · ${missing.length} 份资料不可用`;
    }
    summary.textContent = text;
    if (conflicts.length) {
      setError(conflicts.join('；'), 'warn');
    } else {
      setError('');
    }
    button.disabled = selected.size === 0 || conflicts.length > 0 || resolving;
  }

  async function previewNow() {
    const limit = syncPracticeControl();
    if (selected.size === 0 || chapterList.length === 0) {
      planned = null;
      summary.textContent = '请至少选择一个章节';
      button.disabled = true;
      return null;
    }
    const limitMsg = overLimitMessage(limit);
    if (limitMsg) {
      previewSeq += 1;
      planned = null;
      previewError = limitMsg;
      summary.textContent = '题量超出上限';
      setError(limitMsg, 'warn');
      button.disabled = true;
      return null;
    }
    const seq = ++previewSeq;
    resolving = true;
    button.disabled = true;
    summary.textContent = '正在核对计划…';
    try {
      const plan = await api.post(`/api/courses/${courseId}/plan/preview`, body());
      if (seq !== previewSeq) return null;
      planned = plan;
      previewError = '';
      renderPlan(plan);
      return plan;
    } catch (error) {
      if (seq !== previewSeq) return null;
      planned = null;
      previewError = friendlyError(error, { title: '计划校验失败' }).message;
      summary.textContent = '计划校验未通过';
      setError(previewError);
      return null;
    } finally {
      if (seq === previewSeq) {
        resolving = false;
        button.disabled = selected.size === 0 || !planned
          || (planned.conflicts || []).length > 0;
      }
    }
  }

  function refresh() {
    const limit = syncPracticeControl();
    const limitMsg = overLimitMessage(limit);
    if (limitMsg) {
      if (previewTimer) clearTimeout(previewTimer);
      previewTimer = null;
      planned = null;
      previewError = limitMsg;
      summary.textContent = '题量超出上限';
      setError(limitMsg, 'warn');
      button.disabled = true;
      return;
    }
    if (previewError) {
      previewError = '';
      setError('');
    }
    if (!planned && !previewError) {
      summary.textContent = planSummary(chapterList, selected, practiceTotal());
    }
    if (documents.length) {
      // 不可用资料由后端预览返回，这里只保留本地兜底判断
    }
    if (previewTimer) clearTimeout(previewTimer);
    previewTimer = setTimeout(previewNow, 400);
  }

  practiceInput.addEventListener('input', refresh);
  depthSelect.addEventListener('change', refresh);
  textarea.addEventListener('input', refresh);

  async function submit() {
    if (previewTimer) {
      clearTimeout(previewTimer);
      previewTimer = null;
    }
    const indexState = options.indexState;
    if (indexState && indexState.status !== 'DONE') {
      await confirmAction({
        title: '请先完成索引',
        message: indexGateMessage(indexState),
        confirmLabel: '知道了',
        cancelLabel: null
      });
      return;
    }
    if (selected.size === 0) {
      setError('请至少选择一个章节；章节决定本次生成范围。');
      return;
    }
    const plan = await previewNow();
    if (!plan) return;
    if ((plan.conflicts || []).length > 0) {
      renderPlan(plan);
      return;
    }
    if (!store.acquire(lockKey)) return;
    button.disabled = true;
    button.textContent = '正在创建任务…';
    setError('');
    try {
      const task = await api.post(`/api/courses/${courseId}/tasks`, body());
      store.clearDraft(draftKey);
      toast('任务已创建，正在按章生成');
      if (typeof options.onCreated === 'function') options.onCreated(task);
      else navigate('task', { params: { id: task.id } });
    } catch (error) {
      const info = friendlyError(error, { title: '生成任务创建失败' });
      setError(info.message);
    } finally {
      store.release(lockKey);
      button.disabled = selected.size === 0;
      button.textContent = '生成复习指南';
    }
  }

  button.addEventListener('click', submit);
  refresh();

  replaceChildren(container, [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: '生成复习资料' })
    ]),
    h('p', { className: 'muted small', text: '选择章节、内容深度和练习题数量；补充说明可填写内容偏好。' }),
    h('div', { className: 'field' }, [
      h('label', { className: 'small muted', text: '章节（可多选；与执行目录一致，已排除试卷/作业）' }),
      chapterList.length
        ? h('div', { className: 'check-list' }, chapterBoxes)
        : h('p', { className: 'muted small', text: '索引完成后会列出可选章节。' })
    ]),
    h('div', { className: 'field' }, [
      h('label', { className: 'small muted', text: '内容深度' }),
      depthSelect
    ]),
    h('div', { className: 'field' }, [
      h('label', { className: 'small muted', text: '练习题总题量（0 表示不配题）' }),
      practiceInput,
      practiceHint
    ]),
    h('div', { className: 'field' }, [
      h('label', { className: 'small muted', text: '补充说明（可选，仅内容偏好）' }),
      textarea
    ]),
    summary,
    errorHost,
    button
  ]);
}
