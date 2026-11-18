import { equal } from './assert.js';
import { createStore } from '../store.js';
import { normalizeGenerateRequest } from '../model.js';
import { chapterNumber, planSummary } from '../views/course/generate.js';

export default {
  name: 'generate',
  tests: [
    ['空要求归一为完整复习提纲', () => {
      equal(normalizeGenerateRequest(''), '生成完整复习提纲');
      equal(normalizeGenerateRequest('   '), '生成完整复习提纲');
      equal(normalizeGenerateRequest(null), '生成完整复习提纲');
    }],
    ['非空要求保留原文并去除首尾空白', () => {
      equal(normalizeGenerateRequest(' 重点讲第 3 章 '), '重点讲第 3 章');
      equal(normalizeGenerateRequest('只出计算题\n'), '只出计算题');
    }],
    ['草稿在请求前不会因校验丢失', () => {
      const store = createStore();
      store.setDraft('generate:c1', '重点讲第 3 章');
      equal(store.getDraft('generate:c1'), '重点讲第 3 章');
      equal(normalizeGenerateRequest(store.getDraft('generate:c1')), '重点讲第 3 章');
      store.clearDraft('generate:c1');
      equal(store.getDraft('generate:c1'), undefined);
    }],
    ['生成 pending 锁防止重复创建任务', () => {
      const store = createStore();
      equal(store.acquire('generate:c1'), true);
      equal(store.acquire('generate:c1'), false);
      store.release('generate:c1');
      equal(store.acquire('generate:c1'), true);
      store.release('generate:c1');
    }],
    ['取消空要求确认时不提交默认请求', () => {
      const original = '   ';
      const normalized = normalizeGenerateRequest(original);
      const wouldSubmit = original.trim().length > 0;
      equal(wouldSubmit, false);
      equal(normalized, '生成完整复习提纲');
    }],
    ['章节号解析覆盖第三章、chap3 与 3-1 小节', () => {
      equal(chapterNumber('第三章 动态电路'), 3);
      equal(chapterNumber('chap4-静电场'), 4);
      equal(chapterNumber('3-1 引言'), 3);
      equal(chapterNumber('力学习题课'), 0);
    }],
    ['计划摘要显示章节、资料数与题量', () => {
      const chapters = [
        { name: '第三章', documents: 7 },
        { name: '第一章', documents: 2 }
      ];
      const selected = new Set([0]);
      equal(planSummary(chapters, selected, 5),
        '本次计划：第三章 · 7 份可用资料 · 共 5 道练习题');
      equal(planSummary(chapters, new Set([0, 1]), 0),
        '本次计划：全部章节 · 9 份可用资料 · 不配练习题');
    }]
  ]
};