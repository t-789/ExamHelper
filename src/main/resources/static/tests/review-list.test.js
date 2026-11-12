import { equal } from './assert.js';
import { reviewSummary } from '../components/review-list.js';

export default {
  name: 'review-list',
  tests: [
    ['未解决严重级别与已修复分开统计', () => {
      const summary = reviewSummary({
        summary: { rewritten: 2, llmReviewed: true },
        findings: [
          { severity: 'FATAL', resolved: 0, chapter: '第一章' },
          { severity: 'WARNING', resolved: 0, chapter: '第二章' },
          { severity: 'FATAL', resolved: 1, chapter: '第一章' }
        ]
      });
      equal(summary.unresolvedFatal, 1);
      equal(summary.unresolvedWarning, 1);
      equal(summary.resolved, 1);
      equal(summary.rewritten, 2);
      equal(summary.llmReviewed, true);
      equal(summary.empty, false);
    }],
    ['空 findings 显示未发现问题', () => {
      const summary = reviewSummary({ summary: {}, findings: [] });
      equal(summary.empty, true);
      equal(summary.fatal, 0);
      equal(summary.warning, 0);
    }],
    ['重写次数不等于已修复数量', () => {
      const summary = reviewSummary({
        summary: { rewritten: 1 },
        findings: [{ severity: 'WARNING', resolved: 0 }]
      });
      equal(summary.rewritten, 1);
      equal(summary.resolved, 0);
      equal(summary.unresolvedWarning, 1);
    }],
    ['接口未给汇总时按 findings 推导', () => {
      const summary = reviewSummary({
        findings: [
          { severity: 'WARNING', resolved: 0 },
          { severity: 'WARNING', resolved: 1 }
        ]
      });
      equal(summary.warning, 1);
      equal(summary.resolved, 1);
    }],
    ['null review 安全降级', () => {
      const summary = reviewSummary(null);
      equal(summary.empty, true);
      equal(summary.fatal, 0);
      equal(summary.warning, 0);
      equal(summary.rewritten, 0);
    }]
  ]
};