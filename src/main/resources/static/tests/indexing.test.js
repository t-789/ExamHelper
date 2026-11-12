import { equal } from './assert.js';
import { projectIndexState } from '../model.js';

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
    }]
  ]
};