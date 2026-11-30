import { assert, deepEqual, equal } from './assert.js';
import {
  computeTokenTotals,
  formatNumber,
  indexActionErrorText,
  indexGateMessage,
  indexInterruptedText,
  indexLoadErrorText,
  indexPartialText,
  indexSnapshotWarning,
  isTerminalTaskStatus,
  isZipFileName,
  normalizeIndexStatus,
  normalizeTaskStatus,
  projectChapters,
  projectIndexState,
  projectTaskState,
  savingRate,
  shouldStopIndexPolling,
  toFiniteNonNegative,
  validateCourseName,
  validateNonNegativeInteger,
  validatePositiveInteger,
  validateRegisterForm
} from '../model.js';

export default {
  name: 'model',
  tests: [
    ['索引未完成时门禁文案按状态区分', () => {
      equal(indexGateMessage({ status: 'DONE' }), '');
      assert(indexGateMessage({ status: 'IDLE' }).includes('尚未建立索引'));
      assert(indexGateMessage({ status: 'RUNNING' }).includes('正在处理'));
      assert(indexGateMessage({ status: 'PARTIAL' }).includes('未完整'));
      assert(indexGateMessage({ status: 'FAILED' }).includes('失败'));
    }],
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
    ['按章投影：并发 runningIndices 多章同时投影为生成中', () => {
      const plan = { chapters: [
        { idx: 0, title: '第一章' },
        { idx: 1, title: '第二章' },
        { idx: 2, title: '第三章' },
        { idx: 3, title: '第四章' }
      ] };
      const sections = [{ idx: 1, chapter: '第二章', inputTokens: 10, outputTokens: 5 }];
      const chapters = projectChapters(plan, sections, 'RUNNING', '', [0, 1, 2, 3]);
      deepEqual(chapters.map(item => item.state), ['RUNNING', 'DONE', 'RUNNING', 'RUNNING']);
      deepEqual(chapters.map(item => item.label), ['生成中', '已完成', '生成中', '生成中']);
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
    ['注册表单三项核心字段必填且免邀请码即可通过', () => {
      const errors = validateRegisterForm({});
      equal(errors.username, '请输入用户名');
      equal(errors.displayName, '请输入显示名称');
      equal(errors.password, '请输入密码');
      equal(errors.inviteCode, undefined);
    }],
    ['INTERRUPTED 是非终态且不显示运行中', () => {
      const state = projectIndexState({
        status: 'INTERRUPTED',
        phase: 'CHUNK_INDEX',
        total: 20,
        processed: 8,
        runProcessed: 4,
        totalFiles: 2,
        processedFiles: 0,
        failedFiles: 0,
        fileProgressAvailable: true,
        currentFiles: ['chap1/第一节.pptx'],
        currentFileOverflow: 0,
        mapComplete: false
      });
      equal(state.terminal, false);
      equal(state.interrupted, true);
      equal(state.running, false);
      equal(state.canResume, true);
      equal(state.fileProgress.available, true);
      equal(indexInterruptedText(state), '可继续索引（已完成 8 个片段）');
      equal(shouldStopIndexPolling(state), true);
      equal(shouldStopIndexPolling(projectIndexState({ status: 'RUNNING' })), false);
    }],
    ['PARTIAL 按唯一停止原因投影文案', () => {
      equal(indexPartialText('USER_STOPPED'), '部分完成（用户停止）');
      equal(indexPartialText('QUOTA_EXHAUSTED'), '部分完成（额度耗尽）');
      equal(indexPartialText('BUDGET_EXHAUSTED'), '部分完成（预算不足）');
      equal(indexPartialText(''), '部分完成');
      equal(indexPartialText(null), '部分完成');
      const partial = projectIndexState({ status: 'PARTIAL', stopReason: 'QUOTA_EXHAUSTED' });
      equal(partial.terminal, true);
      equal(partial.partial, true);
      equal(partial.running, false);
      equal(partial.canResume, true);
    }],
    ['文件计数保留 overflow 并只取前三个路径', () => {
      const state = projectIndexState({
        status: 'RUNNING',
        totalFiles: 4,
        processedFiles: 1,
        failedFiles: 1,
        fileProgressAvailable: true,
        currentFiles: ['a.pdf', 'b.pptx', 'c.pdf', 'd.pdf'],
        currentFileOverflow: 1
      });
      equal(state.fileProgressAvailable, true);
      equal(state.totalFiles, 4);
      equal(state.processedFiles, 1);
      equal(state.failedFiles, 1);
      equal(state.currentFiles.length, 3);
      equal(state.currentFileOverflow, 1);
      equal(state.fileProgress.suspect, false);
    }],
    ['文件计数缺失/关闭/非法时回退不可用', () => {
      const missing = projectIndexState({ status: 'RUNNING', fileProgressAvailable: true });
      equal(missing.fileProgressAvailable, false);
      equal(missing.fileProgress.suspect, true);
      const disabled = projectIndexState({
        status: 'RUNNING',
        totalFiles: 5,
        processedFiles: 2,
        fileProgressAvailable: false
      });
      equal(disabled.fileProgressAvailable, false);
      equal(disabled.fileProgress.suspect, false);
      const zero = projectIndexState({
        status: 'RUNNING',
        totalFiles: 0,
        processedFiles: 0,
        fileProgressAvailable: true
      });
      equal(zero.fileProgressAvailable, false);
      const overflow = projectIndexState({
        status: 'RUNNING',
        totalFiles: 3,
        processedFiles: 9,
        failedFiles: -1,
        fileProgressAvailable: true
      });
      equal(overflow.fileProgressAvailable, false);
      equal(overflow.processedFiles, 3);
      equal(overflow.failedFiles, 0);
      equal(overflow.fileProgress.suspect, true);
    }],
    ['快照 STALE/UNAVAILABLE/未知状态均提示未确认保存', () => {
      const stale = projectIndexState({ status: 'RUNNING', snapshotStatus: 'STALE' });
      equal(stale.snapshotSaved, false);
      assert(indexSnapshotWarning(stale).includes('进度未确认保存'), '应提示未确认保存');
      const unavailable = projectIndexState({ status: 'RUNNING', snapshotStatus: 'UNAVAILABLE' });
      equal(unavailable.snapshotSaved, false);
      const unknown = projectIndexState({ status: 'RUNNING', snapshotStatus: 'WHATEVER' });
      equal(unknown.snapshotStatus, 'UNAVAILABLE');
      const saved = projectIndexState({ status: 'RUNNING', snapshotStatus: 'SAVED' });
      equal(saved.snapshotSaved, true);
      equal(indexSnapshotWarning(saved), '');
      equal(indexSnapshotWarning(projectIndexState({ status: 'RUNNING' })), '');
    }],
    ['DONE 但地图未完整按异常数据处理', () => {
      const anomaly = projectIndexState({ status: 'DONE', mapComplete: false, mapVersion: 0 });
      equal(anomaly.mapCompleteAnomaly, true);
      equal(anomaly.terminal, true);
      const done = projectIndexState({ status: 'DONE', mapComplete: true, mapVersion: 2 });
      equal(done.mapCompleteAnomaly, false);
      equal(done.mapVersion, 2);
    }],
    ['片段计数防御性归一化且不掩盖非法输入', () => {
      const over = projectIndexState({ status: 'RUNNING', total: 5, processed: 99, runProcessed: 8 });
      equal(over.processed, 5);
      equal(over.runProcessed, 5);
      equal(over.countsClamped, true);
      const negative = projectIndexState({ status: 'RUNNING', total: 5, processed: -3, runProcessed: 'x' });
      equal(negative.processed, 0);
      equal(negative.runProcessed, 0);
      equal(negative.countsClamped, true);
      equal(Number.isNaN(negative.ratio), false);
      equal(normalizeIndexStatus('interrupted'), 'INTERRUPTED');
      equal(normalizeIndexStatus('WHAT'), 'IDLE');
    }],
    ['容量满、会话过期、预算续跑 409 文案映射', () => {
      assert(indexActionErrorText({ status: 429, code: 'INDEX_CAPACITY_EXCEEDED' }).includes('当前并行索引较多'));
      assert(indexActionErrorText({ status: 429, code: 'INDEX_CAPACITY_EXCEEDED' }).includes('排队中') === false);
      equal(indexActionErrorText({ status: 410, code: 'UPLOAD_SESSION_EXPIRED' }), '上传会话已失效，请重新上传。');
      assert(indexActionErrorText({ status: 409, code: 'INDEX_BUDGET_EXHAUSTED' }).includes('预算不足'));
      assert(indexActionErrorText({ status: 409, code: 'INDEX_STOPPING' }).includes('正在停止'));
      equal(indexActionErrorText({ status: 400, code: 'OTHER' }), '');
      assert(indexLoadErrorText({ status: 503 }).includes('进度未确认保存'));
      assert(indexLoadErrorText({ status: 503, code: 'INDEX_STATE_UNAVAILABLE' }).includes('重试读取'));
      equal(indexLoadErrorText({ status: 404 }), '');
    }]
  ]
};