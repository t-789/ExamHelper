import { equal } from './assert.js';
import { createStore } from '../store.js';
import { isZipFileName, projectImportState } from '../model.js';

export default {
  name: 'upload',
  tests: [
    ['zip 扩展名大小写不敏感且拒绝其他类型', () => {
      equal(isZipFileName('资料.zip'), true);
      equal(isZipFileName('资料.ZIP'), true);
      equal(isZipFileName('资料.rar'), false);
      equal(isZipFileName(''), false);
    }],
    ['导入 RUNNING 状态投影进度', () => {
      const state = projectImportState({
        status: 'RUNNING',
        phase: 'PARSING',
        message: '正在解析',
        total: 10,
        done: 4
      });
      equal(state.running, true);
      equal(state.terminal, false);
      equal(state.ratio, 0.4);
      equal(state.total, 10);
      equal(state.done, 4);
      equal(state.phase, 'PARSING');
    }],
    ['导入 DONE 与 FAILED 均为终态', () => {
      const done = projectImportState({ status: 'DONE', total: 3, done: 3 });
      equal(done.terminal, true);
      equal(done.failed, false);
      equal(done.ratio, 1);
      const failed = projectImportState({ status: 'FAILED', message: '压缩包损坏' });
      equal(failed.terminal, true);
      equal(failed.failed, true);
      equal(failed.message, '压缩包损坏');
    }],
    ['IDLE 与未知状态不伪造完成', () => {
      const idle = projectImportState(null);
      equal(idle.status, 'IDLE');
      equal(idle.terminal, false);
      equal(idle.ratio, 0);
      const unknown = projectImportState({ status: 'SOMETHING' });
      equal(unknown.terminal, false);
      equal(unknown.running, false);
    }],
    ['done 不超过 total，total 缺失时不计算比例', () => {
      equal(projectImportState({ status: 'RUNNING', total: 3, done: 9 }).done, 3);
      equal(projectImportState({ status: 'RUNNING', total: 0, done: 5 }).ratio, 0);
    }],
    ['上传 pending 锁在失败路径可释放', () => {
      const store = createStore();
      equal(store.acquire('upload:c1'), true);
      store.release('upload:c1');
      equal(store.isPending('upload:c1'), false);
      equal(store.acquire('upload:c1'), true);
      store.release('upload:c1');
    }]
  ]
};