import { h, replaceChildren, showError, showLoading, toast } from '../components/feedback.js';
import { friendlyError } from '../components/errors.js';
import { courseTypeLabel, tr } from '../i18n.js';
import {
  formatNumber,
  quotaSummary,
  validateCourseName,
  validateCourseType
} from '../model.js';

function courseItem(item) {
  const course = item.course || {};
  const typeLabel = courseTypeLabel(course.type);
  return h('a', { className: 'course-item', href: `#/courses/${encodeURIComponent(course.id)}` }, [
    h('div', { className: 'grow' }, [
      h('div', { className: 'name', text: course.name || tr('未命名课程', 'Untitled Course') }),
      h('div', {
        className: 'meta',
        text: tr(
          `${formatNumber(item.documentCount)} 份资料 · ${formatNumber(item.chunkCount)} 个片段 · ${formatNumber(item.taskCount)} 个任务`,
          `${formatNumber(item.documentCount)} files · ${formatNumber(item.chunkCount)} chunks · ${formatNumber(item.taskCount)} tasks`
        )
      })
    ]),
    h('span', { className: `badge ${String(course.type || '').toLowerCase()}`, text: typeLabel }),
    h('span', { className: 'muted', text: '→' })
  ]);
}

function quotaCard(quota) {
  if (!quota) {
    return h('section', { className: 'card' }, [
      h('h2', { text: tr('今日额度', "Today's Token Quota") }),
      h('p', { className: 'muted small', text: tr('额度信息暂时不可用，请稍后刷新。', 'Quota details are temporarily unavailable. Please refresh later.') })
    ]);
  }
  const summary = quotaSummary(quota);
  return h('section', { className: 'card' }, [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: tr('今日额度', "Today's Token Quota") }),
      h('span', { className: 'muted small', text: summary.date || '' })
    ]),
    h('h3', { text: tr('我的额度', 'My Allowance') }),
    h('div', { className: 'stats' }, [
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(summary.limit) }),
        h('div', { className: 'label', text: tr('今日可用额度（tokens）', 'Daily Limit (tokens)') })
      ]),
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(summary.used) }),
        h('div', { className: 'label', text: tr('今日已用', 'Used Today') })
      ]),
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(summary.remaining) }),
        h('div', { className: 'label', text: tr('今日剩余', 'Remaining') })
      ])
    ]),
    summary.server.available ? h('h3', { text: tr('全服务器额度', 'Server-Wide Pool') }) : null,
    summary.server.available ? h('div', { className: 'stats' }, [
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(summary.server.limit) }),
        h('div', { className: 'label', text: tr('服务器今日总额度', 'Server Daily Cap') })
      ]),
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(summary.server.used) }),
        h('div', { className: 'label', text: tr('服务器今日已用', 'Server Used') })
      ]),
      h('div', { className: 'stat' }, [
        h('div', { className: 'num', text: formatNumber(summary.server.remaining) }),
        h('div', { className: 'label', text: tr('服务器今日剩余', 'Server Remaining') })
      ])
    ]) : null,
    h('p', {
      className: 'muted small',
      text: tr(
        '账号每日享有固定免费 token 额度，次日 0 点（北京时间）重置。',
        'Each account includes a daily token budget that resets at 00:00 Beijing Time to encourage responsible AI compute usage.'
      )
    })
  ].filter(Boolean));
}

function createCourseCard(ctx, onCreated) {
  const nameInput = h('input', {
    type: 'text',
    id: 'course-name',
    maxlength: '60',
    placeholder: tr('例如：数据结构期末', 'e.g., AI Ethics & Governance')
  });
  const typeSelect = h('select', { id: 'course-type' }, [
    h('option', { value: 'HARD', text: courseTypeLabel('HARD') }),
    h('option', { value: 'PASS', text: courseTypeLabel('PASS') }),
    h('option', { value: 'LOOKUP', text: courseTypeLabel('LOOKUP') }),
    h('option', { value: 'HUMANITIES', text: courseTypeLabel('HUMANITIES') })
  ]);
  const errorBox = h('p', { className: 'field-error', role: 'alert', hidden: 'hidden' });
  const button = h('button', { type: 'button', className: 'primary', text: tr('新建课程', 'Create Course') });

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
    button.textContent = tr('创建中…', 'Creating…');
    try {
      const course = await ctx.api.post('/api/courses', { name, type: typeSelect.value });
      toast(tr('课程已创建', 'Course created'));
      nameInput.value = '';
      onCreated(course);
    } catch (error) {
      const info = friendlyError(error, { title: tr('创建失败', 'Creation failed') });
      errorBox.textContent = info.message;
      errorBox.hidden = false;
      button.disabled = false;
      button.textContent = tr('新建课程', 'Create Course');
    } finally {
      ctx.store.release('course:create');
    }
  }

  button.addEventListener('click', submit);
  nameInput.addEventListener('keydown', event => {
    if (event.key === 'Enter') submit();
  });

  return h('section', { className: 'card' }, [
    h('h2', { text: tr('新建课程', 'New Course') }),
    h('p', {
      className: 'muted small',
      text: tr(
        '先选择课程类型，再上传该课程的资料。课程类型决定生成时的逐章 token 预算与知识结构。',
        'Select a course type before uploading materials. Course type adapts study guide structure, prompts, and token budget.'
      )
    }),
    h('div', { className: 'course-form' }, [
      h('div', { className: 'field' }, [
        h('label', { className: 'small muted', for: 'course-name', text: tr('课程名称', 'Course Name') }),
        nameInput
      ]),
      h('div', { className: 'field' }, [
        h('label', { className: 'small muted', for: 'course-type', text: tr('课程类型', 'Course Type') }),
        typeSelect
      ]),
      button
    ]),
    errorBox
  ]);
}

export async function renderHome(ctx) {
  const { host, api, navigate } = ctx;
  showLoading(host, tr('正在加载课程…', 'Loading courses…'));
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
    const info = friendlyError(error, { title: tr('课程加载失败', 'Failed to load courses') });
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
      h('h2', { text: tr('我的课程', 'My Courses') }),
      list.length
        ? h('div', { className: 'course-list' }, list.map(courseItem))
        : h('div', { className: 'state state-empty' }, [
            h('p', { className: 'state-title', text: tr('还没有课程', 'No courses yet') }),
            h('p', { className: 'muted small', text: tr('在右侧新建课程后，即可上传 zip 课程资料。', 'Create a course on the right to upload your zip archive of course materials.') })
          ])
    ]),
    h('div', {}, [
      quotaCard(quota),
      createCourseCard(ctx, course => navigate('course', { params: { id: course.id } }))
    ])
  ]);

  const userName = (ctx.user && (ctx.user.displayName || ctx.user.username)) || tr('同学', 'Student');
  replaceChildren(host, h('div', {}, [
    h('div', { className: 'page-head' }, [
      h('div', {}, [
        h('h1', { text: tr(`你好，${userName}`, `Welcome, ${userName}`) }),
        h('p', { className: 'muted small', text: tr('选择课程继续，或新建一门课程上传资料。', 'Open a course to continue studying, or create a new course to upload materials.') })
      ])
    ]),
    grid
  ]));
}