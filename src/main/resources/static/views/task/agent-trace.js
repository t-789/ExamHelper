import { h, replaceChildren } from '../../components/feedback.js';
import { formatNumber, projectChapters } from '../../model.js';

function chapterTraceStats(traces) {
  const byChapter = new Map();
  let writerCalls = 0;
  let writerInput = 0;
  let writerOutput = 0;
  let writerCache = 0;
  let reviewerCalls = 0;
  let totalCalls = 0;

  (Array.isArray(traces) ? traces : []).forEach(trace => {
    if (!trace) return;
    totalCalls += 1;
    const chapter = String(trace.chapter || '').trim();
    const agent = String(trace.agent || '').trim();
    const prompt = Number(trace.promptTokens || 0);
    const completion = Number(trace.completionTokens || 0);
    const cacheHit = Number(trace.cacheHitTokens || 0);
    const latency = Number(trace.latencyMs || 0);
    const success = trace.success !== false;

    if (!byChapter.has(chapter)) {
      byChapter.set(chapter, {
        writerCalls: 0,
        writerSuccess: 0,
        reviewerCalls: 0,
        promptTokens: 0,
        completionTokens: 0,
        cacheHitTokens: 0,
        latencyMs: 0
      });
    }
    const bucket = byChapter.get(chapter);
    bucket.promptTokens += prompt;
    bucket.completionTokens += completion;
    bucket.cacheHitTokens += cacheHit;
    bucket.latencyMs += latency;

    if (agent === 'Reviewer') {
      reviewerCalls += 1;
      bucket.reviewerCalls += 1;
    } else if (agent.startsWith('Writer') || !agent) {
      writerCalls += 1;
      bucket.writerCalls += 1;
      if (success) bucket.writerSuccess += 1;
      writerInput += prompt;
      writerOutput += completion;
      writerCache += cacheHit;
    }
  });

  return {
    byChapter,
    writerCalls,
    writerInput,
    writerOutput,
    writerCache,
    reviewerCalls,
    totalCalls
  };
}

export function buildAgentTraceModel(detail) {
  const task = (detail && detail.task) || {};
  const plan = (detail && detail.plan) || null;
  const planChapters = Array.isArray(plan && plan.chapters) ? plan.chapters : [];
  const sections = Array.isArray(detail && detail.sections) ? detail.sections : [];
  const traces = Array.isArray(detail && detail.traces) ? detail.traces : [];
  const practices = Array.isArray(detail && detail.practices) ? detail.practices : [];

  const runningIndices = Array.isArray(detail && detail.runningChapterIndices)
    ? detail.runningChapterIndices : null;
  const projected = projectChapters(plan, sections, task.status, task.stopReason, runningIndices);
  const sectionByIdx = new Map(sections.map(s => [Number(s.idx), s]));
  const sectionByName = new Map(sections.map(s => [String(s.chapter || ''), s]));
  const planByName = new Map(planChapters.map(c => [String(c.chapter || c.title || ''), c]));
  const practiceCountByChapter = new Map();
  practices.forEach(item => {
    const key = String((item && item.chapterKey) || '');
    if (!key) return;
    practiceCountByChapter.set(key, (practiceCountByChapter.get(key) || 0) + 1);
  });

  const traceSummary = chapterTraceStats(traces);

  const chapterRows = (projected.length ? projected : sections.map((s, index) => ({
    idx: s.idx !== undefined ? Number(s.idx) : index,
    title: s.chapter || `第 ${index + 1} 章`,
    state: 'DONE',
    label: '已完成',
    memory: s.memory || ''
  }))).map((chapter, index) => {
    const planItem = planByName.get(chapter.title) || planChapters[index] || null;
    const chunkCount = Array.isArray(planItem && planItem.chunkIds)
      ? planItem.chunkIds.length
      : planItem && planItem.citations && typeof planItem.citations === 'object'
        ? Object.keys(planItem.citations).length
        : 0;
    const section = sectionByIdx.get(chapter.idx) || sectionByName.get(chapter.title) || null;
    const memoryChars = String((section && section.memory) || chapter.memory || '').trim().length;
    const stats = traceSummary.byChapter.get(chapter.title) || {
      writerCalls: 0,
      writerSuccess: 0,
      reviewerCalls: 0,
      promptTokens: 0,
      completionTokens: 0,
      cacheHitTokens: 0,
      latencyMs: 0
    };
    const rewriteCount = Math.max(0, stats.writerSuccess - 1);
    return {
      idx: chapter.idx,
      chapter: chapter.title,
      state: chapter.state,
      label: chapter.label,
      retrievedChunks: chunkCount,
      writerCalls: stats.writerCalls,
      rewriteCount,
      reviewerCalls: stats.reviewerCalls,
      writerTokens: stats.promptTokens + stats.completionTokens,
      cacheHitTokens: stats.cacheHitTokens,
      memoryChars,
      practiceCount: practiceCountByChapter.get(chapter.title) || 0,
      latencyMs: stats.latencyMs
    };
  });

  const totalRetrieved = chapterRows.reduce((sum, item) => sum + item.retrievedChunks, 0);
  const totalRewrites = chapterRows.reduce((sum, item) => sum + item.rewriteCount, 0);
  const memoryCount = chapterRows.filter(item => item.memoryChars > 0).length;

  const stages = [
    {
      name: 'Planner 规划',
      summary: planChapters.length ? `拆分为 ${planChapters.length} 章` : '等待规划',
      active: planChapters.length > 0
    },
    {
      name: 'Retriever 检索',
      summary: totalRetrieved ? `按需精选 ${totalRetrieved} 个片段` : '待检索片段',
      active: totalRetrieved > 0
    },
    {
      name: 'Writer 生成',
      summary: traceSummary.writerCalls
        ? `${traceSummary.writerCalls} 次生成 · ${memoryCount} 章跨章记忆`
        : `${sections.length} 章已落库`,
      active: traceSummary.writerCalls > 0 || sections.length > 0
    },
    {
      name: 'Reviewer 复核',
      summary: traceSummary.reviewerCalls
        ? `${traceSummary.reviewerCalls} 次复核${totalRewrites ? ` · 重写 ${totalRewrites} 次` : ''}`
        : '规则校验 / 按需复核',
      active: traceSummary.reviewerCalls > 0 || sections.length > 0
    },
    {
      name: 'Assembler 拼装',
      summary: sections.length
        ? `已组装 ${sections.length} 章${practices.length ? ` · ${practices.length} 题` : ''}`
        : '等待章节落库',
      active: sections.length > 0
    }
  ];

  return {
    stages,
    chapters: chapterRows,
    totalCalls: traceSummary.totalCalls,
    totalRetrieved,
    totalRewrites,
    hasData: chapterRows.length > 0 || traceSummary.totalCalls > 0
  };
}

function formatLatency(ms) {
  const value = Number(ms || 0);
  if (!value) return '—';
  return value >= 1000 ? `${(value / 1000).toFixed(1)}s` : `${value}ms`;
}

export function renderAgentTrace(container, detail, openPanels = null) {
  const model = buildAgentTraceModel(detail);
  const header = h('div', { className: 'row space-between' }, [
    h('h2', { text: '多 Agent 协作轨迹' }),
    h('span', {
      className: 'muted small',
      text: model.totalCalls
        ? `共 ${model.chapters.length} 章 · ${model.totalCalls} 次模型调用`
        : `${model.chapters.length} 章流水线`
    })
  ]);

  if (!model.hasData) {
    replaceChildren(container, [
      header,
      h('p', { className: 'muted small', text: '任务开始规划后，会在此展示各 Agent 协同执行轨迹。' })
    ]);
    return;
  }

  const pipeline = h('div', { className: 'agent-pipeline' }, model.stages.map(stage => h('div', {
    className: `agent-stage${stage.active ? ' active' : ''}`
  }, [
    h('div', { className: 'agent-stage-name', text: stage.name }),
    h('div', { className: 'agent-stage-meta muted small', text: stage.summary })
  ])));

  const rows = model.chapters.map(item => h('tr', {}, [
    h('td', { text: `${item.idx + 1}. ${item.chapter}` }),
    h('td', { text: item.retrievedChunks ? `${item.retrievedChunks} 片段` : '—' }),
    h('td', {
      text: item.writerCalls
        ? `${item.writerCalls} 次${item.rewriteCount ? `（含重写 ${item.rewriteCount}）` : ''}`
        : item.label
    }),
    h('td', { text: item.memoryChars ? `${formatNumber(item.memoryChars)} 字` : '—' }),
    h('td', { text: item.reviewerCalls ? `${item.reviewerCalls} 次复核` : '规则校验' }),
    h('td', {
      text: item.writerTokens
        ? `${formatNumber(item.writerTokens)}${item.cacheHitTokens ? `（缓存 ${formatNumber(item.cacheHitTokens)}）` : ''}`
        : '—'
    }),
    h('td', { text: formatLatency(item.latencyMs) })
  ]));

  const key = 'agent-trace';
  const isOpen = openPanels instanceof Set && openPanels.has(key);
  const details = h('details', {
    className: 'agent-trace-details',
    'data-panel-key': key,
    open: isOpen ? '' : null
  }, [
    h('summary', {
      className: 'small',
      text: `查看按章多 Agent 协作明细（检索 ${model.totalRetrieved} 片段 · 模型调用 ${model.totalCalls} 次）`
    }),
    h('div', { className: 'table-wrap' }, [
      h('table', { className: 'agent-trace-table' }, [
        h('thead', {}, [
          h('tr', {}, [
            h('th', { text: '章节' }),
            h('th', { text: 'Retriever 片段' }),
            h('th', { text: 'Writer 生成' }),
            h('th', { text: 'section_memory' }),
            h('th', { text: 'Reviewer 复核' }),
            h('th', { text: 'Token 消耗' }),
            h('th', { text: '耗时' })
          ])
        ]),
        h('tbody', {}, rows)
      ])
    ])
  ]);
  details.open = isOpen;
  details.addEventListener('toggle', () => {
    if (!(openPanels instanceof Set)) return;
    const expanded = Boolean(details.open || details.hasAttribute('open'));
    if (expanded) openPanels.add(key);
    else openPanels.delete(key);
  });

  replaceChildren(container, [header, pipeline, details]);
}
