import { equal } from './assert.js';
import { projectIndexState, shouldStopIndexPolling } from '../model.js';
import { indexButtonLabel } from '../views/course/indexing.js';
import {
  STOP_SOFT_TIMEOUT_MS,
  shouldShowSoftTimeout
} from '../views/course/cancel-flow.js';
import {
  createProgressDisplay,
  describeFileProgress,
  progressView
} from '../views/course/progress.js';

export default {
  name: 'indexing',
  tests: [
    ['索引 RUNNING 投影 processed/total 与阶段', () => {
      const state = projectIndexState({
        status: 'RUNNING',
        phase: 'SUMMARIZE',
        total: 8,
        processed: 2,
        promptTokens: 1200,
        completionTokens: 300
      });
      equal(state.running, true);
      equal(state.ratio, 0.25);
      equal(state.phase, 'SUMMARIZE');
      equal(state.hasTokenUsage, true);
      equal(state.promptTokens, 1200);
      equal(state.completionTokens, 300);
    }],
    ['无 token 字段时不猜算用量', () => {
      const state = projectIndexState({ status: 'RUNNING', total: 4, processed: 1 });
      equal(state.hasTokenUsage, false);
      equal(state.promptTokens, 0);
      equal(state.completionTokens, 0);
    }],
    ['DONE 与 FAILED 均为终态', () => {
      equal(projectIndexState({ status: 'DONE', mapVersion: 3 }).terminal, true);
      equal(projectIndexState({ status: 'DONE', mapVersion: 3 }).mapVersion, 3);
      equal(projectIndexState({ status: 'FAILED' }).terminal, true);
    }],
    ['失败片段计数安全归零', () => {
      equal(projectIndexState({ status: 'RUNNING', failed: -2 }).failed, 0);
      equal(projectIndexState({ status: 'RUNNING', failed: '3' }).failed, 3);
    }],
    ['IDLE 不显示进度也不视为终态', () => {
      const idle = projectIndexState(null);
      equal(idle.status, 'IDLE');
      equal(idle.terminal, false);
      equal(idle.running, false);
      equal(idle.ratio, 0);
    }],
    ['PARTIAL 为终态并保留已完成片段与停止原因', () => {
      const state = projectIndexState({
        status: 'PARTIAL',
        phase: 'STOPPED',
        total: 10,
        processed: 4,
        runProcessed: 4,
        skipped: 0,
        stopReason: 'USER_STOPPED',
        stopRequested: true,
        mapComplete: false
      });
      equal(state.terminal, true);
      equal(state.partial, true);
      equal(state.running, false);
      equal(state.stopReason, 'USER_STOPPED');
      equal(state.stopRequested, true);
      equal(state.mapComplete, false);
      equal(state.processed, 4);
    }],
    ['进度字段缺失或异常时安全归一化', () => {
      const state = projectIndexState({
        status: 'RUNNING',
        total: 5,
        processed: 99,
        runProcessed: -1,
        skipped: -2,
        elapsedMs: -100,
        currentFiles: ['a.pdf', '', null, 'b.pdf', 'c.pdf', 'd.pdf']
      });
      equal(state.processed, 5);
      equal(state.runProcessed, 0);
      equal(state.skipped, 0);
      equal(state.elapsedMs, 0);
      equal(state.currentFiles.length, 3);
      equal(state.currentFiles.includes(''), false);
    }],
    ['INTERRUPTED/PARTIAL 提供继续索引，DONE 提供重新索引', () => {
      equal(indexButtonLabel('IDLE'), '建立索引');
      equal(indexButtonLabel('RUNNING'), '建立索引');
      equal(indexButtonLabel('INTERRUPTED'), '继续索引');
      equal(indexButtonLabel('PARTIAL'), '继续索引');
      equal(indexButtonLabel('DONE'), '重新索引');
      equal(indexButtonLabel('FAILED'), '建立索引');
    }],
    ['文件计数字段缺失时回退“按批次处理中”，不伪造文件进度', () => {
      equal(describeFileProgress({ fileProgressAvailable: false, terminal: false }).text,
        '按批次处理中');
      equal(describeFileProgress({ fileProgressAvailable: false, terminal: true }).text,
        '按批次处理');
      const available = describeFileProgress({
        fileProgressAvailable: true,
        totalFiles: 4,
        processedFiles: 3,
        failedFiles: 1,
        terminal: true
      });
      equal(available.available, true);
      equal(available.text.includes('已处理 3/4 个文件'), true);
      equal(available.text.includes('剩余 1 个'), true);
      equal(available.text.includes('其中 1 个文件'), true);
    }],
    ['文件计数来自 index-status：overflow 单列展示且最多展开 3 个文件', () => {
      const state = projectIndexState({
        status: 'RUNNING',
        totalFiles: 4,
        processedFiles: 2,
        failedFiles: 0,
        currentFileOverflow: 1,
        currentFiles: ['a.pptx', 'b.pptx', 'c.pptx'],
        fileProgressAvailable: true
      });
      equal(state.fileProgressAvailable, true);
      equal(state.currentFiles.length, 3);
      equal(state.currentFileOverflow, 1);
      equal(describeFileProgress(state).text.includes('等 1 个文件'), true);
    }],
    ['终态与 INTERRUPTED 停止无意义轮询，RUNNING/IDLE 继续', () => {
      equal(shouldStopIndexPolling(projectIndexState({ status: 'DONE' })), true);
      equal(shouldStopIndexPolling(projectIndexState({ status: 'PARTIAL' })), true);
      equal(shouldStopIndexPolling(projectIndexState({ status: 'FAILED' })), true);
      equal(shouldStopIndexPolling(projectIndexState({ status: 'INTERRUPTED' })), true);
      equal(shouldStopIndexPolling(projectIndexState({ status: 'RUNNING' })), false);
      equal(shouldStopIndexPolling(projectIndexState(null)), false);
    }],
    ['本地 1 秒平滑不超前于后端且不发请求', () => {
      const initial = projectIndexState({
        status: 'RUNNING',
        phase: 'CHUNK_INDEX',
        runId: 'run-1',
        total: 5,
        processed: 2
      });
      const display = createProgressDisplay(() => 0);
      display.adopt(initial, progressView(initial));
      equal(display.processed(), 2);

      const next = projectIndexState({
        status: 'RUNNING',
        phase: 'CHUNK_INDEX',
        runId: 'run-1',
        total: 5,
        processed: 5
      });
      const nextView = progressView(next);
      display.adopt(next, nextView);
      equal(display.target(), 5);
      equal(display.processed(), 2, '后端跳变时本地显示不得瞬间超前');
      equal(display.tick(nextView), 3);
      equal(display.tick(nextView), 4);
      equal(display.tick(nextView), 5);
      equal(display.tick(nextView), 5, '平滑值不得超过后端目标');
    }],
    ['30 秒软超时口径保持不变', () => {
      equal(shouldShowSoftTimeout({
        stopping: true,
        requestedAt: 1_000_000 - 29_999,
        now: 1_000_000
      }), false);
      equal(shouldShowSoftTimeout({
        stopping: true,
        requestedAt: 1_000_000 - 30_000,
        now: 1_000_000
      }), true);
      equal(STOP_SOFT_TIMEOUT_MS, 30000);
    }]
  ]
};