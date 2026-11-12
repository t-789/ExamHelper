import { equal } from './assert.js';
import { citationSummary, locationLabel } from '../views/guide/citations.js';

export default {
  name: 'citations',
  tests: [
    ['PDF 页码定位', () => {
      equal(locationLabel({ locKind: 'PAGE', locStart: 12, locEnd: 12 }), '第 12 页');
    }],
    ['PPT 张号范围定位', () => {
      equal(locationLabel({ locKind: 'SLIDE', locStart: 3, locEnd: 5 }), '第 3–5 张');
    }],
    ['DOC 段落定位', () => {
      equal(locationLabel({ locKind: 'PARAGRAPH', locStart: 7, locEnd: 7 }), '第 7 段');
    }],
    ['未知定位类型安全降级', () => {
      equal(locationLabel({ locKind: 'WEIRD', locStart: 1, locEnd: 1 }), '第 1 处');
      equal(locationLabel(null), '位置未知');
      equal(locationLabel({ locKind: 'PAGE' }), '位置未知（页）');
    }],
    ['出处摘要统计', () => {
      const summary = citationSummary([
        { chunkId: 'c1', locStart: 1, estTokens: 100 },
        { chunkId: 'c2', locStart: 2, estTokens: 50 },
        { estTokens: 10 }
      ]);
      equal(summary.count, 3);
      equal(summary.withLocation, 2);
      equal(summary.missing, 1);
      equal(summary.totalTokens, 160);
      equal(summary.formattedTokens, '160');
      equal(citationSummary(null).count, 0);
    }]
  ]
};