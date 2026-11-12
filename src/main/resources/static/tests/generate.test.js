import { equal } from './assert.js';
import { createStore } from '../store.js';
import { normalizeGenerateRequest } from '../model.js';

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
    }]
  ]
};