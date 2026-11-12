import { h, replaceChildren } from '../../components/feedback.js';
import { formatNumber } from '../../model.js';

function nodeTitle(node, index) {
  const raw = node && (node.name ?? node.title ?? node.chapter ?? node.heading);
  return String(raw ?? '').trim() || `第 ${index + 1} 项`;
}

function nodeChildren(node) {
  if (!node) return [];
  if (Array.isArray(node.children)) return node.children;
  if (Array.isArray(node.sections)) return node.sections;
  if (Array.isArray(node.points)) return node.points;
  return [];
}

function renderNode(node, index, depth) {
  const children = nodeChildren(node);
  const label = nodeTitle(node, index);
  const tokens = node && (node.estTokens ?? node.tokens);
  const meta = tokens ? ` · 约 ${formatNumber(tokens)} tokens` : '';
  if (!children.length) {
    return h('li', { className: `tree-leaf depth-${depth}` }, [
      h('span', { text: label }),
      meta ? h('span', { className: 'muted small', text: meta }) : null
    ]);
  }
  return h('li', { className: `tree-branch depth-${depth}` }, [
    h('details', {}, [
      h('summary', {}, [
        h('span', { text: label }),
        h('span', { className: 'muted small', text: ` · ${children.length} 项${meta}` })
      ]),
      h('ul', {}, children.map((child, childIndex) => renderNode(child, childIndex, depth + 1)))
    ])
  ]);
}

export function renderKnowledgeMap(container, ctx, course, options = {}) {
  const map = options.map || {};
  const flat = Array.isArray(options.flatMap) ? options.flatMap : [];
  const tree = map.tree || null;
  const children = [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: '知识地图' }),
      h('span', {
        className: 'muted small',
        text: map.version ? `v${map.version} · ${map.source || 'RULE'} · ${formatNumber(map.chunkCount)} 片段 · 约 ${formatNumber(map.estTokens)} tokens` : ''
      })
    ])
  ];

  const rootNodes = tree
    ? (Array.isArray(tree) ? tree : (tree.children || tree.chapters || tree.sections || []))
    : [];
  if (rootNodes.length) {
    children.push(h('ul', { className: 'tree' }, rootNodes.map((node, index) => renderNode(node, index, 0))));
  } else if (flat.length) {
    children.push(h('ul', { className: 'tree' }, flat.map(item => h('li', {}, [
      h('details', {}, [
        h('summary', {}, [
          h('span', { text: item.name || '未命名章节' }),
          h('span', { className: 'muted small', text: ` · ${formatNumber(item.chunks)} 片段 · ${formatNumber(item.documents)} 份资料 · 约 ${formatNumber(item.estTokens)} tokens` })
        ]),
        h('div', { className: 'muted small', text: (item.files || []).join('、') || '无来源文件' })
      ])
    ]))));
  } else {
    children.push(h('p', { className: 'muted small', text: '索引完成后会显示章节、知识点与来源文件。' }));
  }

  if (flat.length && rootNodes.length) {
    children.push(h('details', { className: 'flat-map' }, [
      h('summary', { className: 'small', text: '章节概览（平铺）' }),
      h('ul', { className: 'tree' }, flat.map(item => h('li', {}, [
        h('span', { text: item.name || '未命名章节' }),
        h('span', { className: 'muted small', text: ` · ${formatNumber(item.chunks)} 片段 · 约 ${formatNumber(item.estTokens)} tokens` })
      ])))
    ]));
  }

  replaceChildren(container, children);
}