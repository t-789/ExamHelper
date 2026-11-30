import { equal } from './assert.js';
import { projectIndexState } from '../model.js';
import {
  FILE_FALLBACK_TEXT,
  createProgressDisplay,
  describeFileProgress,
  estimateRemaining,
  formatEta,
  formatUsed,
  nextDisplayProcessed,
  progressView,
  stageLabel,
  tickEta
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
      equal(view.batchIndex, 0);
      equal(view.batchCount, 0);
      equal(view.etaMs, 30000);
      equal(view.etaLabel, '约 30 秒');
      equal(view.stage, '片段索引');
      equal(view.files.length, 3);
      equal(view.elapsedLabel, '10 秒');
    }],
    ['显示片段数与后端真实 processed 即时同步且不滞后', () => {
      equal(nextDisplayProcessed(0, 10), 10);
      equal(nextDisplayProcessed(0, 80), 80);
      equal(nextDisplayProcessed(10, 10), 10);
      equal(nextDisplayProcessed(12, 10), 10);
      equal(nextDisplayProcessed(-3, -1), 0);
      const batchView = progressView({ total: 100, processed: 40, batchIndex: 2, batchCount: 5 });
      equal(batchView.batchIndex, 2);
      equal(batchView.batchCount, 5);
    }],
    ['ETA 锚点每秒递减且最低 1 秒', () => {
      equal(tickEta(30, 1000, 1000), 30);
      equal(tickEta(30, 1000, 11000), 20);
      equal(tickEta(30, 1000, 31000), 1);
      equal(tickEta(30, 1000, 99000), 1);
      equal(tickEta(null, 1000, 5000), null);
      equal(tickEta(12, null, null), 12);
    }],
    ['无片段时不产生百分比或 ETA', () => {
      const view = progressView({ total: 0, processed: 0, runProcessed: 0, elapsedMs: 1000 });
      equal(view.percent, 0);
      equal(view.etaMs, null);
      equal(view.etaLabel, '估算中');
      equal(view.files.length, 0);
    }],
    ['运行中的文件级文字与片段计数并列', () => {
      const state = projectIndexState({
        status: 'RUNNING',
        phase: 'CHUNK_INDEX',
        total: 34,
        processed: 12,
        runProcessed: 4,
        elapsedMs: 60000,
        totalFiles: 34,
        processedFiles: 12,
        failedFiles: 0,
        fileProgressAvailable: true,
        currentFiles: ['大学物理/第3章.pdf'],
        currentFileOverflow: 0
      });
      equal(describeFileProgress(state).text, '正在处理 大学物理/第3章.pdf（12/34 个文件）');
      equal(progressView(state).fileText, '正在处理 大学物理/第3章.pdf（12/34 个文件）');
    }],
    ['多文件只展示前三个并附等 N 个文件', () => {
      const state = projectIndexState({
        status: 'RUNNING',
        totalFiles: 6,
        processedFiles: 2,
        failedFiles: 0,
        fileProgressAvailable: true,
        currentFiles: ['a.pdf', 'b.pdf', 'c.pdf', 'd.pdf'],
        currentFileOverflow: 2
      });
      equal(describeFileProgress(state).text, '正在处理 a.pdf、b.pdf、c.pdf 等 2 个文件（2/6 个文件）');
    }],
    ['文件计数不可用或字段缺失时回退按批次处理中', () => {
      const disabled = projectIndexState({
        status: 'RUNNING',
        totalFiles: 6,
        processedFiles: 2,
        fileProgressAvailable: false
      });
      equal(FILE_FALLBACK_TEXT, '按批次处理中');
      equal(describeFileProgress(disabled).text, '按批次处理中');
      const missing = projectIndexState({ status: 'RUNNING', fileProgressAvailable: true });
      equal(describeFileProgress(missing).text, '按批次处理中');
      const invalid = projectIndexState({
        status: 'RUNNING',
        totalFiles: 3,
        processedFiles: 8,
        fileProgressAvailable: true
      });
      equal(describeFileProgress(invalid).text, '按批次处理中');
    }],
    ['INTERRUPTED 显示上次处理到而非正在处理', () => {
      const state = projectIndexState({
        status: 'INTERRUPTED',
        total: 20,
        processed: 8,
        totalFiles: 3,
        processedFiles: 1,
        fileProgressAvailable: true,
        currentFiles: ['a.pdf', 'b.pdf'],
        currentFileOverflow: 1
      });
      equal(describeFileProgress(state).text, '上次处理到：a.pdf、b.pdf 等 1 个文件');
    }],
    ['终态定格实际文件结果并说明失败回退', () => {
      const partial = projectIndexState({
        status: 'PARTIAL',
        total: 34,
        processed: 30,
        totalFiles: 34,
        processedFiles: 30,
        failedFiles: 2,
        fileProgressAvailable: true
      });
      equal(
        describeFileProgress(partial).text,
        '已处理 30/34 个文件，剩余 4 个，其中 2 个文件部分批次回退规则摘要'
      );
      const done = projectIndexState({
        status: 'DONE',
        mapComplete: true,
        totalFiles: 34,
        processedFiles: 34,
        failedFiles: 0,
        fileProgressAvailable: true
      });
      equal(describeFileProgress(done).text, '已处理 34/34 个文件');
      const unavailable = projectIndexState({ status: 'DONE', fileProgressAvailable: false });
      equal(describeFileProgress(unavailable).text, '按批次处理');
    }],
    ['runId 变化清空 ETA 锚点与平滑计数', () => {
      let now = 1000;
      const display = createProgressDisplay(() => now);
      display.adopt(
        { runId: 'ir-1', running: true, phase: 'CHUNK_INDEX' },
        { processed: 4, etaMs: 30000 }
      );
      equal(display.runId(), 'ir-1');
      equal(display.processed(), 4);
      equal(display.etaAnchor().seconds, 30);
      display.tick({ processed: 10 });
      equal(display.processed(), 10);
      now = 11000;
      equal(tickEta(display.etaAnchor().seconds, display.etaAnchor().at, now), 20);
      display.adopt(
        { runId: 'ir-2', running: true, phase: 'CHUNK_INDEX' },
        { processed: 0, etaMs: null }
      );
      equal(display.runId(), 'ir-2');
      equal(display.processed(), 0);
      equal(display.target(), 0);
      equal(display.etaAnchor(), null);
    }],
    ['真实进度大跨度推进与回退均准确同步', () => {
      const display = createProgressDisplay(() => 1000);
      display.adopt({ runId: 'r', running: true, phase: 'CHUNK_INDEX' }, { processed: 2, etaMs: 10000 });
      equal(display.processed(), 2);
      display.tick({ processed: 25 });
      equal(display.processed(), 25);
      display.adopt({ runId: 'r', running: true, phase: 'CHUNK_INDEX' }, { processed: 2, etaMs: null });
      equal(display.processed(), 2);
      display.tick({ processed: 1 });
      equal(display.processed(), 1);
    }],
    ['runProcessed=0 时显示估算中', () => {
      const view = progressView({
        total: 20,
        processed: 4,
        runProcessed: 0,
        elapsedMs: 10000,
        phase: 'CHUNK_INDEX'
      });
      equal(view.etaMs, null);
      equal(view.etaLabel, '估算中');
    }]
  ]
};