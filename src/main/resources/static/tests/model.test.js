import { assert, deepEqual, equal } from './assert.js';
import {
  computeTokenTotals,
  formatNumber,
  isTerminalTaskStatus,
  isZipFileName,
  normalizeTaskStatus,
  projectChapters,
  projectTaskState,
  savingRate,
  toFiniteNonNegative,
  validateCourseName,
  validateNonNegativeInteger,
  validatePositiveInteger,
  validateRegisterForm
} from '../model.js';

export default {
  name: 'model',
  tests: [
    ['非法数字归零且不产生 NaN/Infinity', () => {
      equal(toFiniteNonNegative(NaN), 0);
      equal(toFiniteNonNegative(Infinity), 0);
      equal(toFiniteNonNegative(-5), 0);
      equal(toFiniteNonNegative('abc'), 0);
      equal(toFiniteNonNegative('12'), 12);
      equal(toFiniteNonNegative(0), 0);
      equal(formatNumber(NaN), '0');
    }],
    ['课程名称去空白后校验', () => {
      equal(validateCourseName('  '), '请输入课程名称');
      equal(validateCourseName(' 数据结构 '), null);
      assert(validateCourseName('x'.repeat(61)), '超长名称应报错');
    }],
    ['zip 扩展名大小写不敏感', () => {
      equal(isZipFileName('a.zip'), true);
      equal(isZipFileName('a.ZIP'), true);
      equal(isZipFileName('a.rar'), false);
      equal(isZipFileName(''), false);
    }],
    ['发码数量必须是正整数', () => {
      equal(validatePositiveInteger('5'), null);
      equal(validatePositiveInteger('0'), '数量必须大于 0');
      equal(validatePositiveInteger('1.5'), '数量必须是正整数');
      equal(validatePositiveInteger('abc'), '数量必须是正整数');
      equal(validatePositiveInteger(''), '请输入数量');
      assert(validatePositiveInteger('1001'), '超过上限应报错');
    }],
    ['基础额度必须是非负整数', () => {
      equal(validateNonNegativeInteger('0'), null);
      equal(validateNonNegativeInteger('1000'), null);
      equal(validateNonNegativeInteger('-1'), '额度必须是非负整数');
      equal(validateNonNegativeInteger('1e3'), '额度必须是非负整数');
    }],
    ['未知任务状态不投影为成功', () => {
      equal(normalizeTaskStatus('WHATEVER'), 'UNKNOWN');
      equal(normalizeTaskStatus('done'), 'DONE');
      equal(normalizeTaskStatus(null), 'UNKNOWN');
      equal(projectTaskState('WHATEVER').terminal, false);
      equal(projectTaskState('WHATEVER').canOpenGuide, false);
      equal(projectTaskState('PARTIAL').canOpenGuide, true);
      equal(isTerminalTaskStatus('FAILED'), true);
      equal(isTerminalTaskStatus('RUNNING'), false);
    }],
    ['按章投影：乱序计划按 idx 排序且仅一个当前章', () => {
      const plan = { chapters: [
        { idx: 1, title: 'B' },
        { idx: 0, title: 'A' },
        { idx: 2, title: 'C' }
      ] };
      const sections = [{ idx: 0, chapter: 'A', inputTokens: 10, outputTokens: 5 }];
      const chapters = projectChapters(plan, sections, 'RUNNING');
      deepEqual(chapters.map(item => item.title), ['A', 'B', 'C']);
      deepEqual(chapters.map(item => item.state), ['DONE', 'RUNNING', 'PENDING']);
      equal(chapters.filter(item => item.state === 'RUNNING').length, 1);
      equal(chapters[0].inputTokens, 10);
    }],
    ['按章投影：终态不残留 RUNNING', () => {
      const plan = { chapters: [{ idx: 0, title: 'A' }, { idx: 1, title: 'B' }] };
      const chapters = projectChapters(plan, [], 'DONE');
      equal(chapters.some(item => item.state === 'RUNNING'), false);
    }],
    ['按章投影：无计划或空 sections 安全', () => {
      deepEqual(projectChapters(null, null, 'RUNNING'), []);
      const plan = { chapters: [{ idx: 0, title: 'A' }] };
      const chapters = projectChapters(plan, [], 'PENDING');
      equal(chapters[0].state, 'PENDING');
      equal(chapters[0].memory, '');
    }],
    ['重名章节不按名称误匹配', () => {
      const plan = { chapters: [{ idx: 0, title: 'A' }, { idx: 1, title: 'A' }] };
      const sections = [{ idx: 1, chapter: 'A' }];
      const chapters = projectChapters(plan, sections, 'RUNNING');
      equal(chapters.filter(item => item.state === 'DONE').length, 1);
    }],
    ['token 汇总不把缓存命中重复计入总消耗', () => {
      const totals = computeTokenTotals({ promptTokens: 100, promptCacheHitTokens: 40, completionTokens: 50, calls: 3 });
      equal(totals.input, 100);
      equal(totals.cacheHit, 40);
      equal(totals.output, 50);
      equal(totals.total, 150);
      equal(totals.cacheHitRate, 0.4);
      equal(computeTokenTotals({}).total, 0);
    }],
    ['节省率零基线返回 null 且超基线为负', () => {
      equal(savingRate(100, 0), null);
      equal(savingRate(50, 100), 0.5);
      equal(savingRate(200, 100), -1);
    }],
    ['注册表单四项必填', () => {
      const errors = validateRegisterForm({});
      equal(errors.username, '请输入用户名');
      equal(errors.displayName, '请输入显示名称');
      equal(errors.password, '请输入密码');
      equal(errors.inviteCode, '请输入邀请码');
    }]
  ]
};