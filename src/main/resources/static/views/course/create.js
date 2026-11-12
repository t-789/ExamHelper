import { h } from '../../components/feedback.js';
import { COURSE_TYPES, validateCourseName, validateCourseType } from '../../model.js';

export function createCourseForm(options = {}) {
  const { api, store, onCreated, toast } = options;
  const nameInput = h('input', { type: 'text', id: 'course-name', maxlength: '60', placeholder: '例如：数据结构期末' });
  const typeSelect = h('select', { id: 'course-type' }, Object.entries(COURSE_TYPES).map(([value, label]) => (
    h('option', { value, text: label })
  )));
  const errorBox = h('p', { className: 'field-error', role: 'alert', hidden: 'hidden' });
  const button = h('button', { type: 'button', className: 'primary', text: '新建课程' });

  async function submit() {
    const name = nameInput.value.trim();
    const error = validateCourseName(name) || validateCourseType(typeSelect.value);
    if (error) {
      errorBox.textContent = error;
      errorBox.hidden = false;
      nameInput.focus();
      return;
    }
    errorBox.hidden = true;
    if (!store.acquire('course:create')) return;
    button.disabled = true;
    button.textContent = '创建中…';
    try {
      const course = await api.post('/api/courses', { name, type: typeSelect.value });
      if (typeof toast === 'function') toast('课程已创建');
      if (typeof onCreated === 'function') onCreated(course);
    } catch (caught) {
      errorBox.textContent = (caught && caught.message) || '创建失败，请稍后重试';
      errorBox.hidden = false;
    } finally {
      store.release('course:create');
      button.disabled = false;
      button.textContent = '新建课程';
    }
  }

  button.addEventListener('click', submit);
  nameInput.addEventListener('keydown', event => {
    if (event.key === 'Enter') submit();
  });

  return h('div', { className: 'course-form' }, [
    h('div', { className: 'field' }, [
      h('label', { className: 'small muted', for: 'course-name', text: '课程名称' }),
      nameInput
    ]),
    h('div', { className: 'field' }, [
      h('label', { className: 'small muted', for: 'course-type', text: '课程类型' }),
      typeSelect
    ]),
    button,
    errorBox
  ]);
}