import { equal } from './assert.js';
import { createPollingRegistry } from '../polling.js';
import { pollRetriedDocument } from '../views/course/documents.js';

function createClock() {
  let now = 0;
  let sequence = 0;
  const timers = new Map();
  return {
    now: () => now,
    setTimeoutImpl(fn, ms) {
      sequence += 1;
      timers.set(sequence, { at: now + ms, fn });
      return sequence;
    },
    clearTimeoutImpl(id) {
      timers.delete(id);
    },
    async advance(ms) {
      now += ms;
      const due = Array.from(timers.entries())
        .filter(([, timer]) => timer.at <= now)
        .sort((a, b) => a[1].at - b[1].at);
      due.forEach(([id, timer]) => {
        timers.delete(id);
        timer.fn();
      });
      await flush();
    },
    pending() {
      return timers.size;
    }
  };
}

async function flush() {
  for (let i = 0; i < 6; i += 1) await Promise.resolve();
}

export default {
  name: 'polling',
  tests: [
    ['启动时立即执行一次，周期为 1000ms', async () => {
      const clock = createClock();
      const registry = createPollingRegistry(clock);
      let calls = 0;
      registry.start('import:c1', async () => { calls += 1; return undefined; });
      await flush();
      equal(calls, 1);
      await clock.advance(999);
      equal(calls, 1);
      await clock.advance(1);
      equal(calls, 2);
      registry.stopAll();
    }],
    ['同一资源请求未完成前不重复调度', async () => {
      const clock = createClock();
      const registry = createPollingRegistry(clock);
      let calls = 0;
      let release;
      registry.start('index:c1', () => {
        calls += 1;
        return new Promise(resolve => { release = resolve; });
      });
      await flush();
      equal(calls, 1);
      await clock.advance(6000);
      equal(calls, 1);
      release(undefined);
      await flush();
      await clock.advance(1000);
      equal(calls, 2);
      registry.stopAll();
    }],
    ['返回 false 时停止轮询', async () => {
      const clock = createClock();
      const registry = createPollingRegistry(clock);
      let calls = 0;
      registry.start('task:t1', async () => {
        calls += 1;
        return false;
      });
      await flush();
      equal(calls, 1);
      equal(registry.has('task:t1'), false);
      await clock.advance(1000);
      equal(calls, 1);
    }],
    ['stop 只影响指定资源，导入与索引互不覆盖', async () => {
      const clock = createClock();
      const registry = createPollingRegistry(clock);
      let imports = 0;
      let indexes = 0;
      registry.start('import:c1', async () => { imports += 1; });
      registry.start('index:c1', async () => { indexes += 1; });
      await flush();
      registry.stop('import:c1');
      await clock.advance(1000);
      equal(imports, 1);
      equal(indexes, 2);
      registry.stopAll();
    }],
    ['session 错误终止全部轮询', async () => {
      const clock = createClock();
      const registry = createPollingRegistry(clock);
      registry.start('import:c1', async () => { throw Object.assign(new Error('expired'), { kind: 'session' }); });
      registry.start('index:c1', async () => {});
      await flush();
      equal(registry.activeKeys().length, 0);
      equal(clock.pending(), 0);
    }],
    ['暂停后不再调度，恢复立即查询一次', async () => {
      const clock = createClock();
      const registry = createPollingRegistry(clock);
      let calls = 0;
      registry.start('guide:t1', async () => { calls += 1; });
      await flush();
      equal(calls, 1);
      registry.pause();
      await clock.advance(9000);
      equal(calls, 1);
      registry.resume();
      await flush();
      equal(calls, 2);
      registry.stopAll();
    }],
    ['普通错误不伪造完成，继续按周期重试', async () => {
      const clock = createClock();
      const registry = createPollingRegistry(clock);
      let calls = 0;
      registry.start('import:c1', async () => {
        calls += 1;
        if (calls === 1) throw new Error('network');
      });
      await flush();
      equal(calls, 1);
      await clock.advance(1000);
      equal(calls, 2);
      registry.stopAll();
    }],
    ['索引进度/生成任务/导入/重试单文档四类运行中轮询时间戳间隔均为 1000ms', async () => {
      const clock = createClock();
      const registry = createPollingRegistry(clock);
      equal(registry.interval, 1000, '全站网络轮询口径必须是 1000ms');
      const stamps = { index: [], task: [], import: [], retry: [] };
      const keys = {
        index: 'index:c1',
        task: 'task:t1',
        import: 'import:c1',
        retry: 'doc-retry:d1'
      };
      Object.entries(keys).forEach(([name, key]) => {
        registry.start(key, async () => { stamps[name].push(clock.now()); });
      });
      await flush();
      for (let round = 0; round < 3; round += 1) await clock.advance(1000);
      for (const name of Object.keys(stamps)) {
        equal(stamps[name].length, 4, `${name} 应每秒查询一次`);
        const deltas = stamps[name].slice(1).map((at, i) => at - stamps[name][i]);
        equal(deltas.join(','), '1000,1000,1000', `${name} 请求时间戳间隔必须为 1000ms`);
      }
      registry.stopAll();
    }],
    ['快照写入期间索引轮询仍保持 1000ms', async () => {
      const clock = createClock();
      const registry = createPollingRegistry(clock);
      const stamps = [];
      registry.start('index:snapshot', async () => {
        stamps.push(clock.now());
        return { snapshotStatus: 'STALE', snapshotRevision: 0 };
      });
      await flush();
      equal(stamps.length, 1);
      await clock.advance(1000);
      equal(stamps.length, 2, '快照未确认保存不得降低轮询频率');
      await clock.advance(1000);
      equal(stamps.length, 3);
      equal(stamps[2] - stamps[1], 1000);
      registry.stopAll();
    }],
    ['重试单文档只查目标文档、按 1000ms 轮询且不拉全量清单', async () => {
      const clock = createClock();
      const registry = createPollingRegistry(clock);
      const calls = [];
      let documentCalls = 0;
      let updates = 0;
      let done = 0;
      const api = {
        async getDocument(courseId, docId) {
          calls.push({ kind: 'document', at: clock.now(), courseId, docId });
          documentCalls += 1;
          if (documentCalls === 1) {
            return { id: docId, status: 'ERROR', retryStatus: 'RETRYING' };
          }
          return { id: docId, status: 'OK', retryStatus: 'OK' };
        },
        async getDocuments() {
          calls.push({ kind: 'documents', at: clock.now() });
          return [];
        }
      };
      pollRetriedDocument({
        polling: registry,
        api,
        courseId: 'c1',
        docId: 'd1',
        onUpdate: () => { updates += 1; },
        onDone: () => { done += 1; }
      });
      await flush();
      equal(documentCalls, 1);
      equal(calls.filter(call => call.kind === 'documents').length, 0,
        '重试进行中不得额外轮询全量 documents 清单');
      await clock.advance(1000);
      equal(documentCalls, 2);
      equal(calls[1].at - calls[0].at, 1000, '单文档轮询间隔必须为 1000ms');
      equal(updates, 2);
      equal(done, 1);
      equal(registry.has('doc-retry:d1'), false, '重试终态后必须停止轮询');
      equal(calls.filter(call => call.kind === 'documents').length, 0);
    }]
  ]
};