let mathJaxLoader = null;
let typesetChain = Promise.resolve();

export const UNSAFE_LATEX = /\\(href|url|includegraphics|require|html|style|class|cssId)\b/;
const SKIP_MATH_TAGS = new Set(['PRE', 'CODE', 'SCRIPT', 'STYLE', 'NOSCRIPT', 'TEXTAREA']);

export function ensureMathJax() {
  const win = globalThis.window;
  const doc = globalThis.document;
  if (!win || !doc || !doc.head) {
    return Promise.reject(new Error('mathjax unavailable'));
  }
  if (win.MathJax && typeof win.MathJax.typesetPromise === 'function') {
    const ready = win.MathJax.startup && win.MathJax.startup.promise;
    return ready ? Promise.resolve(ready).then(() => win.MathJax) : Promise.resolve(win.MathJax);
  }
  if (mathJaxLoader) return mathJaxLoader;
  mathJaxLoader = new Promise((resolve, reject) => {
    win.MathJax = {
      tex: {
        inlineMath: [['\\(', '\\)'], ['$', '$']],
        displayMath: [['\\[', '\\]'], ['$$', '$$']]
      },
      svg: { fontCache: 'local' },
      options: {
        enableMenu: false,
        skipHtmlTags: ['script', 'noscript', 'style', 'textarea', 'pre', 'code']
      },
      startup: {
        typeset: false,
        ready() {
          win.MathJax.startup.defaultReady();
          const promise = win.MathJax.startup.promise;
          Promise.resolve(promise)
            .then(() => resolve(win.MathJax))
            .catch(error => {
              mathJaxLoader = null;
              reject(error);
            });
        }
      }
    };
    const script = doc.createElement('script');
    script.src = '/vendor/mathjax/tex-svg.js';
    script.async = true;
    script.onerror = () => {
      mathJaxLoader = null;
      reject(new Error('mathjax load failed'));
    };
    doc.head.appendChild(script);
  });
  return mathJaxLoader;
}

function getId(node) {
  if (!node) return '';
  if (typeof node.getAttribute === 'function') {
    const attr = node.getAttribute('id');
    if (attr) return String(attr);
  }
  return node.id ? String(node.id) : '';
}

function findById(root, targetId) {
  if (!root || !targetId) return null;
  if (typeof root.getElementById === 'function') {
    const direct = root.getElementById(targetId);
    if (direct) return direct;
  }
  const visit = node => {
    if (!node || node.nodeType !== 1) return null;
    if (getId(node) === targetId) return node;
    for (const child of Array.from(node.children || node.childNodes || [])) {
      const found = visit(child);
      if (found) return found;
    }
    return null;
  };
  for (const child of Array.from(root.children || root.childNodes || [])) {
    const found = visit(child);
    if (found) return found;
  }
  return null;
}

export function hasMathDelimiters(text) {
  const s = String(text || '');
  return s.includes('\\(') || s.includes('\\[') || s.includes('$');
}

export function isSafeLatex(text) {
  return !UNSAFE_LATEX.test(String(text || ''));
}

export function collectRenderableMathText(root, options = {}) {
  if (!root) return '';
  const skipIds = new Set(Array.isArray(options.skipIds) ? options.skipIds : ['sources']);
  const chunks = [];
  const visit = node => {
    if (!node) return;
    if (node.nodeType === 3) {
      if (node.textContent) chunks.push(String(node.textContent));
      return;
    }
    if (node.nodeType === 1) {
      const tag = String(node.tagName || '').toUpperCase();
      if (SKIP_MATH_TAGS.has(tag) || skipIds.has(getId(node))) return;
    }
    const children = Array.from(node.childNodes && node.childNodes.length ? node.childNodes : (node.children || []));
    if (!children.length && node.nodeType === 1 && node.textContent) {
      chunks.push(String(node.textContent));
      return;
    }
    children.forEach(visit);
  };
  visit(root);
  return chunks.join('');
}

export function syncMathJaxStyles(shadow, mathJax, doc = globalThis.document) {
  if (!shadow || !doc) return false;
  let styleNode = typeof doc.getElementById === 'function' ? doc.getElementById('MJX-SVG-styles') : null;
  if (!styleNode && mathJax && mathJax.startup && mathJax.startup.output
    && typeof mathJax.startup.output.styleSheet === 'function' && mathJax.startup.document) {
    styleNode = mathJax.startup.output.styleSheet(mathJax.startup.document);
  }
  if (!styleNode) return false;
  const existing = findById(shadow, 'MJX-SVG-styles');
  if (existing && typeof existing.remove === 'function') {
    existing.remove();
  }
  let cloned;
  if (typeof styleNode.cloneNode === 'function') {
    cloned = styleNode.cloneNode(true);
  } else {
    cloned = doc.createElement('style');
    if (typeof cloned.setAttribute === 'function') cloned.setAttribute('id', 'MJX-SVG-styles');
    cloned.id = 'MJX-SVG-styles';
    cloned.textContent = styleNode.textContent || '';
  }
  if (typeof shadow.insertBefore === 'function') {
    shadow.insertBefore(cloned, shadow.firstChild || null);
  } else if (typeof shadow.appendChild === 'function') {
    shadow.appendChild(cloned);
  }
  return true;
}

function isAlreadyTypeset(element) {
  return Boolean(element && typeof element.getAttribute === 'function'
    && element.getAttribute('data-math-typeset') === '1');
}

function markTypeset(elements) {
  elements.forEach(el => {
    if (el && typeof el.setAttribute === 'function') {
      el.setAttribute('data-math-typeset', '1');
    }
  });
}

export function typesetMathElements(elements, deps = {}) {
  const list = Array.isArray(elements) ? elements : (elements ? [elements] : []);
  const skipIds = Array.isArray(deps.skipIds) ? deps.skipIds : [];
  const candidates = list.filter(el => {
    if (!el || el.nodeType !== 1 || isAlreadyTypeset(el)) return false;
    const text = collectRenderableMathText(el, { skipIds });
    return hasMathDelimiters(text) && isSafeLatex(text);
  });
  if (!candidates.length) return Promise.resolve(false);

  const customLoader = typeof deps.ensureMathJax === 'function';
  const loader = customLoader ? deps.ensureMathJax : ensureMathJax;
  const doc = deps.document || globalThis.document;

  const execute = () => Promise.resolve(loader())
    .then(mathJax => {
      if (!mathJax || typeof mathJax.typesetPromise !== 'function') return false;
      const liveTargets = candidates.filter(el => el.isConnected !== false && !isAlreadyTypeset(el));
      if (!liveTargets.length) return false;
      return Promise.resolve(mathJax.typesetPromise(liveTargets)).then(() => {
        markTypeset(liveTargets);
        if (deps.shadow) {
          syncMathJaxStyles(deps.shadow, mathJax, doc);
        }
        return true;
      });
    })
    .catch(() => false);

  if (customLoader) {
    return execute();
  }
  const run = typesetChain.then(execute, execute);
  typesetChain = run.catch(() => {});
  return run;
}
