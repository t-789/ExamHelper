import { deepEqual, equal } from './assert.js';
import {
  chapterProgress,
  isRunningTaskStatus,
  projectChapters,
  projectTaskState
} from '../model.js';

const PLAN = {
  chapters: [
    { chapter: '第一章 绪论', estTokens: 800 },
    { chapter: '第二章 线性表', estTokens: 1200 },
    { chapter: '第三章 树', estTokens: 900 }
  ]
};

export default {
  name: 'task-state',
  tests: [
    ['五种任务状态与未知状态', () => {
      equal(projectTaskState('PENDING').label, '等待生成');
      equal(projectTaskState('RUNNING').label, '生成中');
      equal(projectTaskState('DONE').canOpenGuide, true);
      equal(projectTaskState('PARTIAL').canOpenGuide, true);
      equal(projectTaskState('FAILED').canOpenGuide, false);
      equal(projectTaskState('WEIRD').status, 'UNKNOWN');
      equal(projectTaskState('WEIRD').terminal, false);
    }],
    ['只有 PENDING/RUNNING 需要继续轮询', () => {
      equal(isRunningTaskStatus('PENDING'), true);
      equal(isRunningTaskStatus('RUNNING'), true);
      equal(isRunningTaskStatus('DONE'), false);
      equal(isRunningTaskStatus('PARTIAL'), false);
      equal(isRunningTaskStatus('FAILED'), false);
      equal(isRunningTaskStatus('UNKNOWN'), false);
    }],
    ['运行中只投影一个当前章节', () => {
      const sections = [{ idx: 0, chapter: '第一章 绪论', memory: '摘要一' }];
      const chapters = projectChapters(PLAN, sections, 'RUNNING');
      deepEqual(chapters.map(item => item.state), ['DONE', 'RUNNING', 'PENDING']);
      equal(chapters.filter(item => item.state === 'RUNNING').length, 1);
      equal(chapters[0].memory, '摘要一');
    }],
    ['终态不残留 RUNNING，PARTIAL 标记未生成章节', () => {
      const sections = [{ idx: 0, chapter: '第一章 绪论' }];
      const chapters = projectChapters(PLAN, sections, 'PARTIAL');
      equal(chapters.some(item => item.state === 'RUNNING'), false);
      equal(chapters[1].label, '未生成');
    }],
    ['PARTIAL 未生成章节按停止原因标注', () => {
      const sections = [{ idx: 0, chapter: '第一章 绪论' }];
      equal(projectChapters(PLAN, sections, 'PARTIAL', 'USER_STOPPED')[1].label, '未生成（已停止）');
      equal(projectChapters(PLAN, sections, 'PARTIAL', 'QUOTA_EXHAUSTED')[1].label, '未生成（额度不足）');
      equal(projectChapters(PLAN, sections, 'PARTIAL', 'BUDGET_EXHAUSTED')[1].label, '未生成（预算不足）');
      equal(projectChapters(PLAN, sections, 'FAILED', 'USER_STOPPED')[1].label, '未生成');
    }],
    ['章节进度与总消耗计算', () => {
      const chapters = projectChapters(PLAN, [{ idx: 0, chapter: '第一章 绪论' }], 'RUNNING');
      const progress = chapterProgress(chapters);
      equal(progress.done, 1);
      equal(progress.total, 3);
      equal(progress.ratio, 1 / 3);
      deepEqual(chapterProgress([]), { done: 0, total: 0, ratio: 0 });
    }],
    ['计划缺失时安全返回空章节', () => {
      deepEqual(projectChapters(null, null, 'RUNNING'), []);
      deepEqual(projectChapters({}, [], 'DONE'), []);
    }]
  ]
};