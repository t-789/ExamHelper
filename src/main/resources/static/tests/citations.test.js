import { assert, equal } from './assert.js';
import { citationContent, citationSummary, locationLabel } from '../views/guide/citations.js';
import { textOf } from './fake-dom.js';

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
    }],
    ['出处抽屉展示清洗文本、本页摘要、知识点标签与公式提示', () => {
      const node = citationContent({
        chunk: { locKind: 'PAGE', locStart: 26, locEnd: 26, text: '原始乱码', summary: '核函数基本概念与常见核' },
        document: { relPath: '3-3支持向量机.pdf', ext: 'pdf' },
        displayText: '清洗后清晰原文',
        hasFormulaGap: true,
        knowledgePoints: ['核函数', 'Mercer条件']
      });
      const text = textOf(node);
      assert(text.includes('本页摘要'), '应展示本页摘要标题');
      assert(text.includes('核函数基本概念与常见核'), '应展示摘要内容');
      assert(text.includes('Mercer条件'), '应展示知识点标签');
      assert(text.includes('自动抽取文本可能不完整'), '有公式缺口时应展示友好提示');
      assert(text.includes('清洗后清晰原文'), '应优先展示 displayText');
      equal(text.includes('原始乱码'), false, '有 displayText 时不应直接显示未清洗 text');
    }]
  ]
};
