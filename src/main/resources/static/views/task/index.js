import { h, replaceChildren, showError, showLoading, toast } from '../../components/feedback.js';
import { friendlyError } from '../../components/errors.js';
import { confirmAction } from '../../components/confirm-dialog.js';
import { tr } from '../../i18n.js';
import {
  computeTokenTotals,
  formatDateTime,
  formatNumber,
  isRunningTaskStatus
} from '../../model.js';
import { renderChapters } from './chapters.js';
import { renderAgentTrace } from './agent-trace.js';
import { taskStatusBadge, taskStatusNotice } from './status.js';
import { canCancelTask, cancelResponseNotice, partialReasonText, restoreTaskCancelState, taskCancelLabel } from './cancel-flow.js';
import { shouldShowSoftTimeout } from '../course/cancel-flow.js';
import { renderTokenDashboard } from '../../components/token-dashboard.js';
import { canRetryTask } from './retry-flow.js';

function tokenSummary(detail) {
  const totals = computeTokenTotals(detail.tokens || {});

  return h('div', { className: 'card token-compact' }, [
    h('h2', { text: tr('本次 token 用量', 'Current Token Usage') }),
    h('div', { className: 'stats' }, [
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(totals.input) }),
        h('div', { className: 'label', text: tr('输入 tokens', 'Prompt Tokens') })
      ]),
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(totals.cacheHit) }),
        h('div', { className: 'label', text: tr('缓存命中 tokens', 'Cache Hit Tokens') })
      ]),
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(totals.output) }),
        h('div', { className: 'label', text: tr('输出 tokens', 'Completion Tokens') })
      ]),
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(totals.total) }),
        h('div', { className: 'label', text: tr('总消耗（输入+输出）', 'Total Tokens') })
      ])
    ])
  ]);
}

function header(detail, ctx, view, onCancel, onRetry) {
  const task = detail.task || {};
  const state = task.status;
  const sections = Array.isArray(detail.sections) ? detail.sections : [];
  const canOpenGuide = state === 'DONE' || sections.length > 0;
  const actions = [];
  if (canRetryTask(state)) {
    actions.push(h('button', {
      type: 'button', className: 'primary',
      text: view.retrying ? tr('正在继续…', 'Resuming…') : tr('继续生成', 'Resume Generation'),
      disabled: !!view.retrying,
      onclick: onRetry
    }));
  }
  if (canOpenGuide) {
    actions.push(h('a', {
      className: 'button-link primary',
      href: `#/tasks/${encodeURIComponent(task.id)}/guide`,
      text: tr('预览指南', 'Open Study Guide')
    }));
  }
  if (canCancelTask(state)) {
    actions.push(h('button', {
      type: 'button',
      className: 'small danger',
      text: taskCancelLabel(view.stopping),
      disabled: view.stopping,
      onclick: onCancel
    }));
  }
  return h('div', { className: 'page-head' }, [
    h('div', {}, [
      h('div', { className: 'row' }, [
        h('a', { className: 'small', href: `#/courses/${encodeURIComponent(task.courseId)}`, text: tr('← 返回课程', '← Back to Course') }),
        taskStatusBadge(state)
      ]),
      h('h1', { text: task.request || tr('复习指南', 'Study Guide') }),
      h('p', {
        className: 'muted small',
        text: tr(
          `创建于 ${formatDateTime(task.createdAt)}${task.finishedAt ? ` · 完成于 ${formatDateTime(task.finishedAt)}` : ''}`,
          `Created ${formatDateTime(task.createdAt)}${task.finishedAt ? ` · Finished ${formatDateTime(task.finishedAt)}` : ''}`
        )
      })
    ]),
    h('div', { className: 'row' }, actions)
  ]);
}

export async function renderTask(ctx) {
  const { host, api, route, polling } = ctx;
  const taskId = route.params.id;
  showLoading(host, tr('正在加载任务…', 'Loading task…'));

  let detail;
  try {
    detail = await api.get(`/api/tasks/${encodeURIComponent(taskId)}`);
  } catch (error) {
    const info = friendlyError(error, { title: tr('任务加载失败', 'Failed to load task') });
    showError(host, error, {
      title: info.title,
      hint: info.detail || info.message,
      onRetry: () => renderTask(ctx)
    });
    return;
  }

  const view = restoreTaskCancelState(detail);
  const openMemories = new Set();
  const openPanels = new Set();
  let latest = detail;
  let lastFingerprint = '';

  function draw() {
    syncOpenDetails(host, openMemories, openPanels);
    const nextFingerprint = detailFingerprint(latest, view);
    if (nextFingerprint === lastFingerprint) return;
    lastFingerprint = nextFingerprint;
    renderDetail(ctx, latest, view, requestCancel, requestRetry, openMemories, openPanels);
  }

  async function requestRetry() {
    if (!canRetryTask(latest.task && latest.task.status) || view.retrying) return;
    view.retrying = true;
    draw();
    try {
      await api.post(`/api/tasks/${encodeURIComponent(taskId)}/retry`, {});
      toast('已继续生成，已完成章节会保留');
      await renderTask(ctx); // 重新加载状态并恢复运行中的轮询
    } catch (error) {
      view.retrying = false;
      draw();
      toast(friendlyError(error, { title: '继续生成失败' }).message);
    }
  }

  async function refreshDetail() {
    try {
      latest = await api.get(`/api/tasks/${encodeURIComponent(taskId)}`);
    } catch (error) {
      return;
    }
    if (!isRunningTaskStatus(latest.task && latest.task.status)) {
      view.stopping = false;
      view.requestedAt = 0;
    } else if (latest.cancelRequested) {
      const restored = restoreTaskCancelState(latest, view.requestedAt || Date.now());
      view.stopping = true;
      view.requestedAt = restored.requestedAt;
    }
    draw();
  }

  async function requestCancel() {
    if (!latest || !canCancelTask(latest.task && latest.task.status) || view.stopping) return;
    const isQueued = latest.task && latest.task.status === 'PENDING';
    const confirmed = await confirmAction({
      title: '确认取消生成？',
      message: isQueued
        ? '任务尚未开始生成，取消后将立即停止，之后仍可点击“继续生成”或删除。'
        : '将在当前章节完成后停止，已完成章节会保留；未生成章节标注为“未生成（已停止）”，已消耗 token 仍计入额度。',
      confirmLabel: '确认取消',
      cancelLabel: '继续生成',
      danger: true
    });
    if (!confirmed) return;
    view.stopping = true;
    view.requestedAt = Date.now();
    draw();
    try {
      const response = await ctx.api.post(`/api/tasks/${encodeURIComponent(taskId)}/cancel`, {});
      const notice = cancelResponseNotice(response);
      if (notice.kind === 'done' || notice.kind === 'partial' || notice.kind === 'idle') {
        view.stopping = false;
        view.requestedAt = 0;
        toast(notice.message);
        await refreshDetail();
        if (!isRunningTaskStatus(latest.task && latest.task.status)) {
          polling.stop(`task:${taskId}`);
        }
        return;
      }
      toast(notice.message);
    } catch (error) {
      view.stopping = false;
      view.requestedAt = 0;
      draw();
      toast(friendlyError(error, { title: '取消失败' }).message);
    }
  }

  draw();

  if (isRunningTaskStatus(latest.task && latest.task.status)) {
    polling.start(`task:${taskId}`, async () => {
      const fresh = await api.get(`/api/tasks/${encodeURIComponent(taskId)}`);
      latest = fresh;
      const status = fresh.task && fresh.task.status;
      const wasStopping = view.stopping;
      if (!isRunningTaskStatus(status)) {
        view.stopping = false;
        view.requestedAt = 0;
      } else {
        const restored = restoreTaskCancelState(fresh);
        if (restored.stopping) {
          view.stopping = true;
          view.requestedAt = wasStopping ? view.requestedAt : restored.requestedAt;
        }
      }
      draw();
      if (isRunningTaskStatus(status)) return undefined;
      if (status === 'DONE') toast('生成完成');
      else if (status === 'PARTIAL') toast(`任务${partialReasonText(fresh.task && fresh.task.stopReason)}，可查看已生成内容`);
      else if (status === 'FAILED') toast('生成失败，请查看原因');
      return false;
    });
  }
}

function syncOpenDetails(host, openMemories, openPanels) {
  if (!host || typeof host.querySelectorAll !== 'function') return;
  const nodes = host.querySelectorAll('details');
  if (!nodes || !nodes.length) return;
  nodes.forEach(details => {
    const expanded = Boolean(details.open || details.hasAttribute('open'));
    const memKey = details.getAttribute('data-memory-key');
    if (memKey) {
      if (expanded) openMemories.add(memKey);
      else openMemories.delete(memKey);
    }
    const panelKey = details.getAttribute('data-panel-key');
    if (panelKey && openPanels instanceof Set) {
      if (expanded) openPanels.add(panelKey);
      else openPanels.delete(panelKey);
    }
  });
}

function detailFingerprint(detail, view) {
  const task = detail && detail.task || {};
  const sections = Array.isArray(detail && detail.sections) ? detail.sections : [];
  const traces = Array.isArray(detail && detail.traces) ? detail.traces : [];
  const practices = Array.isArray(detail && detail.practices) ? detail.practices : [];
  const warnings = Array.isArray(detail && detail.warnings) ? detail.warnings : [];
  const totals = computeTokenTotals(detail && detail.tokens || {});
  const softTimeout = Boolean(view.stopping && shouldShowSoftTimeout({
    stopping: true,
    requestedAt: view.requestedAt
  }));
  return JSON.stringify({
    status: task.status || '',
    stopReason: task.stopReason || '',
    error: task.error || '',
    finishedAt: task.finishedAt || 0,
    stopping: !!view.stopping,
    retrying: !!view.retrying,
    softTimeout,
    sections: sections.map(s => [s.idx, s.chapter, s.inputTokens || 0, s.outputTokens || 0, s.memory || '']),
    runningChapterIndices: Array.isArray(detail && detail.runningChapterIndices)
      ? detail.runningChapterIndices : [],
    globalSkeleton: (detail && detail.plan && detail.plan.globalSkeleton) || '',
    planChapters: Array.isArray(detail && detail.plan && detail.plan.chapters)
      ? detail.plan.chapters.map(c => c.chapter || c.title || '') : [],
    tracesCount: traces.length,
    practicesCount: practices.length,
    tokens: [totals.input, totals.cacheHit, totals.output, totals.total],
    warnings
  });
}

function renderDetail(ctx, detail, view, onCancel, onRetry, openMemories, openPanels) {
  const { host } = ctx;
  const task = detail.task || {};
  const sections = Array.isArray(detail.sections) ? detail.sections : [];
  const plan = detail.plan || null;
  const warnings = (Array.isArray(detail.warnings) ? detail.warnings : [])
    .filter(message => !String(message).includes('质检'));
  const canOpenGuide = task.status === 'DONE' || sections.length > 0;

  const chapterHost = h('section', { className: 'card' });
  renderChapters(
    chapterHost,
    plan,
    sections,
    task.status,
    task.stopReason,
    openMemories,
    detail.runningChapterIndices,
    openPanels
  );

  const traceHost = h('section', { className: 'card' });
  renderAgentTrace(traceHost, detail, openPanels);

  const children = [
    header(detail, ctx, view, onCancel, onRetry),
    taskStatusNotice(task)
  ];

  if (task.status === 'FAILED' && sections.length > 0) {
    children.push(h('div', { className: 'notice notice-warn', role: 'status' }, [
      h('strong', { text: tr('任务中途失败，已完成章节仍可阅读', 'Task interrupted; completed chapters remain readable') }),
      h('p', {
        className: 'notice-message',
        text: tr(
          `已完成 ${sections.length} 章；点击“继续生成”可从未完成章节接着生成，已完成内容和已消耗 token 均保留。${task.error ? `原因：${task.error}` : ''}`,
          `${sections.length} chapter(s) completed. Click "Resume Generation" to continue remaining chapters.${task.error ? ` Reason: ${task.error}` : ''}`
        )
      })
    ]));
  }

  if (view.stopping && shouldShowSoftTimeout({ stopping: true, requestedAt: view.requestedAt })) {
    children.push(h('div', { className: 'notice notice-info', role: 'status' }, [
      h('strong', { text: tr('已受理，等待当前章节完成', 'Stop requested; waiting for current chapter') }),
      h('p', { className: 'notice-message', text: tr('当前章节完成后会自动停止，已生成内容会保留。', 'Generation will stop after the active chapter finishes; completed chapters are kept.') })
    ]));
  }

  if (warnings.length) {
    children.push(h('div', { className: 'notice notice-warn' }, [
      h('strong', { text: tr('计划提示', 'Plan Notices') }),
      h('ul', { className: 'chapter-list' }, warnings.map(message => h('li', { text: String(message) })))
    ]));
  }

  children.push(chapterHost);
  children.push(traceHost);

  if (isRunningTaskStatus(task.status) || task.status === 'UNKNOWN') {
    children.push(tokenSummary(detail));
  } else {
    const dashboardHost = h('section', { className: 'card' });
    children.push(dashboardHost);
    renderTokenDashboard(dashboardHost, { api: ctx.api, scope: 'task', id: task.id });
  }

  children.push(h('section', { className: 'card' }, [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: tr('指南', 'Study Guide') }),
      canOpenGuide
        ? h('a', { className: 'small', href: `#/tasks/${encodeURIComponent(task.id)}/guide`, text: tr('打开指南工作区 →', 'Open Guide Workspace →') })
        : h('span', {
            className: 'muted small',
            text: sections.length === 0
              ? tr('任务未生成可交付章节', 'No completed chapters yet')
              : tr('已完成章节可阅读', 'Completed chapters ready')
          })
    ]),
    canOpenGuide
      ? h('p', { className: 'muted small', text: tr('在线预览指南、点击出处核对原文，或下载自包含 HTML 离线使用。', 'Preview online, inspect clickable source citations, or download a standalone offline HTML guide.') })
      : h('p', { className: 'muted small', text: tr('任务结束后，这里会开放预览与下载入口。', 'Preview and download links will unlock once chapters are generated.') })
  ]));

  replaceChildren(host, children);
}
