import { deepEqual, equal } from './assert.js';
import { preparePrintableGuideHtml } from '../views/guide/download.js';
import { applyTopicFilter, collectGuideModel, countVisibleTopics, topicMatches } from '../views/guide/navigation.js';
import { collectRenderableMathText, syncMathJaxStyles, typesetGuide } from '../views/guide/index.js';
import {
  applySelfTestMode,
  decorateGuideTopics,
  loadMasteredSet,
  masteryStats,
  masteryStorageKey,
  saveMasteredSet
} from '../views/guide/study.js';

function memoryStorage(initial = {}) {
  const map = new Map(Object.entries(initial));
  return {
    getItem: key => (map.has(key) ? map.get(key) : null),
    setItem: (key, value) => map.set(key, String(value))
  };
}

function makeRichElement(tagName, attrs = {}) {
  const node = document.createElement(tagName);
  Object.entries(attrs).forEach(([k, v]) => node.setAttribute(k, v));
  node.insertBefore = function insertBefore(newChild, refChild) {
    const idx = refChild ? this.children.indexOf(refChild) : -1;
    if (idx < 0) {
      this.children.push(newChild);
    } else {
      this.children.splice(idx, 0, newChild);
    }
    newChild.parentNode = this;
    return newChild;
  };
  node.insertAdjacentElement = function insertAdjacentElement(_pos, elem) {
    const parent = this.parentNode;
    if (!parent) return elem;
    const idx = parent.children.indexOf(this);
    parent.children.splice(idx + 1, 0, elem);
    elem.parentNode = parent;
    return elem;
  };
  Object.defineProperty(node, 'firstChild', {
    get() { return this.children[0] || null; }
  });
  return node;
}

export default {
  name: 'guide-study',
  tests: [
    ['掌握打卡可读写本地存储且异常 JSON 安全回退为空', () => {
      const storage = memoryStorage({ [masteryStorageKey('t-bad')]: '{bad-json' });
      equal(loadMasteredSet('t-bad', storage).size, 0);

      const set = new Set([2, 0, 2]);
      equal(saveMasteredSet('t1', set, storage), true);
      deepEqual(Array.from(loadMasteredSet('t1', storage)).sort(), [0, 2]);
      deepEqual(masteryStats(5, loadMasteredSet('t1', storage)), { mastered: 2, total: 5, remaining: 3 });
    }],
    ['只看未掌握与优先级筛选可叠加生效', () => {
      const topics = [
        { index: 0, priority: '必会', text: '高斯定理' },
        { index: 1, priority: '必会', text: '环路定理' },
        { index: 2, priority: '常考', text: '电势能' }
      ];
      const mastered = new Set([0]);
      equal(topicMatches(topics[0], '', 'all', true, mastered), false);
      equal(topicMatches(topics[1], '', 'all', true, mastered), true);
      equal(countVisibleTopics(topics, '', '必会', true, mastered), 1);
      equal(countVisibleTopics(topics, '', 'all', false, mastered), 3);
    }],
    ['打卡按钮可切换掌握状态并同步自测模式折叠答案与解析', () => {
      const root = makeRichElement('div');
      const main = makeRichElement('main');
      const section = makeRichElement('section', { class: 'section' });
      const topic0 = makeRichElement('article', { class: 'topic', 'data-priority': '必会' });
      const h3 = makeRichElement('h3');
      h3.textContent = '知识点一';
      topic0.appendChild(h3);
      topic0.appendChild(makeRichElement('p'));
      const sol = makeRichElement('details', { class: 'practice-solution', open: '' });
      sol.open = true;
      section.appendChild(topic0);
      section.appendChild(sol);
      main.appendChild(section);
      root.appendChild(main);

      // 提供简易 selector 以兼容 Shadow DOM 规则
      const selectorRoot = {
        querySelector(sel) {
          return sel === 'main' ? main : null;
        },
        querySelectorAll(sel) {
          if (sel === 'main .topic') return [topic0];
          if (sel === 'main .section') return [section];
          if (sel === 'main .topic.revealed') return topic0.classList.contains('revealed') ? [topic0] : [];
          if (sel === 'details.practice-solution') return [sol];
          return [];
        }
      };

      const mastered = new Set();
      let toggled = 0;
      let selfTest = false;
      decorateGuideTopics(selectorRoot, {
        masteredSet: mastered,
        isSelfTest: () => selfTest,
        onToggle: () => { toggled += 1; }
      });

      const checkBtn = topic0.querySelector('button');
      equal(checkBtn.textContent, '待复习');
      checkBtn.click();
      equal(mastered.has(0), true);
      equal(checkBtn.textContent, '✓ 已掌握');
      equal(topic0.classList.contains('mastered'), true);
      equal(toggled, 1);

      applyTopicFilter(selectorRoot, { term: '', priority: 'all', unmasteredOnly: true, masteredSet: mastered });
      equal(topic0.classList.contains('hidden'), true);

      selfTest = true;
      applySelfTestMode(selectorRoot, true);
      equal(main.classList.contains('self-test-mode'), true);
      equal(sol.open, false);

      topic0.click();
      equal(topic0.classList.contains('revealed'), true);

      selfTest = false;
      applySelfTestMode(selectorRoot, false);
      equal(main.classList.contains('self-test-mode'), false);
      equal(topic0.classList.contains('revealed'), false);
      equal(sol.open, true);
    }],
    ['导出 PDF 前预处理会更新标题并展开隐藏答案', () => {
      const html = '<html><head><title>旧标题</title></head><body>'
        + '<details class="practice-solution"><summary>答案</summary><p>42</p></details>'
        + '</body></html>';
      const prepared = preparePrintableGuideHtml(html, '大学物理-1234abcd.html');
      equal(prepared.includes('<title>大学物理-1234abcd</title>'), true);
      equal(prepared.includes('<details class="practice-solution" open>'), true);
    }],
    ['目录模型自动过滤 sources 与 notes，避免左侧导航重复', () => {
      const links = [
        { getAttribute: () => '#sec-0', textContent: '第一章' },
        { getAttribute: () => '#sources', textContent: '出处索引' },
        { getAttribute: () => '#notes', textContent: '资料说明' }
      ];
      const fakeDoc = {
        querySelector(sel) {
          if (sel === '#sources') return {};
          return null;
        },
        querySelectorAll(sel) {
          return sel === 'nav.toc ol a' ? links : [];
        }
      };
      const model = collectGuideModel(fakeDoc);
      deepEqual(model.toc, [{ id: 'sec-0', label: '第一章' }]);
      equal(model.hasSources, true);
    }],
    ['typesetGuide 忽略 pre 中的伪安全字符、传入 main 元素并同步 SVG 样式到 Shadow DOM', async () => {
      const main = makeRichElement('main');
      const topic = makeRichElement('article', { class: 'topic' });
      const formula = makeRichElement('p');
      formula.textContent = '动能 \\(E_k = \\frac{1}{2}mv^2\\)';
      topic.appendChild(formula);
      const sources = makeRichElement('section', { id: 'sources' });
      const pre = makeRichElement('pre');
      pre.textContent = '课件原始抽取文本包含 \\url{http://example.com}';
      sources.appendChild(pre);
      main.appendChild(topic);
      main.appendChild(sources);

      equal(collectRenderableMathText(main).includes('\\url'), false);
      equal(collectRenderableMathText(main).includes('\\frac{1}{2}'), true);

      const shadow = makeRichElement('div');
      shadow.appendChild(main);
      shadow.querySelector = sel => (sel === 'main' ? main : null);

      const styleNode = makeRichElement('style', { id: 'MJX-SVG-styles' });
      styleNode.textContent = 'mjx-container svg { display: inline-block; }';
      styleNode.cloneNode = () => {
        const clone = makeRichElement('style', { id: 'MJX-SVG-styles' });
        clone.textContent = styleNode.textContent;
        return clone;
      };
      const fakeDoc = {
        getElementById: id => (id === 'MJX-SVG-styles' ? styleNode : null)
      };

      const targets = [];
      const ok = await typesetGuide(shadow, {
        document: fakeDoc,
        ensureMathJax: async () => ({
          typesetPromise: async els => { targets.push(...els); }
        })
      });
      equal(ok, true);
      equal(targets.length, 1);
      equal(targets[0], main);
      const synced = shadow.children.find(node => node.getAttribute('id') === 'MJX-SVG-styles');
      equal(Boolean(synced), true);
      equal(synced.textContent.includes('mjx-container svg'), true);
      equal(syncMathJaxStyles(shadow, null, fakeDoc), true);
    }]
  ]
};
