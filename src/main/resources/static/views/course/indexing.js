import { h, replaceChildren, toast } from '../../components/feedback.js';
import { friendlyError } from '../../components/errors.js';
import { confirmAction } from '../../components/confirm-dialog.js';
import { projectIndexState, formatNumber } from '../../model.js';
import { progressView } from './progress.js';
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

function buttonLabel(status) {
  if (status === 'PARTIAL') return '继续索引';
  if (status === 'DONE') return '重新索引';
  return '建立索引';
}

export function renderIndexing(container, ctx, course, options = {}) {
  const { api, store, polling } = ctx;
  const courseId = course.id;
  const lockKey = `index:${courseId}`;
  const stopLockKey = `stop:${courseId}`;
  let state = options.indexState ? projectIndexState(options.indexState) : null;
  let stopping = Boolean(state && state.running && state.stopRequested);
  let stopRequestedAt = stopping ? Date.now() : 0;
  const statusHost = h('div', { className: 'index-status', 'aria-live': 'polite' });
  const button = h('button', { type: 'button', className: 'primary', text: buttonLabel(state && state.status) });
  const cancelButton = h('button', {
    type: 'button',
    className: 'small danger',
    text: cancelButtonLabel(stopping),
    hidden: 'hidden',
    onclick: () => requestStop()
  });

  function draw() {
    if (!state || state.status === 'IDLE') {
      cancelButton.hidden = true;
      replaceChildren(statusHost, [
        h('p', { className: 'muted small', text: '尚未建立索引。建立索引会生成块摘要、优先级与章节地图，并消耗 token。' })
      ]);
      return;
    }
    const view = progressView(state);
    const children = [];
    cancelButton.hidden = !state.running;
    cancelButton.textContent = cancelButtonLabel(stopping);
    cancelButton.disabled = stopping;

    if (state.running || state.partial) {
      children.push(h('div', { className: 'row space-between' }, [
        h('span', { className: 'small', text: view.stage || '片段索引' }),
        h('span', {
          className: 'muted small',
          text: view.total > 0
            ? `${formatNumber(view.processed)} / ${formatNumber(view.total)} 个片段 · ${view.percent}%`
            : '处理中'
        })
      ]));
      children.push(progressBar(view.percent, view.total === 0));
      children.push(h('div', { className: 'progress-meta' }, [
        h('span', { text: `已用 ${view.elapsedLabel}` }),
        h('span', { text: view.total > 0 && view.remaining > 0 ? `预估剩余 ${view.etaLabel}` : '' }),
        view.batchCount > 0 ? h('span', { text: `批次 ${view.batchIndex}/${view.batchCount}` }) : null
      ]));
      if (view.files.length) {
        children.push(h('p', { className: 'muted small progress-files', text: `当前文件：${view.files.join('、')}` }));
      } else if (view.total > 0) {
        children.push(h('p', { className: 'muted small', text: '当前文件：按批次处理中' }));
      }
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
      if (state.partial) {
        children.push(h('div', { className: 'notice notice-warn', role: 'status' }, [
          h('strong', { text: '已停止（用户停止）' }),
          h('p', {
            className: 'notice-message',
            text: `已完成 ${formatNumber(view.processed)} / ${formatNumber(view.total)} 个片段；已完成片段保留，点击“继续索引”会跳过它们。`
          })
        ]));
      }
    } else if (state.status === 'FAILED') {
      children.push(h('div', { className: 'notice notice-error', role: 'alert' }, [
        h('strong', { text: '索引失败' }),
        h('p', { className: 'notice-message', text: '请稍后重试或检查 LLM 配置。' })
      ]));
    } else {
      children.push(h('div', { className: 'notice notice-success', role: 'status' }, [
        h('strong', { text: '索引完成' }),
        h('p', {
          className: 'notice-message',
          text: state.mapVersion > 0
            ? `知识地图版本 v${state.mapVersion} · 已完成 ${formatNumber(view.processed)} 个片段`
            : '已生成块索引与知识地图。'
        })
      ]));
    }
    replaceChildren(statusHost, children);
  }

  function finishWatch() {
    stopping = false;
    stopRequestedAt = 0;
    store.release(lockKey);
    store.release(stopLockKey);
    button.disabled = false;
    button.textContent = buttonLabel(state && state.status);
    draw();
  }

  function watch() {
    polling.start(`index:${courseId}`, async () => {
      const raw = await api.get(`/api/courses/${courseId}/index-status`);
      state = projectIndexState(raw);
      if (rebuildStoppingState(state.status, state.stopRequested) && !stopping) {
        stopping = true;
        stopRequestedAt = Date.now();
      }
      draw();
      if (!state.terminal) return undefined;
      finishWatch();
      if (state.partial) toast('索引已停止，已完成片段保留');
      else if (state.failedStatus) toast('索引失败');
      else {
        toast('索引完成');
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
      await api.post(`/api/courses/${courseId}/index/cancel`, {});
      toast('已受理，将在当前批次完成后停止');
      watch();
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
      button.textContent = buttonLabel(state && state.status);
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
  }
  draw();

  replaceChildren(container, [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: '索引与用量' }),
      h('span', { className: 'muted small', text: '运行中每 3 秒刷新' })
    ]),
    h('div', { className: 'row' }, [button, cancelButton]),
    statusHost
  ]);
}