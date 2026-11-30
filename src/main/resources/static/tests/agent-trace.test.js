import { equal } from './assert.js';
import { buildAgentTraceModel, renderAgentTrace } from '../views/task/agent-trace.js';
import { textOf } from './fake-dom.js';

export default {
  name: 'agent-trace',
  tests: [
    ['按章聚合多 Agent 协作轨迹与重写次数且不含敏感词', () => {
      const detail = {
        task: { id: 't1', status: 'DONE' },
        plan: {
          chapters: [
            { chapter: '第一章 绪论', chunkIds: ['c1', 'c2', 'c3'] },
            { chapter: '第二章 线性表', chunkIds: ['c4', 'c5'] }
          ]
        },
        sections: [
          { idx: 0, chapter: '第一章 绪论', memory: '第一章摘要内容', inputTokens: 800, outputTokens: 300 },
          { idx: 1, chapter: '第二章 线性表', memory: '第二章摘要内容较多一点', inputTokens: 900, outputTokens: 350 }
        ],
        traces: [
          { agent: 'Writer', chapter: '第一章 绪论', promptTokens: 800, cacheHitTokens: 400, completionTokens: 250, latencyMs: 1200, success: true },
          { agent: 'Reviewer', chapter: '第一章 绪论', promptTokens: 200, cacheHitTokens: 0, completionTokens: 50, latencyMs: 400, success: true },
          { agent: 'Writer', chapter: '第一章 绪论', promptTokens: 820, cacheHitTokens: 400, completionTokens: 280, latencyMs: 1300, success: true },
          { agent: 'Writer', chapter: '第二章 线性表', promptTokens: 900, cacheHitTokens: 500, completionTokens: 350, latencyMs: 1100, success: true }
        ],
        practices: [
          { practiceId: 'p1', chapterKey: '第二章 线性表' }
        ]
      };

      const model = buildAgentTraceModel(detail);
      equal(model.totalCalls, 4);
      equal(model.totalRetrieved, 5);
      equal(model.totalRewrites, 1);
      equal(model.stages.length, 5);
      equal(model.chapters[0].retrievedChunks, 3);
      equal(model.chapters[0].writerCalls, 2);
      equal(model.chapters[0].rewriteCount, 1);
      equal(model.chapters[0].reviewerCalls, 1);
      equal(model.chapters[1].practiceCount, 1);

      const host = document.createElement('section');
      const openPanels = new Set(['agent-trace']);
      renderAgentTrace(host, detail, openPanels);
      const rendered = textOf(host);
      equal(rendered.includes('多 Agent 协作轨迹'), true);
      equal(rendered.includes('Reviewer 复核'), true);
      equal(rendered.includes('含重写 1'), true);
      equal(rendered.includes('质检'), false);
      const details = host.querySelector('details');
      equal(details.open, true);
      equal(details.hasAttribute('open'), true);
    }]
  ]
};
