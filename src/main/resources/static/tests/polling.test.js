import { equal } from './assert.js';
import { createPollingRegistry } from '../polling.js';

function createClock() {
  let now = 0;
  let sequence = 0;
  const timers = new Map();
  return {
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
    ['启动时立即执行一次，周期为 3000ms', async () => {
      const clock = createClock();
      const registry = createPollingRegistry(clock);
      let calls = 0;
      registry.start('import:c1', async () => { calls += 1; return undefined; });
      await flush();
      equal(calls, 1);
      await clock.advance(2999);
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
      await clock.advance(3000);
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
      await clock.advance(3000);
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
      await clock.advance(3000);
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
      await clock.advance(3000);
      equal(calls, 2);
      registry.stopAll();
    }]
  ]
};