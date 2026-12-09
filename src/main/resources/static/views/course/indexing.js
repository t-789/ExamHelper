import { h, replaceChildren, toast } from '../../components/feedback.js';
import { friendlyError } from '../../components/errors.js';
import { confirmAction } from '../../components/confirm-dialog.js';
import { tr } from '../../i18n.js';
import {
  formatNumber,
  indexActionErrorText,
  indexInterruptedText,
  indexLoadErrorText,
  indexPartialText,
  indexSnapshotWarning,
  projectIndexState,
  shouldStopIndexPolling
} from '../../model.js';
import {
  createProgressDisplay,
  formatEta,
  progressView,
  tickEta
} from './progress.js';
import {
  cancelButtonLabel,
  rebuildStoppingState,
  shouldShowSoftTimeout
} from './cancel-flow.js';

function progressBar(percent, indeterminate) {
  return h('div', {
    className: `progress${indeterminate ? ' indeterminate' : ''}`,
    role: 'progressbar',
    'aria-valuemin': '0',
    'aria-valuemax': '100',
    'aria-valuenow': indeterminate ? null : String(percent)
  }, [h('span', { style: `width:${indeterminate ? 40 : percent}%` })]);
}

export function indexButtonLabel(status) {
  if (status === 'INTERRUPTED' || status === 'PARTIAL') return tr('继续索引', 'Resume Indexing');
  if (status === 'DONE') return tr('重新索引', 'Re-Index');
  return tr('建立索引', 'Build Index');
}

function partialDetailText(reason) {
  if (reason === 'QUOTA_EXHAUSTED') {
    return tr(
      '未索引部分未消耗额度；每日额度重置或管理员调整后可继续索引。',
      'Unindexed chunks used no quota; resume after daily reset.'
    );
  }
  if (reason === 'BUDGET_EXHAUSTED') {
    return tr('未索引部分未计费；提高预算后可继续索引。', 'Unindexed chunks were not billed; resume once budget increases.');
  }
  return tr('已完成片段保留，点击“继续索引”会跳过它们。', 'Completed chunks are preserved and skipped when resuming.');
}

export function renderIndexing(container, ctx, course, options = {}) {
  const { api, store, polling } = ctx;
  const courseId = course.id;
  const lockKey = `index:${courseId}`;
  const stopLockKey = `stop:${courseId}`;
  let state = options.indexState ? projectIndexState(options.indexState) : null;
  let statusUnavailable = options.indexStatusError ? indexLoadErrorText(options.indexStatusError) : '';
  let stopping = Boolean(state && state.running && state.stopRequested);
  let stopRequestedAt = stopping ? Date.now() : 0;

  const display = createProgressDisplay();
  let ticker = null;
  const statusHost = h('div', { className: 'index-status', 'aria-live': 'polite' });
  const button = h('button', { type: 'button', className: 'primary', text: indexButtonLabel(state && state.status) });
  const cancelButton = h('button', {
    type: 'button',
    className: 'small danger',
    text: cancelButtonLabel(stopping),
    hidden: 'hidden',
    onclick: () => requestStop()
  });

  function adoptState(raw) {
    const next = projectIndexState(raw);
    button.textContent = next.running ? tr('索引中…', 'Indexing…') : indexButtonLabel(next.status);
    state = next;
  }

  function shownEtaSeconds() {
    const anchor = display.etaAnchor();
    return anchor ? tickEta(anchor.seconds, anchor.at, Date.now()) : null;
  }

  function stopTicker() {
    if (ticker !== null) {
      clearInterval(ticker);
      ticker = null;
    }
  }

  function startTicker() {
    if (ticker !== null || typeof setInterval !== 'function') return;
    ticker = setInterval(() => {
      if (container && container.isConnected === false) {
        stopTicker();
        return;
      }
      if (!state || !state.running) {
        stopTicker();
        return;
      }
      const view = progressView(state);
      display.tick(view);
      draw();
    }, 1000);
  }

  function draw() {
    if (!state || state.status === 'IDLE') {
      cancelButton.hidden = true;
      button.disabled = store.isPending(lockKey);
      if (!store.isPending(lockKey)) button.textContent = indexButtonLabel('IDLE');
      const children = [];
      if (statusUnavailable) {
        children.push(h('div', { className: 'notice notice-warn', role: 'status' }, [
          h('strong', { text: '进度状态暂不可用' }),
          h('p', { className: 'notice-message', text: statusUnavailable })
        ]));
      }
      children.push(h('p', {
        className: 'muted small',
        text: tr(
          '尚未建立索引。建立索引会生成块摘要、优先级与章节地图，并消耗 token。',
          'Not indexed yet. Building the index extracts summaries, priorities, and the course knowledge map.'
        )
      }));
      replaceChildren(statusHost, children);
      return;
    }

    const view = progressView(state);
    display.adopt(state, view);
    const shown = state.running ? display.processed() : view.processed;
    if (state.running) {
      button.disabled = true;
      button.textContent = tr('索引中…', 'Indexing…');
    } else if (!store.isPending(lockKey)) {
      button.disabled = false;
      button.textContent = indexButtonLabel(state.status);
    }
    const percent = view.total > 0 ? Math.floor((shown / view.total) * 100) : 0;
    const etaSeconds = state.running && view.total > 0 && view.remaining > 0
      ? shownEtaSeconds() : null;
    const etaLabel = etaSeconds === null ? '估算中' : formatEta(etaSeconds * 1000);
    const children = [];
    cancelButton.hidden = !state.running;
    cancelButton.textContent = cancelButtonLabel(stopping);
    cancelButton.disabled = stopping;

    if (state.running || state.partial || state.interrupted) {
      const stageText = state.interrupted ? '索引已中断'
        : state.partial ? '部分完成'
          : view.stage || '片段索引';
      children.push(h('div', { className: 'row space-between' }, [
        h('span', { className: 'small', text: stageText }),
        h('span', {
          className: 'muted small',
          text: view.total > 0
            ? `${formatNumber(shown)} / ${formatNumber(view.total)} 个片段${state.running ? ` · ${percent}%` : ''}`
            : '处理中'
        })
      ]));
      children.push(progressBar(percent, state.running && view.total === 0));
      children.push(h('div', { className: 'progress-meta' }, [
        h('span', { text: `已用 ${view.elapsedLabel}` }),
        h('span', { text: state.running && view.total > 0 && view.remaining > 0 ? `预估剩余 ${etaLabel}` : '' }),
        view.batchCount > 0 ? h('span', { text: `批次 ${view.batchIndex}/${view.batchCount}` }) : null
      ]));
      children.push(h('p', { className: 'muted small progress-files', text: view.fileText }));
      if (state.failed > 0) {
        children.push(h('p', { className: 'field-error', text: `${formatNumber(state.failed)} 个批次失败，已回退规则摘要` }));
      }
      if (state.hasTokenUsage) {
        children.push(h('p', {
          className: 'muted small',
          text: `已用输入 ${formatNumber(state.promptTokens)} tokens · 输出 ${formatNumber(state.completionTokens)} tokens`
        }));
      } else {
        children.push(h('p', { className: 'muted small', text: '用量将在完成后汇总。' }));
      }
      children.push(h('p', {
        className: 'muted small',
        text: '索引按片段批次处理，章节在索引完成后生成；片段不是章节，也不是文件序号。'
      }));
      if (state.running && stopping) {
        children.push(h('div', { className: 'notice notice-warn', role: 'status' }, [
          h('strong', { text: '正在中断…' }),
          h('p', {
            className: 'notice-message',
            text: shouldShowSoftTimeout({ stopping, requestedAt: stopRequestedAt })
              ? '已受理，等待当前批次完成；按钮保持禁用，不会重复提交。'
              : '将在当前批次完成后停止，已完成片段会保留。'
          })
        ]));
      }
      if (state.interrupted) {
        children.push(h('div', { className: 'notice notice-warn', role: 'status' }, [
          h('strong', { text: '索引已中断' }),
          h('p', {
            className: 'notice-message',
            text: `${indexInterruptedText(state)}；${view.fileText}。点击“继续索引”只处理未完成片段。`
          })
        ]));
      }
      if (state.partial) {
        children.push(h('div', { className: 'notice notice-warn', role: 'status' }, [
          h('strong', { text: indexPartialText(state.stopReason) }),
          h('p', {
            className: 'notice-message',
            text: `已完成 ${formatNumber(view.processed)} / ${formatNumber(view.total)} 个片段；${view.fileText}。${partialDetailText(state.stopReason)}`
          })
        ]));
      }
    } else if (state.status === 'FAILED') {
      children.push(h('div', { className: 'notice notice-error', role: 'alert' }, [
        h('strong', { text: tr('索引失败', 'Indexing Failed') }),
        h('p', { className: 'notice-message', text: tr('请稍后重试或检查 LLM 配置。', 'Please retry later or verify the LLM configuration.') })
      ]));
    } else if (!state.mapCompleteAnomaly && state.snapshotSaved) {
      children.push(h('div', { className: 'notice notice-success', role: 'status' }, [
        h('strong', { text: tr('索引完成', 'Indexing Complete') }),
        h('p', {
          className: 'notice-message',
          text: state.mapVersion > 0
            ? tr(
              `知识地图版本 v${state.mapVersion} · 已完成 ${formatNumber(view.processed)} 个片段 · ${view.fileText}`,
              `Knowledge Map v${state.mapVersion} · ${formatNumber(view.processed)} chunks indexed`
            )
            : tr(`已生成块索引与知识地图 · ${view.fileText}`, 'Chunk index and knowledge map ready')
        })
      ]));
    }

    if (state.mapCompleteAnomaly) {
      children.push(h('div', { className: 'notice notice-warn', role: 'alert' }, [
        h('strong', { text: '索引数据异常' }),
        h('p', {
          className: 'notice-message',
          text: '后端返回已完成但知识地图未完整，不能按完成展示；请重新查询或继续索引。'
        })
      ]));
    }
    const snapshotWarning = indexSnapshotWarning(state);
    if (snapshotWarning) {
      children.push(h('div', { className: 'notice notice-warn', role: 'status' }, [
        h('strong', { text: '进度未确认保存' }),
        h('p', { className: 'notice-message', text: snapshotWarning })
      ]));
    }
    if (statusUnavailable) {
      children.push(h('div', { className: 'notice notice-warn', role: 'status' }, [
        h('strong', { text: '进度读取异常' }),
        h('p', { className: 'notice-message', text: statusUnavailable })
      ]));
    }
    replaceChildren(statusHost, children);
  }

  function finishWatch() {
    stopTicker();
    stopping = false;
    stopRequestedAt = 0;
    store.release(lockKey);
    store.release(stopLockKey);
    button.disabled = false;
    button.textContent = indexButtonLabel(state && state.status);
    draw();
  }

  function watch() {
    polling.start(`index:${courseId}`, async () => {
      let raw;
      try {
        raw = await api.get(`/api/courses/${courseId}/index-status`);
      } catch (error) {
        const notice = indexLoadErrorText(error);
        if (notice) {
          statusUnavailable = notice;
          draw();
          return undefined;
        }
        throw error;
      }
      statusUnavailable = '';
      adoptState(raw);
      if (rebuildStoppingState(state.status, state.stopRequested) && !stopping) {
        stopping = true;
        stopRequestedAt = Date.now();
      }
      draw();
      if (!shouldStopIndexPolling(state)) {
        startTicker();
        return undefined;
      }
      const wasInterrupted = state.interrupted;
      const terminalState = state;
      finishWatch();
      if (wasInterrupted) toast('索引已中断，可继续索引');
      else if (terminalState.partial) toast(`索引${indexPartialText(terminalState.stopReason)}，已完成片段保留`);
      else if (terminalState.failedStatus) toast('索引失败');
      else {
        toast(terminalState.mapCompleteAnomaly ? '索引完成但知识地图未完整，请重新查询' : '索引完成');
        if (typeof options.onChanged === 'function') options.onChanged();
      }
      return false;
    });
  }

  async function requestStop() {
    if (!state || !state.running || stopping) return;
    const confirmed = await confirmAction({
      title: '确认中断索引？',
      message: '将在当前批次完成后停止，已完成片段会保留；之后可继续索引，已消耗 token 仍计入额度。',
      confirmLabel: '确认中断',
      cancelLabel: '继续等待',
      danger: true
    });
    if (!confirmed) return;
    if (!store.acquire(stopLockKey)) return;
    stopping = true;
    stopRequestedAt = Date.now();
    draw();
    try {
      const result = await api.post(`/api/courses/${courseId}/index/cancel`, {});
      if (result && result.status) adoptState(result);
      const control = String(result && result.controlResult || '').toUpperCase();
      if (control === 'ALREADY_DONE') toast('索引已完成，无需中断');
      else if (control === 'ALREADY_PARTIAL') toast('索引已部分完成，无需重复中断');
      else if (control === 'NOT_RUNNING') toast('索引未在运行，无需中断');
      else toast('已受理，将在当前批次完成后停止');
      watch();
      draw();
    } catch (error) {
      stopping = false;
      stopRequestedAt = 0;
      store.release(stopLockKey);
      draw();
      const info = friendlyError(error, { title: '中断失败' });
      toast(info.message);
    }
  }

  button.addEventListener('click', async () => {
    if (!store.acquire(lockKey)) return;
    button.disabled = true;
    button.textContent = '索引中…';
    try {
      await api.post(`/api/courses/${courseId}/index`, {});
      watch();
    } catch (error) {
      store.release(lockKey);
      button.disabled = false;
      button.textContent = indexButtonLabel(state && state.status);
      const mapped = indexActionErrorText(error);
      if (mapped) {
        const code = String(error && error.code || '').toUpperCase();
        if (code === 'INDEX_RUNNING') {
          toast(mapped);
          watch();
          return;
        }
        replaceChildren(statusHost, [
          h('div', { className: 'notice notice-warn', role: 'alert' }, [
            h('strong', { text: '暂时无法继续索引' }),
            h('p', { className: 'notice-message', text: mapped })
          ])
        ]);
        return;
      }
      if (error && error.status === 409) {
        toast('索引已在运行，正在刷新进度');
        watch();
        return;
      }
      if (error && error.kind === 'business' && /没有可用|还没有|请先导入/.test(error.message || '')) {
        replaceChildren(statusHost, [
          h('div', { className: 'notice notice-warn' }, [
            h('strong', { text: '暂时无法建立索引' }),
            h('p', { className: 'notice-message', text: error.message })
          ])
        ]);
        return;
      }
      const info = friendlyError(error, { title: '索引启动失败' });
      replaceChildren(statusHost, [
        h('div', { className: 'notice notice-error', role: 'alert' }, [
          h('strong', { text: info.title }),
          h('p', { className: 'notice-message', text: info.message })
        ])
      ]);
    }
  });

  if (state && state.running) {
    button.disabled = true;
    button.textContent = '索引中…';
    watch();
  } else if (state) {
    display.adopt(state, progressView(state));
  }
  draw();

  replaceChildren(container, [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: tr('索引与用量', 'Course Indexing') }),
      h('span', { className: 'muted small', text: tr('运行中每 1 秒刷新', 'Auto-refreshes every 1s while running') })
    ]),
    h('div', { className: 'row' }, [button, cancelButton]),
    statusHost
  ]);
}