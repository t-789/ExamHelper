import { equal } from './assert.js';
import { createStore } from '../store.js';
import { hasCancelAction } from '../components/confirm-dialog.js';
import { quotaSummary, validateCourseName, validateCourseType } from '../model.js';

export default {
  name: 'home',
  tests: [
    ['信息弹窗可隐藏返回按钮且确认弹窗保留取消', () => {
      equal(hasCancelAction({}), true);
      equal(hasCancelAction({ cancelLabel: '返回填写' }), true);
      equal(hasCancelAction({ cancelLabel: null }), false);
    }],
    ['额度摘要只使用基础额度口径', () => {
      const summary = quotaSummary({
        effectiveDailyLimit: 200000,
        usedToday: 50000,
        remaining: 150000,
        date: '2026-11-12'
      });
      equal(summary.limit, 200000);
      equal(summary.used, 50000);
      equal(summary.remaining, 150000);
      equal(summary.ratio, 0.25);
      equal(summary.date, '2026-11-12');
      equal(summary.server.available, false);
    }],
    ['用户额度与服务器额度独立归一化', () => {
      const summary = quotaSummary({
        effectiveDailyLimit: 200000,
        usedToday: 50000,
        remaining: 150000,
        date: '2026-11-12',
        server: {
          dailyLimit: 2000000,
          used: 500000,
          remaining: 1500000,
          date: '2026-11-12'
        }
      });
      equal(summary.limit, 200000);
      equal(summary.used, 50000);
      equal(summary.server.limit, 2000000);
      equal(summary.server.used, 500000);
      equal(summary.server.remaining, 1500000);
      equal(summary.server.ratio, 0.25);
      equal(summary.server.available, true);
    }],
    ['额度缺失或异常时安全归零', () => {
      equal(quotaSummary(null).limit, 0);
      equal(quotaSummary({ effectiveDailyLimit: -1, usedToday: 'x' }).limit, 0);
      equal(quotaSummary({ effectiveDailyLimit: 0, usedToday: 0 }).ratio, 0);
      equal(quotaSummary({ effectiveDailyLimit: NaN }).available, false);
    }],
    ['课程名称去空白并限制长度', () => {
      equal(validateCourseName('  '), '请输入课程名称');
      equal(validateCourseName(' 数据结构 '), null);
      equal(validateCourseName('x'.repeat(61)), '课程名称不能超过 60 个字符');
    }],
    ['课程类型只接受三类', () => {
      equal(validateCourseType('HARD'), null);
      equal(validateCourseType('PASS'), null);
      equal(validateCourseType('LOOKUP'), null);
      equal(validateCourseType('OTHER'), '请选择课程类型');
      equal(validateCourseType(''), '请选择课程类型');
    }],
    ['建课 pending 锁阻止重复提交', () => {
      const store = createStore();
      equal(store.acquire('course:create'), true);
      equal(store.acquire('course:create'), false);
      store.release('course:create');
      equal(store.acquire('course:create'), true);
      store.release('course:create');
    }]
  ]
};