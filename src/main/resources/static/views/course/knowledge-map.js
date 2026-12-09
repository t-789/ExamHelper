import { h, replaceChildren } from '../../components/feedback.js';
import { priorityLabel, tr } from '../../i18n.js';
import { formatNumber } from '../../model.js';

const PRIORITY_CLASS = { 必会: 'must', 常考: 'often', 了解: 'know', 查表定位: 'lookup' };

function nodeTitle(node, index) {
  const raw = node && (node.name ?? node.title ?? node.chapter ?? node.heading
    ?? node.summary ?? node.point);
  return String(raw ?? '').trim() || tr(`第 ${index + 1} 项`, `Item ${index + 1}`);
}

function nodeChildren(node) {
  if (!node) return [];
  if (Array.isArray(node.children)) return node.children;
  if (Array.isArray(node.sections)) return node.sections;
  if (Array.isArray(node.points)) return node.points;
  return [];
}

function leafMeta(node, source) {
  const parts = [];
  if (node.locKind) parts.push(`${node.locKind} ${node.locStart}`);
  if (source) parts.push(source);
  return parts.join(' · ');
}

function renderNode(node, index, depth, source) {
  const children = nodeChildren(node);
  const label = nodeTitle(node, index);
  const tokens = node && (node.estTokens ?? node.tokens);
  const meta = tokens ? tr(`约 ${formatNumber(tokens)} tokens`, `~${formatNumber(tokens)} tokens`) : '';
  if (!children.length) {
    const priority = String(node.priority || '').trim();
    const location = leafMeta(node, source);
    const extra = [location, meta].filter(Boolean).join(' · ');
    return h('li', { className: `tree-leaf depth-${depth}` }, [
      h('div', { className: 'row space-between' }, [
        h('span', { text: label }),
        priority
          ? h('span', { className: `badge ${PRIORITY_CLASS[priority] || 'know'}`, text: priorityLabel(priority) })
          : null
      ].filter(Boolean)),
      extra ? h('span', { className: 'muted small', text: extra }) : null
    ].filter(Boolean));
  }
  const nextSource = node && node.documentPath
    ? (node.name || node.documentPath) : source;
  return h('li', { className: `tree-branch depth-${depth}` }, [
    h('details', {}, [
      h('summary', {}, [
        h('span', { text: label }),
        h('span', {
          className: 'muted small',
          text: tr(` · ${children.length} 项${meta}`, ` · ${children.length} items${meta ? ` · ${meta}` : ''}`)
        })
      ]),
      h('ul', {}, children.map((child, childIndex) => renderNode(child, childIndex, depth + 1, nextSource)))
    ])
  ]);
}

export function renderKnowledgeMap(container, ctx, course, options = {}) {
  const map = options.map || {};
  const flat = Array.isArray(options.flatMap) ? options.flatMap : [];
  const tree = map.tree || null;
  const children = [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: tr('知识地图', 'Knowledge Map') }),
      h('span', {
        className: 'muted small',
        text: map.version
          ? tr(
            `v${map.version} · ${map.source || 'RULE'} · ${formatNumber(map.chunkCount)} 片段 · 约 ${formatNumber(map.estTokens)} tokens`,
            `v${map.version} · ${map.source || 'RULE'} · ${formatNumber(map.chunkCount)} chunks · ~${formatNumber(map.estTokens)} tokens`
          )
          : ''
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
          h('span', { text: item.name || tr('未命名章节', 'Untitled Chapter') }),
          h('span', {
            className: 'muted small',
            text: tr(
              ` · ${formatNumber(item.chunks)} 片段 · ${formatNumber(item.documents)} 份资料 · 约 ${formatNumber(item.estTokens)} tokens`,
              ` · ${formatNumber(item.chunks)} chunks · ${formatNumber(item.documents)} files · ~${formatNumber(item.estTokens)} tokens`
            )
          })
        ]),
        h('div', { className: 'muted small', text: (item.files || []).join(tr('、', ', ')) || tr('无来源文件', 'No source files') })
      ])
    ]))));
  } else {
    children.push(h('p', {
      className: 'muted small',
      text: tr('索引完成后会显示章节、知识点与来源文件。', 'Chapters, key concepts, and source mappings will appear after indexing.')
    }));
  }

  if (flat.length && rootNodes.length) {
    children.push(h('details', { className: 'flat-map' }, [
      h('summary', { className: 'small', text: tr('章节概览（平铺）', 'Flat Chapter Overview') }),
      h('ul', { className: 'tree' }, flat.map(item => h('li', {}, [
        h('span', { text: item.name || tr('未命名章节', 'Untitled Chapter') }),
        h('span', {
          className: 'muted small',
          text: tr(
            ` · ${formatNumber(item.chunks)} 片段 · 约 ${formatNumber(item.estTokens)} tokens`,
            ` · ${formatNumber(item.chunks)} chunks · ~${formatNumber(item.estTokens)} tokens`
          )
        })
      ])))
    ]));
  }

  replaceChildren(container, children);
}