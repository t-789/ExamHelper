import { assert, deepEqual, equal } from './assert.js';
import { ApiError, createApiClient } from '../api.js';
import { createStore } from '../store.js';
import { clearPasswordOnly } from '../components/errors.js';

function jsonResponse(status, body) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: { get: () => 'application/json' },
    async json() { return body; },
    async text() { return JSON.stringify(body); }
  };
}

function textResponse(status, body) {
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: { get: () => 'text/html' },
    async json() { return body; },
    async text() { return body; }
  };
}

export default {
  name: 'api-store',
  tests: [
    ['GET 不带 CSRF 头，POST 自动携带', async () => {
      const calls = [];
      const client = createApiClient({
        fetchImpl: async (url, init) => {
          calls.push({ url, init });
          return jsonResponse(200, { ok: true });
        }
      });
      await client.get('/api/courses');
      await client.post('/api/auth/login', { username: 'a' });
      equal(calls[0].init.method, 'GET');
      equal(calls[0].init.headers['X-Requested-With'], undefined);
      equal(calls[1].init.headers['X-Requested-With'], 'XMLHttpRequest');
      equal(calls[1].init.headers['Content-Type'], 'application/json');
      equal(calls[1].init.body, '{"username":"a"}');
    }],
    ['FormData 不手设 multipart 边界', async () => {
      let captured;
      const client = createApiClient({
        fetchImpl: async (url, init) => { captured = init; return jsonResponse(200, { ok: true }); }
      });
      await client.postForm('/api/courses/c1/upload', new FormData());
      equal(captured.headers['Content-Type'], undefined);
      equal(captured.headers['X-Requested-With'], 'XMLHttpRequest');
    }],
    ['401 在业务路径触发会话失效，认证路径不触发', async () => {
      const reasons = [];
      let status = 401;
      const client = createApiClient({
        fetchImpl: async () => jsonResponse(status, { error: '未登录', code: 'UNAUTHENTICATED' }),
        onSessionExpired: info => reasons.push(info.reason)
      });
      await assertRejects(() => client.get('/api/courses'), ApiError);
      equal(reasons.length, 1);
      await assertRejects(() => client.get('/api/auth/me'), ApiError);
      equal(reasons.length, 1);
    }],
    ['停用账号触发会话失效并保留错误码', async () => {
      let captured;
      const client = createApiClient({
        fetchImpl: async () => jsonResponse(403, { error: '账号已停用', code: 'USER_DISABLED' }),
        onSessionExpired: info => { captured = info; }
      });
      let error;
      try { await client.get('/api/courses'); } catch (caught) { error = caught; }
      equal(error.kind, 'session');
      equal(error.code, 'USER_DISABLED');
      equal(captured.reason, 'disabled');
    }],
    ['5xx 归类为系统错误，4xx 归类为业务错误', async () => {
      const server = createApiClient({ fetchImpl: async () => jsonResponse(500, { error: 'boom' }) });
      const business = createApiClient({ fetchImpl: async () => jsonResponse(400, { error: '参数错误', code: 'BAD_REQUEST' }) });
      let systemError;
      let businessError;
      try { await server.get('/api/x'); } catch (error) { systemError = error; }
      try { await business.get('/api/x'); } catch (error) { businessError = error; }
      equal(systemError.kind, 'system');
      equal(businessError.kind, 'business');
      equal(businessError.code, 'BAD_REQUEST');
      equal(businessError.status, 400);
    }],
    ['网络失败转为系统错误', async () => {
      const client = createApiClient({ fetchImpl: async () => { throw new Error('offline'); } });
      let error;
      try { await client.get('/api/x'); } catch (caught) { error = caught; }
      equal(error.kind, 'system');
      assert(error.message.includes('网络'), '应提示网络问题');
    }],
    ['HTML 响应按文本返回', async () => {
      const client = createApiClient({ fetchImpl: async () => textResponse(200, '<html></html>') });
      const html = await client.getText('/api/tasks/t1/guide');
      equal(html, '<html></html>');
    }],
    ['store 的 pending 锁可重复获取且可释放', () => {
      const store = createStore();
      equal(store.acquire('upload:c1'), true);
      equal(store.acquire('upload:c1'), false);
      equal(store.isPending('upload:c1'), true);
      store.release('upload:c1');
      equal(store.isPending('upload:c1'), false);
      equal(store.acquire('upload:c1'), true);
    }],
    ['clearSession 清空业务状态但可重新登录', () => {
      const store = createStore();
      store.setSession('authenticated', { id: 'u1', role: 'USER' });
      store.setDraft('course:name', '数据结构');
      store.setView({ tab: 'tasks' });
      store.acquire('generate:c1');
      store.clearSession('expired');
      deepEqual(store.get().session, { status: 'anonymous', user: null, reason: 'expired' });
      equal(store.get().pending.size, 0);
      deepEqual(store.get().view, {});
      store.setSession('authenticated', { id: 'u1', role: 'USER' });
      equal(store.get().session.status, 'authenticated');
    }],
    ['失败只清密码并保留其他输入', () => {
      const cleared = clearPasswordOnly({ username: 'alice', displayName: 'Alice', inviteCode: 'ABCD1234', password: 'secret123' });
      equal(cleared.password, '');
      equal(cleared.username, 'alice');
      equal(cleared.displayName, 'Alice');
      equal(cleared.inviteCode, 'ABCD1234');
    }]
  ]
};

async function assertRejects(action, type) {
  let error = null;
  try { await action(); } catch (caught) { error = caught; }
  assert(error, '应抛出错误');
  if (type) assert(error instanceof type, '错误类型不符');
  return error;
}