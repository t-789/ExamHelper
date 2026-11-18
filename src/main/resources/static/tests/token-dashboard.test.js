import { deepEqual, equal } from './assert.js';
import { niceMax } from '../charts.js';
import { normalizeGroups, tokenViewState, renderTokenDashboard } from '../components/token-dashboard.js';
import { textOf } from './fake-dom.js';

export default {
  name: 'token-dashboard',
  tests: [
    ['章节用量只显示数据表，不保留空白图表', async () => {
      const host = document.createElement('section');
      renderTokenDashboard(host, { id: 't1', api: { get: async () => ({
        promptTokens: 10, completionTokens: 5,
        byChapter: [{ key: '第一章', promptTokens: 10, completionTokens: 5, calls: 1 }]
      }) } });
      for (let i = 0; i < 10; i++) await Promise.resolve();
      equal(host.querySelectorAll('svg').length, 0);
      equal(host.querySelectorAll('table').length, 1);
      equal(textOf(host).includes('第一章'), true);
    }],
    ['缓存命中不重复计入总消耗', () => {
      const view = tokenViewState({
        promptTokens: 100,
        cacheHitTokens: 40,
        completionTokens: 50,
        actualTokens: 150,
        baselineTokens: 300,
        calls: 2,
        byAgent: [],
        byChapter: []
      }, 'CLEAN');
      equal(view.input, 100);
      equal(view.cacheHit, 40);
      equal(view.output, 50);
      equal(view.total, 150);
      equal(view.calls, 2);
      equal(view.cacheRate, 0.4);
    }],
    ['零基线不产生误导性节省率', () => {
      const view = tokenViewState({ promptTokens: 10, completionTokens: 5, baselineTokens: 0 }, 'CLEAN');
      equal(view.savingRate, null);
      equal(view.baseline, 0);
    }],
    ['超基线保留负节省率', () => {
      const view = tokenViewState({ promptTokens: 150, completionTokens: 50, baselineTokens: 100 }, 'CLEAN');
      equal(view.savingRate, -1);
    }],
    ['接口 savingRate 优先于本地计算', () => {
      const view = tokenViewState({ actualTokens: 100, baselineTokens: 100, savingRate: -0.2 }, 'RAW');
      equal(view.savingRate, -0.2);
      equal(view.basis, 'RAW');
    }],
    ['CLEAN 与 RAW 分组互不混用', () => {
      const clean = tokenViewState({
        byChapter: [{ key: '第一章', promptTokens: 10, completionTokens: 5, calls: 1 }]
      }, 'CLEAN');
      const raw = tokenViewState({ byChapter: [] }, 'RAW');
      equal(clean.byChapter.length, 1);
      equal(clean.byChapter[0].key, '第一章');
      equal(clean.byChapter[0].total, 15);
      equal(raw.byChapter.length, 0);
    }],
    ['无数据时显示安全空态', () => {
      const view = tokenViewState({}, 'CLEAN');
      equal(view.hasData, false);
      equal(view.total, 0);
      equal(view.calls, 0);
    }],
    ['分组字段适配与过滤', () => {
      const groups = normalizeGroups([
        { key: 'Planner', promptTokens: 5, completionTokens: 3, calls: 1 },
        { promptTokens: 1 }
      ]);
      equal(groups.length, 1);
      deepEqual(groups[0], {
        key: 'Planner',
        label: 'Planner',
        input: 5,
        output: 3,
        total: 8,
        calls: 1,
        cacheHit: 0
      });
    }],
    ['图表刻度取整', () => {
      equal(niceMax([]), 0);
      equal(niceMax([3]), 5);
      equal(niceMax([7]), 10);
      equal(niceMax([12]), 20);
      equal(niceMax([90]), 100);
    }]
  ]
};
