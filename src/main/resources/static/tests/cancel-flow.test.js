import { equal } from './assert.js';
import {
  STOP_SOFT_TIMEOUT_MS,
  cancelButtonLabel,
  rebuildStoppingState,
  shouldShowSoftTimeout
} from '../views/course/cancel-flow.js';

export default {
  name: 'cancel-flow',
  tests: [
    ['中断按钮文案与禁用态', () => {
      equal(cancelButtonLabel(false), '中断索引');
      equal(cancelButtonLabel(true), '正在中断…');
    }],
    ['30 秒软超时边界', () => {
      const now = 1_000_000;
      equal(shouldShowSoftTimeout({ stopping: true, requestedAt: now - 29999, now }), false);
      equal(shouldShowSoftTimeout({ stopping: true, requestedAt: now - 30000, now }), true);
      equal(shouldShowSoftTimeout({ stopping: true, requestedAt: now - 60000, now }), true);
      equal(shouldShowSoftTimeout({ stopping: false, requestedAt: now - 60000, now }), false);
      equal(shouldShowSoftTimeout({ stopping: true, requestedAt: 0, now }), false);
      equal(shouldShowSoftTimeout({ stopping: true, requestedAt: NaN, now }), false);
      equal(STOP_SOFT_TIMEOUT_MS, 30000);
    }],
    ['刷新后按后端状态重建中断中间态', () => {
      equal(rebuildStoppingState('RUNNING', true), true);
      equal(rebuildStoppingState('running', true), true);
      equal(rebuildStoppingState('RUNNING', false), false);
      equal(rebuildStoppingState('PARTIAL', true), false);
      equal(rebuildStoppingState('DONE', true), false);
      equal(rebuildStoppingState(null, true), false);
    }]
  ]
};