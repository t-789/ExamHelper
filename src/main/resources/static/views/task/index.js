import { h, replaceChildren, showError, showLoading, toast } from '../../components/feedback.js';
import { friendlyError } from '../../components/errors.js';
import { confirmAction } from '../../components/confirm-dialog.js';
import {
  computeTokenTotals,
  formatDateTime,
  formatNumber,
  formatPercent,
  isRunningTaskStatus,
  savingRate
} from '../../model.js';
import { renderChapters } from './chapters.js';
import { taskStatusBadge, taskStatusNotice } from './status.js';
import { canCancelTask, cancelResponseNotice, partialReasonText, restoreTaskCancelState, taskCancelLabel } from './cancel-flow.js';
import { shouldShowSoftTimeout } from '../course/cancel-flow.js';
import { renderTokenDashboard } from '../../components/token-dashboard.js';
import { renderReview } from '../../components/review-list.js';

function tokenSummary(detail) {
  const totals = computeTokenTotals(detail.tokens || {});
  const baseline = Number(detail.baselineTokens || detail.task && detail.task.baselineTokens || 0);
  const rate = savingRate(totals.total, baseline);
  return h('div', { className: 'card token-compact' }, [
    h('h2', { text: '本次 token 用量' }),
    h('div', { className: 'stats' }, [
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(totals.input) }),
        h('div', { className: 'label', text: '输入 tokens' })
      ]),
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(totals.cacheHit) }),
        h('div', { className: 'label', text: '缓存命中 tokens' })
      ]),
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(totals.output) }),
        h('div', { className: 'label', text: '输出 tokens' })
      ]),
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(totals.total) }),
        h('div', { className: 'label', text: '总消耗（输入+输出）' })
      ])
    ]),
    h('p', {
      className: 'muted small',
      text: baseline > 0
        ? `全量输入基线 ${formatNumber(baseline)} tokens · 节省 ${rate === null ? '—' : formatPercent(rate)}`
        : '暂无全量基线，节省率将在资料解析后显示。'
    })
  ]);
}

function header(detail, ctx, view, onCancel) {
  const task = detail.task || {};
  const state = task.status;
  const sections = Array.isArray(detail.sections) ? detail.sections : [];
  const canOpenGuide = state === 'DONE' || (state === 'PARTIAL' && sections.length > 0);
  const actions = [];
  if (canOpenGuide) {
    actions.push(h('a', {
      className: 'button-link primary',
      href: `#/tasks/${encodeURIComponent(task.id)}/guide`,
      text: '预览指南'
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
        h('a', { className: 'small', href: `#/courses/${encodeURIComponent(task.courseId)}`, text: '← 返回课程' }),
        taskStatusBadge(state)
      ]),
      h('h1', { text: task.request || '复习指南' }),
      h('p', {
        className: 'muted small',
        text: `创建于 ${formatDateTime(task.createdAt)}${task.finishedAt ? ` · 完成于 ${formatDateTime(task.finishedAt)}` : ''}`
      })
    ]),
    h('div', { className: 'row' }, actions)
  ]);
}

export async function renderTask(ctx) {
  const { host, api, route, polling } = ctx;
  const taskId = route.params.id;
  showLoading(host, '正在加载任务…');

  let detail;
  try {
    detail = await api.get(`/api/tasks/${encodeURIComponent(taskId)}`);
  } catch (error) {
    const info = friendlyError(error, { title: '任务加载失败' });
    showError(host, error, {
      title: info.title,
      hint: info.detail || info.message,
      onRetry: () => renderTask(ctx)
    });
    return;
  }

  const view = restoreTaskCancelState(detail);
  let latest = detail;

  function draw() {
    renderDetail(ctx, latest, view, requestCancel);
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
    const confirmed = await confirmAction({
      title: '确认取消生成？',
      message: '将在当前章节完成后停止，已完成章节会保留；未生成章节标注为“未生成（已停止）”，已消耗 token 仍计入额度。',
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

function renderDetail(ctx, detail, view, onCancel) {
  const { host } = ctx;
  const task = detail.task || {};
  const sections = Array.isArray(detail.sections) ? detail.sections : [];
  const plan = detail.plan || null;
  const warnings = Array.isArray(detail.warnings) ? detail.warnings : [];
  const canOpenGuide = task.status === 'DONE' || (task.status === 'PARTIAL' && sections.length > 0);

  const chapterHost = h('section', { className: 'card' });
  renderChapters(chapterHost, plan, sections, task.status, task.stopReason);

  const children = [
    header(detail, ctx, view, onCancel),
    taskStatusNotice(task)
  ];

  if (view.stopping && shouldShowSoftTimeout({ stopping: true, requestedAt: view.requestedAt })) {
    children.push(h('div', { className: 'notice notice-info', role: 'status' }, [
      h('strong', { text: '已受理，等待当前章节完成' }),
      h('p', { className: 'notice-message', text: '按钮保持禁用，轮询继续；不会重复提交取消请求。' })
    ]));
  }

  if (warnings.length) {
    children.push(h('div', { className: 'notice notice-warn' }, [
      h('strong', { text: '计划提示' }),
      h('ul', { className: 'chapter-list' }, warnings.map(message => h('li', { text: String(message) })))
    ]));
  }

  children.push(chapterHost);
  children.push(tokenSummary(detail));

  if (!isRunningTaskStatus(task.status) && task.status !== 'UNKNOWN') {
    const dashboardHost = h('section', { className: 'card' });
    const reviewHost = h('section', { className: 'card' });
    children.push(dashboardHost, reviewHost);
    renderTokenDashboard(dashboardHost, { api: ctx.api, scope: 'task', id: task.id });
    ctx.api.get(`/api/tasks/${encodeURIComponent(task.id)}/review`)
      .then(review => renderReview(reviewHost, review, {
        onLocate: chapter => {
          const rows = Array.from(chapterHost.querySelectorAll('[data-chapter]'));
          const target = rows.find(row => String(row.dataset.chapter || '') === String(chapter))
            || rows.find(row => String(row.dataset.chapter || '').includes(String(chapter)));
          if (!target) {
            toast('未找到对应章节');
            return;
          }
          if (!target.hasAttribute('tabindex')) target.setAttribute('tabindex', '-1');
          target.focus({ preventScroll: true });
          target.scrollIntoView({ block: 'start', behavior: 'smooth' });
        }
      }))
      .catch(error => {
        replaceChildren(reviewHost, h('div', { className: 'notice notice-warn' }, [
          h('strong', { text: '质检信息暂不可用' }),
          h('p', { className: 'notice-message', text: (error && error.message) || '请稍后刷新。' })
        ]));
      });
  }

  children.push(h('section', { className: 'card' }, [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: '指南' }),
      canOpenGuide
        ? h('a', { className: 'small', href: `#/tasks/${encodeURIComponent(task.id)}/guide`, text: '打开指南工作区 →' })
        : h('span', {
            className: 'muted small',
            text: task.status === 'PARTIAL' ? '部分完成但未生成可交付章节' : '仅完成或部分完成后可用'
          })
    ]),
    canOpenGuide
      ? h('p', { className: 'muted small', text: '在线预览指南、点击出处核对原文，或下载自包含 HTML 离线使用。' })
      : h('p', { className: 'muted small', text: '任务结束后，这里会开放预览与下载入口。' })
  ]));

  replaceChildren(host, children);
}