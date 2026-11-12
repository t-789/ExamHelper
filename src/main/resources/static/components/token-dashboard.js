import { h, replaceChildren } from './feedback.js';
import { chartTable, createBarChart } from '../charts.js';
import {
  computeTokenTotals,
  formatNumber,
  formatPercent,
  savingRate,
  toFiniteNonNegative
} from '../model.js';

export function normalizeGroups(groups) {
  return (Array.isArray(groups) ? groups : []).map(group => {
    const totals = computeTokenTotals(group);
    return {
      key: String(group.key ?? group.label ?? ''),
      label: String(group.key ?? group.label ?? '未命名'),
      input: totals.input,
      output: totals.output,
      total: totals.total,
      calls: totals.calls,
      cacheHit: totals.cacheHit
    };
  }).filter(group => group.key);
}

export function tokenViewState(data, basis) {
  const source = data || {};
  const totals = computeTokenTotals(source);
  const actual = source.actualTokens === undefined || source.actualTokens === null
    ? totals.total
    : toFiniteNonNegative(source.actualTokens);
  const baseline = toFiniteNonNegative(source.baselineTokens);
  const rate = source.savingRate === undefined || source.savingRate === null || !Number.isFinite(Number(source.savingRate))
    ? savingRate(actual, baseline)
    : Number(source.savingRate);
  const cacheRate = source.cacheRate === undefined || source.cacheRate === null || !Number.isFinite(Number(source.cacheRate))
    ? (totals.input > 0 ? totals.cacheHit / totals.input : null)
    : Number(source.cacheRate);
  return {
    basis: basis || source.basis || 'CLEAN',
    input: totals.input,
    cacheHit: totals.cacheHit,
    output: totals.output,
    total: actual,
    calls: totals.calls,
    baseline,
    remaining: toFiniteNonNegative(source.remaining),
    savingRate: rate,
    cacheRate,
    byAgent: normalizeGroups(source.byAgent),
    byChapter: normalizeGroups(source.byChapter),
    indexTokens: toFiniteNonNegative(source.indexTokens),
    taskTokens: toFiniteNonNegative(source.taskTokens),
    hasData: totals.input > 0 || totals.output > 0 || actual > 0 || baseline > 0
  };
}

export function renderTokenDashboard(container, options = {}) {
  const { api, scope = 'task', id } = options;
  let basis = options.basis || 'CLEAN';
  let generation = 0;
  const host = h('div', { className: 'token-dashboard' });
  replaceChildren(container, host);

  function endpoint() {
    return scope === 'course'
      ? `/api/courses/${encodeURIComponent(id)}/dashboard?basis=${basis}`
      : `/api/tasks/${encodeURIComponent(id)}/tokens?basis=${basis}`;
  }

  function render(data, error) {
    const view = tokenViewState(data, basis);
    const children = [
      h('div', { className: 'row space-between' }, [
        h('h2', { text: scope === 'course' ? '课程 token 看板' : 'token 看板' }),
        h('div', { className: 'filters', role: 'group', 'aria-label': '基线口径' }, [
          h('button', {
            type: 'button',
            className: basis === 'CLEAN' ? 'small active' : 'small',
            text: '清洗基线 CLEAN',
            onclick: () => switchBasis('CLEAN')
          }),
          h('button', {
            type: 'button',
            className: basis === 'RAW' ? 'small active' : 'small',
            text: '原始基线 RAW',
            onclick: () => switchBasis('RAW')
          })
        ])
      ])
    ];

    if (error) {
      children.push(h('div', { className: 'notice notice-error', role: 'alert' }, [
        h('strong', { text: '看板加载失败' }),
        h('p', { className: 'notice-message', text: error.message || '请稍后重试。' })
      ]));
      replaceChildren(host, children);
      return;
    }

    if (!view.hasData) {
      children.push(h('p', { className: 'muted small', text: '暂无 token 用量。离线规则模式不调用 LLM，用量为 0。' }));
    }

    children.push(h('div', { className: 'stats' }, [
      stat(formatNumber(view.input), '输入 tokens'),
      stat(formatNumber(view.cacheHit), '缓存命中 tokens'),
      stat(formatNumber(view.output), '输出 tokens'),
      stat(formatNumber(view.total), '总消耗（输入+输出）'),
      stat(formatNumber(view.calls), '调用次数'),
      stat(view.cacheRate === null ? '—' : formatPercent(view.cacheRate), '缓存命中率'),
      stat(view.savingRate === null ? '—' : formatPercent(view.savingRate), basis === 'RAW' ? '相对 RAW 节省率' : '相对 CLEAN 节省率'),
      stat(formatNumber(view.baseline), '全量基线 tokens')
    ]));

    if (scope === 'course') {
      children.push(h('p', {
        className: 'muted small',
        text: `索引 ${formatNumber(view.indexTokens)} tokens · 任务 ${formatNumber(view.taskTokens)} tokens`
      }));
    }

    if (view.savingRate !== null && view.savingRate < 0) {
      children.push(h('div', { className: 'notice notice-warn' }, [
        h('strong', { text: '实际消耗高于基线' }),
        h('p', { className: 'notice-message', text: '当前结果保留了负节省率，没有截断为 0。' })
      ]));
    }

    if (view.byChapter.length) {
      children.push(h('h3', { text: '按章节' }));
      children.push(createBarChart(view.byChapter.map(group => ({
        label: group.label,
        value: group.total
      })), { title: '按章节 token 用量' }));
      children.push(chartTable(view.byChapter, { labelHeader: '章节' }));
    }

    if (view.byAgent.length) {
      children.push(h('h3', { text: '按 Agent' }));
      children.push(chartTable(view.byAgent, { labelHeader: 'Agent' }));
    }

    if (!view.byChapter.length && !view.byAgent.length) {
      children.push(h('p', { className: 'muted small', text: '暂无分组数据；离线模式或尚未发生调用时属正常。' }));
    }

    replaceChildren(host, children);
  }

  function stat(value, label) {
    return h('div', { className: 'stat' }, [
      h('div', { className: 'num', text: value }),
      h('div', { className: 'label', text: label })
    ]);
  }

  async function load() {
    const current = ++generation;
    replaceChildren(host, h('p', { className: 'muted small', text: '正在加载 token 看板…' }));
    try {
      const data = await api.get(endpoint());
      if (current !== generation) return;
      render(data, null);
    } catch (error) {
      if (current !== generation) return;
      render(null, error);
    }
  }

  function switchBasis(next) {
    if (basis === next) return;
    basis = next;
    load();
  }

  container._reloadTokenDashboard = load;
  load();
  return { reload: load, setBasis: switchBasis };
}