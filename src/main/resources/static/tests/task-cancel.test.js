import { equal } from './assert.js';
import {
  canCancelTask,
  cancelResponseNotice,
  partialReasonText,
  restoreTaskCancelState,
  stopReasonLabel,
  taskCancelLabel
} from '../views/task/cancel-flow.js';
import { shouldShowSoftTimeout } from '../views/course/cancel-flow.js';

export default {
  name: 'task-cancel',
  tests: [
    ['仅 PENDING/RUNNING 允许取消', () => {
      equal(canCancelTask('PENDING'), true);
      equal(canCancelTask('RUNNING'), true);
      equal(canCancelTask('DONE'), false);
      equal(canCancelTask('PARTIAL'), false);
      equal(canCancelTask('FAILED'), false);
      equal(canCancelTask('UNKNOWN'), false);
      equal(canCancelTask(null), false);
    }],
    ['取消按钮中间态文案', () => {
      equal(taskCancelLabel(false), '取消生成');
      equal(taskCancelLabel(true), '正在取消…');
    }],
    ['停止原因文案与部分完成标题', () => {
      equal(stopReasonLabel('USER_STOPPED'), '用户停止');
      equal(stopReasonLabel('QUOTA_EXHAUSTED'), '额度耗尽');
      equal(stopReasonLabel('BUDGET_EXHAUSTED'), '预算不足');
      equal(stopReasonLabel(''), '');
      equal(stopReasonLabel(null), '');
      equal(partialReasonText('USER_STOPPED'), '部分完成（用户停止）');
      equal(partialReasonText('QUOTA_EXHAUSTED'), '部分完成（额度耗尽）');
      equal(partialReasonText(''), '部分完成');
    }],
    ['任务取消中间态复用 30 秒软超时', () => {
      const now = 2_000_000;
      equal(shouldShowSoftTimeout({ stopping: true, requestedAt: now - 29999, now }), false);
      equal(shouldShowSoftTimeout({ stopping: true, requestedAt: now - 30000, now }), true);
      equal(shouldShowSoftTimeout({ stopping: false, requestedAt: now - 40000, now }), false);
    }],
    ['刷新后按 cancelRequested/cancelRequestedAt 恢复中间态', () => {
      const now = 3_000_000;
      const restored = restoreTaskCancelState({
        task: { status: 'RUNNING' },
        cancelRequested: true,
        cancelRequestedAt: now - 20000
      }, now);
      equal(restored.stopping, true);
      equal(restored.requestedAt, now - 20000);
      equal(restoreTaskCancelState({
        task: { status: 'RUNNING' },
        cancelRequested: true,
        cancelRequestedAt: null
      }, now).requestedAt, now);
      equal(restoreTaskCancelState({
        task: { status: 'DONE' },
        cancelRequested: true,
        cancelRequestedAt: now
      }, now).stopping, false);
      equal(restoreTaskCancelState({
        task: { status: 'RUNNING' },
        cancelRequested: false
      }, now).stopping, false);
    }],
    ['停止响应按 controlResult 区分已完成/已部分完成', () => {
      equal(cancelResponseNotice({ controlResult: 'ALREADY_DONE' }).message, '任务已完成，无需取消');
      equal(cancelResponseNotice({ controlResult: 'ALREADY_PARTIAL' }).kind, 'partial');
      equal(cancelResponseNotice({ controlResult: 'NOT_RUNNING', message: '任务未在运行，无需取消' }).kind, 'idle');
      equal(cancelResponseNotice({ controlResult: 'ALREADY_REQUESTED' }).kind, 'requested');
      equal(cancelResponseNotice({ controlResult: 'ACCEPTED' }).message, '已受理，将在当前章节完成后停止');
      equal(cancelResponseNotice({
        controlResult: 'ACCEPTED',
        status: 'PARTIAL',
        message: '排队中的任务已取消'
      }).kind, 'partial');
      equal(cancelResponseNotice({
        controlResult: 'ACCEPTED',
        status: 'PARTIAL',
        message: '排队中的任务已取消'
      }).message, '排队中的任务已取消');
    }]
  ]
};