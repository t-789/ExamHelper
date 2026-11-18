import { assert, equal } from './assert.js';
import { createStore } from '../store.js';
import { renderGenerate } from '../views/course/generate.js';
import { textOf } from './fake-dom.js';

async function flush(times = 40) {
  for (let index = 0; index < times; index += 1) await Promise.resolve();
}

function sleep(ms) {
  return new Promise(resolve => setTimeout(resolve, ms));
}

function findButton(node, label) {
  if (!node || node.nodeType !== 1) return null;
  if (node.tagName === 'BUTTON' && String(node.textContent || '').includes(label)) return node;
  for (const child of node.children || []) {
    const found = findButton(child, label);
    if (found) return found;
  }
  return null;
}

function checkboxList(container) {
  return container.querySelectorAll('input')
    .filter(input => input.getAttribute('type') === 'checkbox');
}

function practiceInput(container) {
  return container.querySelectorAll('input')
    .find(input => input.getAttribute('type') === 'number');
}

const PLAN = {
  depth: 'standard',
  practiceTotal: 5,
  conflicts: [],
  missing: [],
  chapters: [
    { chapter: '第一章', practiceCount: 2 },
    { chapter: '第三章', practiceCount: 3 }
  ]
};

function setup(overrides = {}) {
  const calls = [];
  const api = {
    post: async (url, body) => {
      calls.push({ url, body });
      if (url.endsWith('/plan/preview')) {
        return overrides.plan ? overrides.plan(body) : PLAN;
      }
      return { id: 'task-1' };
    }
  };
  const container = document.createElement('section');
  renderGenerate(container, {
    api,
    store: createStore(),
    navigate: () => {}
  }, { id: 'c1' }, {
    indexState: { status: 'DONE' },
    chapters: [
      { name: '第一章', documents: 2 },
      { name: '第三章', documents: 7 }
    ],
    documents: [],
    ...overrides.options
  });
  return { calls, container };
}

function taskCalls(calls) {
  return calls.filter(call => call.url.endsWith('/tasks'));
}


export default {
  name: 'generate-view',
  tests: [
    ['不可用资料仅显示计数且允许按可用资料生成', async () => {
      const { calls, container } = setup({
        plan: () => ({ ...PLAN, missing: [{ relPath: '扫描讲义.pdf' }] })
      });
      await sleep(450);
      assert(textOf(container).includes('1 份资料不可用'));
      assert(!textOf(container).includes('请先修正计划'));
      assert(!textOf(container).includes('扫描讲义.pdf'));
      findButton(container, '生成复习指南').click();
      await flush();
      equal(taskCalls(calls).length, 1);
    }],
    ['全选章节也显式提交章节名，不使用自然语言范围', async () => {
      const { calls, container } = setup();
      const numeric = practiceInput(container);
      assert(numeric, '应渲染题量输入');
      numeric.value = '5';
      numeric.dispatchEvent({ type: 'input', currentTarget: numeric, target: numeric });
      await sleep(450);
      const button = findButton(container, '生成复习指南');
      assert(button, '应渲染生成按钮');
      button.click();
      await flush();

      const tasks = taskCalls(calls);
      equal(tasks.length, 1);
      const body = tasks[0].body;
      equal(body.chapterNames.length, 2);
      equal(body.chapterNames[0], '第一章');
      equal(body.chapterNames[1], '第三章');
      equal(body.depth, 'standard');
      equal(body.practiceTotal, 5);
    }],
    ['取消全部章节后不再提交', async () => {
      const { calls, container } = setup();
      await sleep(450);
      checkboxList(container).forEach(box => {
        box.checked = false;
        box.dispatchEvent({ type: 'change', currentTarget: box, target: box });
      });
      await sleep(450);
      const button = findButton(container, '生成复习指南');
      button.click();
      await flush();
      equal(taskCalls(calls).length, 0, '未选择章节时不得创建任务');
    }],
    ['计划冲突时不提交并显示提示', async () => {
      const { calls, container } = setup({
        plan: () => ({
          ...PLAN,
          conflicts: ['补充说明中的章节范围与控件选择不一致；请修改补充说明或重新选择章节']
        })
      });
      await sleep(450);
      const button = findButton(container, '生成复习指南');
      button.click();
      await flush();
      equal(taskCalls(calls).length, 0, '冲突未修正前不得创建任务');
      assert(textOf(container).includes('请先修正计划'), '应显示冲突提示');
    }]
  ]
};
