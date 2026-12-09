import { h } from '../../components/feedback.js';
import { tr } from '../../i18n.js';
import { projectTaskState } from '../../model.js';
import { partialReasonText, stopReasonLabel } from './cancel-flow.js';

export function taskStatusBadge(status) {
  const state = projectTaskState(status);
  const className = state.status === 'DONE' ? 'ok'
    : state.status === 'PARTIAL' ? 'low'
      : state.status === 'FAILED' ? 'err'
        : state.status === 'RUNNING' ? 'run' : 'skip';
  return h('span', { className: `badge ${className}`, text: state.label });
}

export function taskStatusNotice(task) {
  const state = projectTaskState(task && task.status);
  if (state.status === 'DONE') {
    return h('div', { className: 'notice notice-success', role: 'status' }, [
      h('strong', { text: tr('生成完成', 'Generation Complete') }),
      h('p', {
        className: 'notice-message',
        text: tr(
          '指南已生成，可以在线预览、核对原文出处并下载自包含 HTML。',
          'Your study guide is ready to preview, verify via clickable source citations, or download as standalone HTML.'
        )
      })
    ]);
  }
  if (state.status === 'PARTIAL') {
    const reason = stopReasonLabel(task && task.stopReason);
    return h('div', { className: 'notice notice-warn', role: 'status' }, [
      h('strong', { text: partialReasonText(task && task.stopReason) }),
      h('p', {
        className: 'notice-message',
        text: task && String(task.stopReason || '').toUpperCase() === 'USER_STOPPED'
          ? tr(
            '已生成章节保留，已消耗 token 仍计入额度；未生成章节标注为“未生成（已停止）”。',
            'Completed chapters are preserved; remaining chapters were stopped on request.'
          )
          : reason
            ? tr(
              `任务因${reason}提前结束；已生成章节仍可预览和下载，未生成章节按原因标注。`,
              `Task stopped early (${reason}); completed chapters remain readable and downloadable.`
            )
            : tr('任务未产出完整章节；已生成章节仍可预览和下载。', 'Task completed partially; finished chapters remain readable.')
      }),
      task && task.error ? h('p', { className: 'small', text: tr(`原因：${task.error}`, `Details: ${task.error}`) }) : null
    ]);
  }
  if (state.status === 'FAILED') {
    return h('div', { className: 'notice notice-error', role: 'alert' }, [
      h('strong', { text: tr('生成失败', 'Generation Failed') }),
      h('p', { className: 'notice-message', text: (task && task.error) || tr('可点击“继续生成”重试未完成章节。', 'Click "Resume Generation" to retry unfinished chapters.') })
    ]);
  }
  if (state.status === 'RUNNING' || state.status === 'PENDING') {
    return h('div', { className: 'notice notice-info', role: 'status' }, [
      h('strong', {
        text: state.status === 'RUNNING'
          ? tr('正在按章生成', 'Generating Chapter by Chapter')
          : tr('任务已创建，等待开始生成', 'Task Queued')
      }),
      h('p', { className: 'notice-message', text: tr('页面会自动更新进度，已完成章节可随时预览。', 'Progress updates automatically; completed chapters can be previewed immediately.') })
    ]);
  }
  return h('div', { className: 'notice notice-warn', role: 'status' }, [
    h('strong', { text: tr('状态未知', 'Unknown Status') }),
    h('p', { className: 'notice-message', text: tr('暂时无法识别任务状态，请重新加载。', 'Unable to recognize task status. Please reload.') })
  ]);
}
