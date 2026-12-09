import { h, replaceChildren, showError, showLoading, toast } from '../../components/feedback.js';
import { confirmAction } from '../../components/confirm-dialog.js';
import { friendlyError } from '../../components/errors.js';
import { courseTypeLabel, tr } from '../../i18n.js';
import { formatNumber, projectImportState, projectIndexState } from '../../model.js';
import { renderUpload } from './upload.js';
import { renderDocumentsWithFilters } from './documents.js';
import { renderIndexing } from './indexing.js';
import { renderKnowledgeMap } from './knowledge-map.js';
import { renderGenerate } from './generate.js';
import { renderTasks } from './tasks.js';

export async function renderCourse(ctx) {
  const { host, api, route } = ctx;
  const courseId = route.params.id;
  showLoading(host, tr('正在加载课程…', 'Loading course…'));

  let payload;
  let indexStatusError = null;
  try {
    const results = await Promise.all([
      api.get('/api/courses'),
      api.get(`/api/courses/${courseId}/stats`).catch(() => null),
      api.get(`/api/courses/${courseId}/documents`).catch(() => []),
      api.get(`/api/courses/${courseId}/tasks`).catch(() => []),
      api.get(`/api/courses/${courseId}/import-status`).catch(() => null),
      api.get(`/api/courses/${courseId}/index-status`).catch(error => {
        indexStatusError = error;
        return null;
      }),
      api.get(`/api/courses/${courseId}/knowledge-map`).catch(() => null),
      api.get(`/api/courses/${courseId}/review-chapters`).catch(() => []),
      api.get(`/api/courses/${courseId}/map`).catch(() => [])
    ]);
    payload = {
      courses: results[0],
      stats: results[1],
      documents: results[2],
      tasks: results[3],
      importState: results[4],
      indexState: results[5],
      map: results[6],
      reviewChapters: results[7],
      flatMap: results[8]
    };
  } catch (error) {
    const info = friendlyError(error, { title: tr('课程加载失败', 'Failed to load course') });
    showError(host, error, {
      title: info.title,
      hint: info.detail || info.message,
      onRetry: () => renderCourse(ctx)
    });
    return;
  }

  const courses = Array.isArray(payload.courses) ? payload.courses : [];
  const entry = courses.find(item => item.course && item.course.id === courseId);
  if (!entry) {
    showError(host, { message: tr('课程不存在或你没有访问权限。', 'This course does not exist or you do not have access.') }, {
      title: tr('无法打开课程', 'Cannot Open Course'),
      retryLabel: tr('返回首页', 'Back to Home'),
      onRetry: () => ctx.navigate('home')
    });
    return;
  }

  const course = entry.course;
  const reload = () => renderCourse(ctx);
  const deleteButton = h('button', {
    type: 'button', className: 'small danger', text: tr('删除课程', 'Delete Course'),
    onclick: async () => {
      if (deleteButton.disabled) return;
      deleteButton.disabled = true;
      try {
        const confirmed = await confirmAction({
          title: tr('确认删除课程？', 'Delete this course?'),
          message: tr(
            `将永久删除“${course.name}”的资料、索引、所有历史任务和指南。已消耗 token 不退还。`,
            `This will permanently delete "${course.name}" along with its files, index, task history, and guides. Consumed tokens will not be refunded.`
          ),
          confirmLabel: tr('删除课程', 'Delete Course'),
          cancelLabel: tr('保留课程', 'Keep Course'),
          danger: true
        });
        if (!confirmed) return;
        await api.del(`/api/courses/${encodeURIComponent(courseId)}`);
        ctx.store.clearDraft(`generate:${courseId}`);
        ctx.polling.stopAll();
        toast(tr('课程已删除', 'Course deleted'));
        ctx.navigate('home');
      } catch (error) {
        toast(friendlyError(error, { title: tr('删除失败', 'Delete failed') }).message);
      } finally { deleteButton.disabled = false; }
    }
  });
  const sections = {
    upload: h('section', { className: 'card' }),
    documents: h('section', { className: 'card' }),
    indexing: h('section', { className: 'card' }),
    map: h('section', { className: 'card' }),
    generate: h('section', { className: 'card' }),
    tasks: h('section', { className: 'card' })
  };

  const docNum = payload.stats ? payload.stats.documents : entry.documentCount;
  const chunkNum = payload.stats ? payload.stats.chunks : entry.chunkCount;
  const statsLine = tr(
    `${formatNumber(docNum)} 份资料 · ${formatNumber(chunkNum)} 个片段`,
    `${formatNumber(docNum)} files · ${formatNumber(chunkNum)} chunks`
  );

  replaceChildren(host, [
    h('div', { className: 'page-head' }, [
      h('div', {}, [
        h('div', { className: 'row' }, [
          h('a', { className: 'small', href: '#/home', text: tr('← 我的课程', '← My Courses') }),
          h('span', { className: `badge ${String(course.type || '').toLowerCase()}`, text: courseTypeLabel(course.type) })
        ]),
        h('h1', { text: course.name || tr('课程', 'Course') }),
        h('p', { className: 'muted small', text: statsLine })
      ]),
      deleteButton
    ]),
    sections.upload,
    sections.documents,
    sections.indexing,
    sections.map,
    sections.generate,
    sections.tasks
  ]);

  try {
    renderUpload(sections.upload, ctx, course, {
      importState: projectImportState(payload.importState || {}),
      onChanged: reload
    });
  } catch (error) {
    replaceChildren(sections.upload, h('div', { className: 'notice notice-error', text: friendlyError(error).message }));
  }

  try {
    renderDocumentsWithFilters(sections.documents, payload.documents, {
      api: ctx.api,
      polling: ctx.polling,
      onChanged: reload
    });
  } catch (error) {
    replaceChildren(sections.documents, h('div', { className: 'notice notice-error', text: friendlyError(error).message }));
  }

  try {
    renderIndexing(sections.indexing, ctx, course, {
      indexState: projectIndexState(payload.indexState || {}),
      indexStatusError,
      onChanged: reload
    });
  } catch (error) {
    replaceChildren(sections.indexing, h('div', { className: 'notice notice-error', text: friendlyError(error).message }));
  }

  try {
    renderKnowledgeMap(sections.map, ctx, course, {
      map: payload.map || {},
      flatMap: payload.flatMap || []
    });
  } catch (error) {
    replaceChildren(sections.map, h('div', { className: 'notice notice-error', text: friendlyError(error).message }));
  }

  try {
    renderGenerate(sections.generate, ctx, course, {
      stats: payload.stats || {},
      indexState: projectIndexState(payload.indexState || {}),
      chapters: payload.reviewChapters || [],
      documents: payload.documents || []
    });
  } catch (error) {
    replaceChildren(sections.generate, h('div', { className: 'notice notice-error', text: friendlyError(error).message }));
  }

  try {
    renderTasks(sections.tasks, payload.tasks, { api, onChanged: reload });
  } catch (error) {
    replaceChildren(sections.tasks, h('div', { className: 'notice notice-error', text: friendlyError(error).message }));
  }
}
