import { equal } from './assert.js';
import {
  isSafeAnchorHref,
  isSafeImageSrc,
  sanitizeGuideHtml
} from '../views/guide/sanitize.js';

const hasDom = typeof DOMParser === 'function';

const MALICIOUS = `<!doctype html><html><head>
<style>@import url(https://evil.example/a.css); body { background: url(https://evil.example/b.png); }</style>
<script>alert(1)</script>
</head><body>
<h1 onclick="alert(1)">标题</h1>
<a href="https://evil.example/x">外链</a>
<a href="#src-safe">锚点</a>
<img src="https://evil.example/x.png" alt="x">
<img src="data:image/png;base64,AAAA" alt="ok">
<iframe src="https://evil.example"></iframe>
<form action="https://evil.example"><input name="a"></form>
<table class="source-table"><tbody><tr><td><details><summary>摘要</summary>原文</details></td></tr></tbody></table>
<button onclick="alert(1)">按钮</button>
</body></html>`;

export default {
  name: 'security',
  tests: [
    ['页面内锚点白名单', () => {
      equal(isSafeAnchorHref('#sec-1'), true);
      equal(isSafeAnchorHref('javascript:alert(1)'), false);
      equal(isSafeAnchorHref('https://evil.example'), false);
      equal(isSafeImageSrc('data:image/png;base64,AAA'), true);
      equal(isSafeImageSrc('https://evil.example/x.png'), false);
    }],
    ['净化移除脚本、iframe、表单与内联事件', () => {
      if (!hasDom) return;
      const doc = sanitizeGuideHtml(MALICIOUS);
      equal(doc.querySelectorAll('script').length, 0);
      equal(doc.querySelectorAll('iframe').length, 0);
      equal(doc.querySelectorAll('form').length, 0);
      equal(doc.querySelectorAll('input').length, 0);
      equal(doc.querySelectorAll('button').length, 0);
      const heading = doc.querySelector('h1');
      equal(heading.hasAttribute('onclick'), false);
    }],
    ['净化移除外链与外部图片，保留锚点与内嵌图片', () => {
      if (!hasDom) return;
      const doc = sanitizeGuideHtml(MALICIOUS);
      const external = Array.from(doc.querySelectorAll('a')).find(link => link.textContent === '外链');
      equal(Boolean(external), true, '外链元素应保留为文本链接');
      equal(external.hasAttribute('href'), false);
      equal(doc.querySelector('a[href="#src-safe"]').getAttribute('href'), '#src-safe');
      const images = Array.from(doc.querySelectorAll('img'));
      equal(images.some(img => (img.getAttribute('src') || '').startsWith('https://')), false);
      equal(images.some(img => (img.getAttribute('src') || '').startsWith('data:image/')), true);
    }],
    ['净化保留表格、details 与标题', () => {
      if (!hasDom) return;
      const doc = sanitizeGuideHtml(MALICIOUS);
      equal(doc.querySelectorAll('table.source-table').length, 1);
      equal(doc.querySelectorAll('details').length, 1);
      equal(doc.querySelector('h1').textContent, '标题');
    }],
    ['样式中的外部引用被清除', () => {
      if (!hasDom) return;
      const doc = sanitizeGuideHtml(MALICIOUS);
      const css = Array.from(doc.querySelectorAll('style')).map(style => style.textContent).join('\n');
      equal(/@import/i.test(css), false);
      equal(/url\(\s*['"]?https?:/i.test(css), false);
    }]
  ]
};