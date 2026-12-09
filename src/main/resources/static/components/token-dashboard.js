import { h, replaceChildren } from './feedback.js';
import { chartTable } from '../charts.js';
import { tr } from '../i18n.js';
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
        h('h2', { text: scope === 'course' ? tr('课程 token 看板', 'Course Token Dashboard') : tr('token 看板', 'Token Efficiency Dashboard') })
      ])
    ];

    if (error) {
      children.push(h('div', { className: 'notice notice-error', role: 'alert' }, [
        h('strong', { text: tr('看板加载失败', 'Failed to load dashboard') }),
        h('p', { className: 'notice-message', text: error.message || tr('请稍后重试。', 'Please try again later.') })
      ]));
      replaceChildren(host, children);
      return;
    }

    if (!view.hasData) {
      children.push(h('p', { className: 'muted small', text: tr('暂无 token 用量，尚未记录到模型调用。', 'No token usage recorded yet.') }));
    }

    children.push(h('div', { className: 'stats' }, [
      stat(formatNumber(view.input), tr('输入 tokens', 'Prompt Tokens')),
      stat(formatNumber(view.cacheHit), tr('缓存命中 tokens', 'Cache Hit Tokens')),
      stat(formatNumber(view.output), tr('输出 tokens', 'Completion Tokens')),
      stat(formatNumber(view.total), tr('总消耗（输入+输出）', 'Total Tokens')),
      stat(formatNumber(view.calls), tr('调用次数', 'LLM Calls')),
      stat(view.cacheRate === null ? '—' : formatPercent(view.cacheRate), tr('缓存命中率', 'Cache Hit Rate'))
    ]));

    if (scope === 'course') {
      children.push(h('p', {
        className: 'muted small',
        text: tr(
          `索引 ${formatNumber(view.indexTokens)} tokens · 任务 ${formatNumber(view.taskTokens)} tokens`,
          `Indexing ${formatNumber(view.indexTokens)} tokens · Generation ${formatNumber(view.taskTokens)} tokens`
        )
      }));
    }


    if (view.byChapter.length) {
      children.push(h('h3', { text: tr('按章节', 'By Chapter') }));
      children.push(chartTable(view.byChapter, { labelHeader: tr('章节', 'Chapter') }));
    }

    if (view.byAgent.length) {
      children.push(h('h3', { text: tr('按 Agent', 'By Agent') }));
      children.push(chartTable(view.byAgent, { labelHeader: 'Agent' }));
    }

    if (!view.byChapter.length && !view.byAgent.length) {
      children.push(h('p', { className: 'muted small', text: tr('暂无分组数据。', 'No breakdown data available.') }));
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
    replaceChildren(host, h('p', { className: 'muted small', text: tr('正在加载 token 看板…', 'Loading token dashboard…') }));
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
