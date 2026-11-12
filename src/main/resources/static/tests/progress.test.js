import { equal } from './assert.js';
import {
  estimateRemaining,
  formatEta,
  formatUsed,
  progressView,
  stageLabel
} from '../views/course/progress.js';

export default {
  name: 'progress',
  tests: [
    ['ETA 按本次运行口径计算', () => {
      equal(estimateRemaining({ elapsedMs: 10000, runProcessed: 2, total: 10, processed: 4 }), 30000);
      equal(estimateRemaining({ elapsedMs: 20000, runProcessed: 4, total: 20, processed: 12 }), 40000);
    }],
    ['ETA 不可计算时返回 null', () => {
      equal(estimateRemaining({ elapsedMs: 0, runProcessed: 2, total: 10, processed: 4 }), null);
      equal(estimateRemaining({ elapsedMs: 10000, runProcessed: 0, total: 10, processed: 4 }), null);
      equal(estimateRemaining({ elapsedMs: 10000, runProcessed: 2, total: 0, processed: 0 }), null);
      equal(estimateRemaining({ elapsedMs: 10000, runProcessed: 10, total: 10, processed: 10 }), null);
    }],
    ['进度回退与超界不产生负值', () => {
      equal(estimateRemaining({ elapsedMs: 10000, runProcessed: 3, total: 10, processed: 12 }), null);
      equal(estimateRemaining({ elapsedMs: -5, runProcessed: -1, total: -3, processed: -2 }), null);
      const view = progressView({ total: 10, processed: 12, runProcessed: 3, elapsedMs: 10000 });
      equal(view.processed, 10);
      equal(view.remaining, 0);
      equal(view.etaMs, null);
    }],
    ['时长格式化覆盖秒/分/小时', () => {
      equal(formatEta(null), '估算中');
      equal(formatEta(30000), '约 30 秒');
      equal(formatEta(90000), '约 1 分 30 秒');
      equal(formatEta(120000), '约 2 分钟');
      equal(formatEta(3900000), '约 1 小时 5 分钟');
      equal(formatEta(3600000), '约 1 小时');
      equal(formatUsed(0), '—');
      equal(formatUsed(45000), '45 秒');
      equal(formatUsed(90000), '1 分 30 秒');
      equal(formatUsed(3900000), '1 小时 5 分钟');
    }],
    ['阶段文案映射与未知回落', () => {
      equal(stageLabel('CHUNK_INDEX'), '片段索引');
      equal(stageLabel('INDEXING'), '片段索引');
      equal(stageLabel('SUMMARIZE'), '片段索引');
      equal(stageLabel('KNOWLEDGE_MAP'), '构建知识地图');
      equal(stageLabel('EXAM_BLUEPRINT'), '生成考试蓝图');
      equal(stageLabel('STOPPED'), '已停止');
      equal(stageLabel('WHATEVER'), '');
      equal(stageLabel(null), '');
    }],
    ['进度视图归一化片段、文件与百分比', () => {
      const view = progressView({
        total: 10,
        processed: 4,
        runProcessed: 2,
        elapsedMs: 10000,
        phase: 'CHUNK_INDEX',
        currentFiles: ['a.pdf', 'b.pptx', 'c.pdf', 'd.pdf']
      });
      equal(view.total, 10);
      equal(view.processed, 4);
      equal(view.remaining, 6);
      equal(view.percent, 40);
      equal(view.etaMs, 30000);
      equal(view.etaLabel, '约 30 秒');
      equal(view.stage, '片段索引');
      equal(view.files.length, 3);
      equal(view.elapsedLabel, '10 秒');
    }],
    ['无片段时不产生百分比或 ETA', () => {
      const view = progressView({ total: 0, processed: 0, runProcessed: 0, elapsedMs: 1000 });
      equal(view.percent, 0);
      equal(view.etaMs, null);
      equal(view.etaLabel, '估算中');
      equal(view.files.length, 0);
    }]
  ]
};