import { h, replaceChildren, showError, showLoading, toast } from '../components/feedback.js';
import { friendlyError } from '../components/errors.js';
import {
  COURSE_TYPES,
  formatNumber,
  hasErrors,
  quotaSummary,
  validateCourseName,
  validateCourseType
} from '../model.js';

function courseItem(item) {
  const course = item.course || {};
  const typeLabel = COURSE_TYPES[course.type] || course.type || '未分类';
  return h('a', { className: 'course-item', href: `#/courses/${encodeURIComponent(course.id)}` }, [
    h('div', { className: 'grow' }, [
      h('div', { className: 'name', text: course.name || '未命名课程' }),
      h('div', {
        className: 'meta',
        text: `${formatNumber(item.documentCount)} 份资料 · ${formatNumber(item.chunkCount)} 个片段 · ${formatNumber(item.taskCount)} 个任务`
      })
    ]),
    h('span', { className: `badge ${String(course.type || '').toLowerCase()}`, text: typeLabel }),
    h('span', { className: 'muted', text: '→' })
  ]);
}

function quotaCard(quota) {
  if (!quota) {
    return h('section', { className: 'card' }, [
      h('h2', { text: '今日额度' }),
      h('p', { className: 'muted small', text: '额度信息暂时不可用，请稍后刷新。' })
    ]);
  }
  const summary = quotaSummary(quota);
  return h('section', { className: 'card' }, [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: '今日额度' }),
      h('span', { className: 'muted small', text: summary.date || '' })
    ]),
    h('h3', { text: '我的额度' }),
    h('div', { className: 'stats' }, [
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(summary.limit) }),
        h('div', { className: 'label', text: '今日可用额度（tokens）' })
      ]),
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(summary.used) }),
        h('div', { className: 'label', text: '今日已用' })
      ]),
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(summary.remaining) }),
        h('div', { className: 'label', text: '今日剩余' })
      ])
    ]),
    summary.server.available ? h('h3', { text: '全服务器额度' }) : null,
    summary.server.available ? h('div', { className: 'stats' }, [
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(summary.server.limit) }),
        h('div', { className: 'label', text: '服务器今日总额度' })
      ]),
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(summary.server.used) }),
        h('div', { className: 'label', text: '服务器今日已用' })
      ]),
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(summary.server.remaining) }),
        h('div', { className: 'label', text: '服务器今日剩余' })
      ])
    ]) : null,
    h('p', {
      className: 'muted small',
      text: '账号每日享有固定免费 token 额度，次日 0 点（北京时间）重置。'
    })
  ].filter(Boolean));
}

function createCourseCard(ctx, onCreated) {
  const nameInput = h('input', { type: 'text', id: 'course-name', maxlength: '60', placeholder: '例如：数据结构期末' });
  const typeSelect = h('select', { id: 'course-type' }, [
    h('option', { value: 'HARD', text: COURSE_TYPES.HARD }),
    h('option', { value: 'PASS', text: COURSE_TYPES.PASS }),
    h('option', { value: 'LOOKUP', text: COURSE_TYPES.LOOKUP })
  ]);
  const errorBox = h('p', { className: 'field-error', role: 'alert', hidden: 'hidden' });
  const button = h('button', { type: 'button', className: 'primary', text: '新建课程' });

  async function submit() {
    const name = nameInput.value.trim();
    const nameError = validateCourseName(name);
    const typeError = validateCourseType(typeSelect.value);
    if (nameError || typeError) {
      errorBox.textContent = nameError || typeError;
      errorBox.hidden = false;
      nameInput.focus();
      return;
    }
    errorBox.hidden = true;
    if (!ctx.store.acquire('course:create')) return;
    button.disabled = true;
    button.textContent = '创建中…';
    try {
      const course = await ctx.api.post('/api/courses', { name, type: typeSelect.value });
      toast('课程已创建');
      nameInput.value = '';
      onCreated(course);
    } catch (error) {
      const info = friendlyError(error, { title: '创建失败' });
      errorBox.textContent = info.message;
      errorBox.hidden = false;
      button.disabled = false;
      button.textContent = '新建课程';
    } finally {
      ctx.store.release('course:create');
    }
  }

  button.addEventListener('click', submit);
  nameInput.addEventListener('keydown', event => {
    if (event.key === 'Enter') submit();
  });

  return h('section', { className: 'card' }, [
    h('h2', { text: '新建课程' }),
    h('p', { className: 'muted small', text: '先选择课程类型，再上传该课程的资料。课程类型决定生成时的逐章 token 预算。' }),
    h('div', { className: 'course-form' }, [
      h('div', { className: 'field' }, [
        h('label', { className: 'small muted', for: 'course-name', text: '课程名称' }),
        nameInput
      ]),
      h('div', { className: 'field' }, [
        h('label', { className: 'small muted', for: 'course-type', text: '课程类型' }),
        typeSelect
      ]),
      button
    ]),
    errorBox
  ]);
}

export async function renderHome(ctx) {
  const { host, api, navigate } = ctx;
  showLoading(host, '正在加载课程…');
  let courses;
  let quota = null;
  try {
    const results = await Promise.all([
      api.get('/api/courses'),
      api.get('/api/me/quota').catch(() => null)
    ]);
    courses = results[0];
    quota = results[1];
  } catch (error) {
    const info = friendlyError(error, { title: '课程加载失败' });
    showError(host, error, {
      title: info.title,
      hint: info.detail || info.message,
      onRetry: () => renderHome(ctx)
    });
    return;
  }

  const list = Array.isArray(courses) ? courses : [];
  const grid = h('div', { className: 'grid' }, [
    h('section', { className: 'card' }, [
      h('h2', { text: '我的课程' }),
      list.length
        ? h('div', { className: 'course-list' }, list.map(courseItem))
        : h('div', { className: 'state state-empty' }, [
            h('p', { className: 'state-title', text: '还没有课程' }),
            h('p', { className: 'muted small', text: '在右侧新建课程后，即可上传 zip 课程资料。' })
          ])
    ]),
    h('div', {}, [
      quotaCard(quota),
      createCourseCard(ctx, course => navigate('course', { params: { id: course.id } }))
    ])
  ]);

  replaceChildren(host, h('div', {}, [
    h('div', { className: 'page-head' }, [
      h('div', {}, [
        h('h1', { text: `你好，${ctx.user && (ctx.user.displayName || ctx.user.username) || '同学'}` }),
        h('p', { className: 'muted small', text: '选择课程继续，或新建一门课程上传资料。' })
      ])
    ]),
    grid
  ]));
}