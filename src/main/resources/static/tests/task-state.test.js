import { deepEqual, equal } from './assert.js';
import { taskListItem } from '../views/course/tasks.js';
import { chapterRow, formatMemoryMathText, parseSectionMemory } from '../views/task/chapters.js';
import { renderTask } from '../views/task/index.js';
import { textOf } from './fake-dom.js';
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
    ['仅终态历史任务显示删除按钮，任务链接独立可访问', () => {
      for (const status of ['DONE', 'FAILED', 'PARTIAL', 'PENDING', 'RUNNING']) {
        const item = taskListItem({ id: 't1', status }, { api: {} });
        equal(item.querySelectorAll('button').filter(button => button.textContent === '删除').length,
          ['DONE', 'FAILED', 'PARTIAL'].includes(status) ? 1 : 0);
        equal(item.querySelectorAll('button').some(button => button.textContent === '继续生成'),
          ['FAILED', 'PARTIAL'].includes(status));
        equal(item.querySelector('a').getAttribute('href'), '#/tasks/t1');
      }
    }],
    ['任务页不请求或展示质检结果但保留用户所需的停止提示', async () => {
      const calls = [];
      const host = document.createElement('main');
      await renderTask({ host, route: { params: { id: 't1' } }, polling: {}, api: {
        get: async url => {
          calls.push(url);
          if (url.includes('/tokens')) return {};
          return { task: { id: 't1', status: 'DONE' }, sections: [],
            warnings: ['内部质检问题', '题库题不足，已补充题目'] };
        }
      } });
      for (let i = 0; i < 10; i++) await Promise.resolve();
      equal(calls.some(url => url.endsWith('/review')), false);
      equal(textOf(host).includes('质检'), false);
      equal(textOf(host).includes('题库题不足'), true);
    }],
    ['继续生成沿用任务且重复点击只发一次请求并恢复轮询', async () => {
      const host = document.createElement('main');
      const posts = [];
      const polls = [];
      let resume;
      let running = false;
      const ctx = { host, route: { params: { id: 'task/1' } },
        polling: { start: (...args) => polls.push(args) }, api: {
          get: async url => url.endsWith('/tokens') ? {} : {
            task: { id: 'task/1', courseId: 'c1', status: running ? 'RUNNING' : 'FAILED' },
            sections: [{ idx: 0, chapter: '第一章 绪论' }], plan: PLAN
          },
          post: async (url, body) => {
            posts.push({ url, body });
            await new Promise(resolve => { resume = resolve; });
            running = true;
          }
        } };
      await renderTask(ctx);
      const retry = host.querySelectorAll('button').find(button => button.textContent === '继续生成');
      equal(!!retry, true);
      retry.click();
      retry.click();
      equal(posts.length, 1);
      equal(posts[0].url, '/api/tasks/task%2F1/retry');
      equal(host.querySelectorAll('button').find(button => button.textContent === '正在继续…').hasAttribute('disabled'), true);
      resume();
      for (let i = 0; i < 20; i++) await Promise.resolve();
      equal(polls.length, 1);
      equal(polls[0][0], 'task:task/1');
      equal(textOf(host).includes('第一章 绪论'), true);
    }],
    ['继续生成失败时按钮恢复可点击', async () => {
      const host = document.createElement('main');
      let posts = 0;
      await renderTask({ host, route: { params: { id: 't1' } }, polling: {}, api: {
        get: async url => url.endsWith('/tokens') ? {} : {
          task: { id: 't1', status: 'PARTIAL' }, sections: [], plan: PLAN
        },
        post: async () => { posts++; throw new Error('今日额度不足'); }
      } });
      host.querySelectorAll('button').find(button => button.textContent === '继续生成').click();
      for (let i = 0; i < 10; i++) await Promise.resolve();
      equal(posts, 1);
      equal(host.querySelectorAll('button').find(button => button.textContent === '继续生成').disabled, false);
    }],
    ['历史任务列表继续生成使用原任务并刷新列表', async () => {
      let posts = 0;
      let changed = 0;
      const item = taskListItem({ id: 't1', status: 'FAILED' }, {
        api: { post: async url => { equal(url, '/api/tasks/t1/retry'); posts++; } },
        onChanged: async () => { changed++; }
      });
      item.querySelectorAll('button').find(button => button.textContent === '继续生成').click();
      for (let i = 0; i < 10; i++) await Promise.resolve();
      equal(posts, 1);
      equal(changed, 1);
    }],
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
    }],
    ['运行中轮询刷新不收回已展开的跨章摘要', async () => {
      const host = document.createElement('main');
      const polls = [];
      let sections = [{ idx: 0, chapter: '第一章 绪论', memory: '第一章跨章摘要正文' }];
      let status = 'RUNNING';
      await renderTask({
        host,
        route: { params: { id: 't-mem' } },
        polling: { start: (_key, fn) => polls.push(fn) },
        api: {
          get: async url => url.endsWith('/tokens') ? {} : {
            task: { id: 't-mem', courseId: 'c1', status },
            sections,
            plan: PLAN,
            tokens: { promptTokens: 100, completionTokens: 50 }
          }
        }
      });
      const firstDetails = host.querySelector('details');
      equal(!!firstDetails, true);
      firstDetails.open = true;
      firstDetails.setAttribute('open', '');

      // 1. 数据未变化时轮询不重建 DOM，摘要保持展开
      await polls[0]();
      equal(host.querySelector('details').open, true);

      // 2. 第二章完成后触发重绘，第一章摘要依然保持展开
      sections = [
        { idx: 0, chapter: '第一章 绪论', memory: '第一章跨章摘要正文' },
        { idx: 1, chapter: '第二章 线性表', memory: '第二章跨章摘要正文' }
      ];
      status = 'DONE';
      await polls[0]();
      const restored = host.querySelectorAll('details')[0];
      equal(restored.open, true);
      equal(restored.hasAttribute('open'), true);
    }],
    ['终态任务只展示完整 token 看板，不重复渲染精简用量卡', async () => {
      const host = document.createElement('main');
      await renderTask({
        host,
        route: { params: { id: 't-done' } },
        polling: {},
        api: {
          get: async url => url.endsWith('/tokens') ? { promptTokens: 100, completionTokens: 50 } : {
            task: { id: 't-done', courseId: 'c1', status: 'DONE' },
            sections: [{ idx: 0, chapter: '第一章 绪论' }],
            plan: PLAN,
            tokens: { promptTokens: 100, completionTokens: 50 }
          }
        }
      });
      const text = textOf(host);
      equal(text.includes('本次 token 用量'), false);
      equal(text.includes('多 Agent 协作轨迹'), true);
    }],
    ['JSON 格式跨章摘要按中文分组渲染并去重引用槽位，纯文本安全回退', () => {
      const jsonMemory = JSON.stringify({
        chapter: '第一章',
        concepts: ['样本空间', '条件概率'],
        formulas: ['P(A|B)=P(AB)/P(B)'],
        traps: ['不要把 P(A|B) 与 P(AB) 混淆'],
        gaps: [],
        carryForward: ['全概率公式用于后续分布计算'],
        usedSlots: ['S1', 'S2', 'S1', 'S2']
      });
      const parsed = parseSectionMemory(jsonMemory);
      equal(!!parsed, true);
      deepEqual(parsed.groups.map(g => g.label), ['核心概念', '关键公式与要点', '易错点与提示', '跨章衔接', '已引用出处槽位']);
      deepEqual(parsed.groups.find(g => g.key === 'usedSlots').items, ['S1', 'S2']);

      const row = chapterRow({
        idx: 0,
        title: '第一章',
        state: 'DONE',
        label: '已完成',
        inputTokens: 100,
        outputTokens: 200,
        memory: jsonMemory
      });
      const rendered = textOf(row);
      equal(rendered.includes('核心概念'), true);
      equal(rendered.includes('样本空间'), true);
      equal(rendered.includes('{"chapter"'), false);

      equal(parseSectionMemory('普通纯文本摘要'), null);
      const fallbackRow = chapterRow({
        idx: 1,
        title: '第二章',
        state: 'DONE',
        label: '已完成',
        inputTokens: 50,
        outputTokens: 60,
        memory: '普通纯文本摘要'
      });
      equal(textOf(fallbackRow).includes('普通纯文本摘要'), true);
    }],
    ['并行任务展示多章生成中计数与全课知识骨架折叠面板', async () => {
      const host = document.createElement('main');
      await renderTask({
        host,
        route: { params: { id: 't-par' } },
        polling: { start: () => {} },
        api: {
          get: async () => ({
            task: { id: 't-par', courseId: 'c1', status: 'RUNNING' },
            sections: [],
            runningChapterIndices: [0, 1, 2],
            plan: {
              globalSkeleton: '- 第一章 绪论：基本概念\n- 第二章 线性表：链表与顺序表',
              chapters: PLAN.chapters
            },
            tokens: { promptTokens: 0, completionTokens: 0 }
          })
        }
      });
      const text = textOf(host);
      equal(text.includes('3 章并行生成中'), true);
      equal(text.includes('全课知识骨架'), true);
      equal(text.includes('第一章 绪论：基本概念'), true);
      const runningChapters = host.querySelectorAll('div')
        .filter(node => String(node.className || '').includes('chapter-item')
          && textOf(node).includes('生成中'));
      equal(runningChapters.length, 3);
    }],
    ['跨章摘要展开时触发 MathJax 排版、解码实体、兼容历史裸公式并拦截不安全命令', async () => {
      const jsonMemory = JSON.stringify({
        chapter: '第二章',
        concepts: ['分布函数 \\(F(x)\\)', '随机变量'],
        formulas: [
          '区间概率：\\(P(a&lt;X\\le b)=F(b)-F(a)\\)',
          'E(X)=\\sum_k x_k p_k,',
          '危险公式：\\(\\url{http://evil.example}\\)',
          '普通文字公式说明'
        ],
        carryForward: ['串联电阻 \\(R=\\sum R_k\\)，注意&quot;等价&quot;'],
        usedSlots: ['S1']
      });
      const calls = [];
      const deps = {
        ensureMathJax: async () => ({
          typesetPromise: async els => {
            calls.push(els.map(el => el.textContent));
          }
        })
      };
      const openMemories = new Set();
      const row = chapterRow({
        idx: 0,
        title: '第二章',
        state: 'DONE',
        label: '已完成',
        inputTokens: 100,
        outputTokens: 200,
        memory: jsonMemory
      }, openMemories, deps);

      // 折叠态不触发 MathJax 加载与排版
      for (let i = 0; i < 5; i++) await Promise.resolve();
      equal(calls.length, 0);

      // 校验实体解码、残缺尾部收口与裸公式包裹
      equal(formatMemoryMathText('P(a&lt;X\\le b)=F(b)-F(a).', { wrapBareLatex: true }), '\\(P(a<X\\le b)=F(b)-F(a).\\)');
      equal(formatMemoryMathText('普通中文 \\frac{1}{2} 说明', { wrapBareLatex: true }), '普通中文 \\frac{1}{2} 说明');
      equal(formatMemoryMathText('分压 \\(u_k=\\frac{R_k}{R}U\\)；两电阻分压 \\(u_1=\\f…'), '分压 \\(u_k=\\frac{R_k}{R}U\\)；两电阻分压…');
      equal(textOf(row).includes('P(a<X\\le b)=F(b)-F(a)'), true);
      equal(textOf(row).includes('注意"等价"'), true);

      // 展开 details 触发一次排版，只包含安全且含定界符的条目
      const details = row.querySelector('details');
      details.open = true;
      details.setAttribute('open', '');
      details.dispatchEvent({ type: 'toggle' });
      for (let i = 0; i < 10; i++) await Promise.resolve();

      equal(calls.length, 1);
      deepEqual(calls[0], [
        '分布函数 \\(F(x)\\)',
        '区间概率：\\(P(a<X\\le b)=F(b)-F(a)\\)',
        '\\(E(X)=\\sum_k x_k p_k,\\)',
        '串联电阻 \\(R=\\sum R_k\\)，注意"等价"'
      ]);

      // 重复折叠再展开不重复排版已渲染条目
      details.open = false;
      details.removeAttribute('open');
      details.dispatchEvent({ type: 'toggle' });
      details.open = true;
      details.setAttribute('open', '');
      details.dispatchEvent({ type: 'toggle' });
      for (let i = 0; i < 10; i++) await Promise.resolve();
      equal(calls.length, 1);
    }],
    ['已展开的跨章摘要在重绘恢复时自动重新排版公式', async () => {
      const calls = [];
      const row = chapterRow({
        idx: 0,
        title: '第一章',
        state: 'DONE',
        label: '已完成',
        inputTokens: 50,
        outputTokens: 60,
        memory: '纯文本摘要含公式 \\(E=mc^2\\)'
      }, new Set(['0']), {
        ensureMathJax: async () => ({
          typesetPromise: async els => { calls.push(els.map(el => el.textContent)); }
        })
      });
      for (let i = 0; i < 10; i++) await Promise.resolve();
      equal(row.querySelector('details').open, true);
      equal(calls.length, 1);
      deepEqual(calls[0], ['纯文本摘要含公式 \\(E=mc^2\\)']);
    }]
  ]
};
