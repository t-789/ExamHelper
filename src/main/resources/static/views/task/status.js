import { h } from '../../components/feedback.js';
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
      h('strong', { text: '生成完成' }),
      h('p', { className: 'notice-message', text: '指南已生成，可以在线预览、核对原文出处并下载自包含 HTML。' })
    ]);
  }
  if (state.status === 'PARTIAL') {
    const reason = stopReasonLabel(task && task.stopReason);
    return h('div', { className: 'notice notice-warn', role: 'status' }, [
      h('strong', { text: partialReasonText(task && task.stopReason) }),
      h('p', {
        className: 'notice-message',
        text: reason === '用户停止'
          ? '已生成章节保留，已消耗 token 仍计入额度；未生成章节标注为“未生成（已停止）”。'
          : reason
            ? `任务因${reason}提前结束；已生成章节仍可预览和下载，未生成章节按原因标注。`
            : '任务未产出完整章节；已生成章节仍可预览和下载。'
      }),
      task && task.error ? h('p', { className: 'small', text: `原因：${task.error}` }) : null
    ]);
  }
  if (state.status === 'FAILED') {
    return h('div', { className: 'notice notice-error', role: 'alert' }, [
      h('strong', { text: '生成失败' }),
      h('p', { className: 'notice-message', text: (task && task.error) || '可点击“继续生成”重试未完成章节。' })
    ]);
  }
  if (state.status === 'RUNNING' || state.status === 'PENDING') {
    return h('div', { className: 'notice notice-info', role: 'status' }, [
      h('strong', { text: state.status === 'RUNNING' ? '正在按章生成' : '任务已创建，等待开始生成' }),
      h('p', { className: 'notice-message', text: '每 1 秒刷新一次；已完成章节会逐步出现。' })
    ]);
  }
  return h('div', { className: 'notice notice-warn', role: 'status' }, [
    h('strong', { text: '状态未知' }),
    h('p', { className: 'notice-message', text: '暂时无法识别任务状态，请重新加载。' })
  ]);
}
