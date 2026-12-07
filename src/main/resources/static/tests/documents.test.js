import { assert, equal } from './assert.js';
import { createPollingRegistry } from '../polling.js';
import {
  applyDocumentUpdate,
  documentRow,
  documentSections,
  isRetryAvailable,
  isRetryInProgress,
  pollRetriedDocument,
  renderDocumentsWithFilters,
  retryButtonLabel,
  retryCompletionText
} from '../views/course/documents.js';
import { textOf } from './fake-dom.js';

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
  for (let index = 0; index < 10; index += 1) await Promise.resolve();
}

function findButton(node, label) {
  if (!node || node.nodeType !== 1) return null;
  if (node.tagName === 'BUTTON' && String(node.textContent || '').includes(label)) return node;
  for (const child of node.children) {
    const found = findButton(child, label);
    if (found) return found;
  }
  return null;
}

const ERROR_DOC = {
  id: 'doc-1',
  courseId: 'c1',
  relPath: '第一章/课件.pptx',
  status: 'ERROR',
  retryable: true,
  skipReason: '解析失败',
  retryCount: 0
};

const OK_DOC = {
  id: 'doc-2',
  courseId: 'c1',
  relPath: '第二章/课件.pdf',
  status: 'OK',
  retryable: false
};

export default {
  name: 'documents',
  tests: [
    ['去重备注不是失败，扫描资料明确不支持 OCR', () => {
      const ok = textOf(documentRow({ ...OK_DOC, skipReason: '已去除 1 个近似重复页' }));
      assert(ok.includes('已去除 1 个近似重复页'));
      assert(!ok.includes('失败原因'));
      const low = textOf(documentRow({ ...OK_DOC, status: 'LOW_TEXT', skipReason: '超过 80% 的页无法提取文字（需 OCR）' }));
      assert(low.includes('目前暂不支持 OCR'));
      assert(!low.includes('失败原因'));
    }],
    ['只有 ERROR 且 retryable 显示重试入口', () => {
      equal(isRetryAvailable(ERROR_DOC), true);
      equal(isRetryAvailable({ ...ERROR_DOC, retryStatus: 'RETRYING' }), false);
      equal(isRetryAvailable({ ...ERROR_DOC, retryable: false }), false);
      equal(isRetryAvailable({ ...ERROR_DOC, status: 'SKIPPED' }), false);
      equal(isRetryAvailable({ ...ERROR_DOC, status: 'LOW_TEXT' }), false);
      equal(isRetryAvailable({ ...ERROR_DOC, status: 'OK' }), false);
      equal(isRetryAvailable({ ...ERROR_DOC, status: 'PROCESSING' }), false);
      equal(isRetryAvailable(null), false);
    }],
    ['重试按钮文案与完成提示', () => {
      equal(retryButtonLabel(false), '重试');
      equal(retryButtonLabel(true), '重试中…');
      equal(retryCompletionText({ retryStatus: 'OK' }), '重试成功，资料已恢复');
      equal(retryCompletionText({ retryStatus: 'LOW_TEXT' }), '重试完成，但文本不足；目前暂不支持 OCR');
      equal(retryCompletionText({ retryStatus: 'ERROR' }), '重试仍未成功，请查看失败原因');
      equal(isRetryInProgress({ retryStatus: 'RETRYING' }), true);
      equal(isRetryInProgress({ retryStatus: 'OK' }), false);
    }],
    ['只替换目标文档，其他条目保持不变', () => {
      const list = [ERROR_DOC, OK_DOC];
      const fresh = { ...ERROR_DOC, status: 'OK', retryStatus: 'OK', retryable: false };
      const next = applyDocumentUpdate(list, fresh);
      equal(next.length, 2);
      equal(next[0].status, 'OK');
      equal(next[1], OK_DOC);
      equal(list[0], ERROR_DOC);
      const added = applyDocumentUpdate([OK_DOC], { id: 'doc-3', status: 'ERROR' });
      equal(added.length, 2);
      equal(added[1].id, 'doc-3');
      equal(documentSections([{ status: 'ERROR' }, { status: 'OK' }]).ERROR.length, 1);
    }],
    ['ERROR 行展示原失败原因和重试按钮', () => {
      let requested = null;
      const row = documentRow(ERROR_DOC, { onRetry: document => { requested = document; } });
      const text = textOf(row);
      assert(text.includes('失败原因：解析失败'), '应展示原失败原因');
      const button = findButton(row, '重试');
      assert(button, '应渲染重试按钮');
      button.click();
      equal(requested.id, 'doc-1');
    }],
    ['OK/SKIPPED/LOW_TEXT 不提供重试入口', () => {
      [OK_DOC, { ...ERROR_DOC, status: 'SKIPPED' }, { ...ERROR_DOC, status: 'LOW_TEXT' }].forEach(document => {
        const row = documentRow(document, { onRetry: () => { throw new Error('不应提供重试'); } });
        equal(findButton(row, '重试'), null);
      });
    }],
    ['不可重试的 ERROR 展示原始来源缺失说明且无按钮', () => {
      const row = documentRow({
        ...ERROR_DOC,
        retryable: false,
        retryHint: '原始文件未保留，请重新上传 zip'
      });
      const text = textOf(row);
      assert(text.includes('原始文件未保留，请重新上传 zip'), '应展示不可重试原因');
      equal(findButton(row, '重试'), null);
    }],
    ['重试中禁用该条按钮且只查询目标文档', async () => {
      const clock = createClock();
      const polling = createPollingRegistry(clock);
      let sequence = 0;
      const calls = [];
      const api = {
        async getDocument(courseId, docId) {
          calls.push(`GET /api/courses/${courseId}/documents/${docId}`);
          sequence += 1;
          if (sequence < 3) return { ...ERROR_DOC, status: 'PROCESSING', retryStatus: 'RETRYING' };
          return { ...ERROR_DOC, status: 'OK', retryStatus: 'OK', retryable: false };
        }
      };
      const updates = [];
      pollRetriedDocument({
        polling,
        api,
        courseId: 'c1',
        docId: 'doc-1',
        onUpdate: document => updates.push(document),
        onDone: done => updates.push(done)
      });
      await flush();
      equal(calls.length, 1);
      equal(calls[0], 'GET /api/courses/c1/documents/doc-1');
      await clock.advance(999);
      equal(calls.length, 1);
      await clock.advance(1);
      equal(calls.length, 2);
      await clock.advance(1000);
      equal(calls.length, 3);
      equal(updates[updates.length - 1].status, 'OK');
      equal(polling.has('doc-retry:doc-1'), false);
      await clock.advance(5000);
      equal(calls.length, 3);
      polling.stopAll();
    }],
    ['重试请求失败后重新读取目标文档', async () => {
      const list = [ERROR_DOC, OK_DOC];
      const calls = [];
      const api = {
        async retryDocument() {
          const error = new Error('重试冲突');
          error.status = 409;
          throw error;
        },
        async getDocument(courseId, docId) {
          calls.push(docId);
          return { ...ERROR_DOC, lastRetryError: '重试冲突' };
        }
      };
      const container = document.createElement('div');
      renderDocumentsWithFilters(container, list, { api, polling: null });
      await flush();
      const button = findButton(container, '重试');
      assert(button, '应渲染重试按钮');
      button.click();
      await flush();
      equal(calls.includes('doc-1'), true);
      equal(list[1], OK_DOC);
      assert(textOf(container).includes('最近重试：重试冲突'), '应刷新目标文档的重试错误');
    }],
    ['超过 5 份资料默认折叠，点击展开或筛选按钮后展开', () => {
      const many = Array.from({ length: 7 }, (_, i) => ({
        id: `doc-${i}`,
        courseId: 'c1',
        relPath: `第${i + 1}章/课件.pdf`,
        status: i === 6 ? 'ERROR' : 'OK',
        retryable: false
      }));
      const container = document.createElement('div');
      renderDocumentsWithFilters(container, many);
      const toggle = findButton(container, '展开清单');
      assert(toggle, '超过 5 份应默认折叠并显示展开清单按钮');
      equal(toggle.getAttribute('aria-expanded'), 'false');
      assert(!textOf(container).includes('第1章/课件.pdf'), '折叠态不渲染具体文件列表');

      toggle.click();
      const collapseBtn = findButton(container, '收起清单');
      assert(collapseBtn, '展开后按钮文案应切换为收起清单');
      equal(collapseBtn.getAttribute('aria-expanded'), 'true');
      assert(textOf(container).includes('第1章/课件.pdf'), '展开后应展示文件列表');

      collapseBtn.click();
      assert(!textOf(container).includes('第1章/课件.pdf'), '再次点击应重新折叠');

      const errorFilter = findButton(container, '失败');
      assert(errorFilter, '应存在失败筛选按钮');
      errorFilter.click();
      assert(textOf(container).includes('第7章/课件.pdf'), '折叠状态下点击筛选按钮应自动展开对应列表');
    }]
  ]
};
