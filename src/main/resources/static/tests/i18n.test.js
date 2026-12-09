import { equal } from './assert.js';
import {
  courseTypeLabel,
  docStatusLabel,
  getLang,
  isEn,
  onLangChange,
  priorityLabel,
  setLang,
  taskStatusLabel,
  toggleLang,
  tr
} from '../i18n.js';
import { validateCourseType } from '../model.js';

function memoryStorage() {
  const map = new Map();
  return {
    getItem: key => (map.has(key) ? map.get(key) : null),
    setItem: (key, val) => map.set(key, String(val))
  };
}

export default {
  name: 'i18n',
  tests: [
    ['默认中文且可切换英文并触发订阅回调', () => {
      const storage = memoryStorage();
      setLang('zh', storage);
      const events = [];
      const off = onLangChange(lang => events.push(lang));
      try {
        equal(getLang(), 'zh');
        equal(isEn(), false);
        equal(tr('我的课程', 'My Courses'), '我的课程');
        equal(toggleLang(storage), 'en');
        equal(isEn(), true);
        equal(storage.getItem('examhelper:lang'), 'en');
        equal(tr('我的课程', 'My Courses'), 'My Courses');
        equal(events.length, 1);
        equal(events[0], 'en');
      } finally {
        off();
        setLang('zh', storage);
      }
    }],
    ['支持 HUMANITIES 课程类型与双语标签映射', () => {
      const storage = memoryStorage();
      setLang('zh', storage);
      try {
        equal(validateCourseType('HUMANITIES'), null);
        equal(courseTypeLabel('HUMANITIES'), '人文/伦理讨论课');
        equal(priorityLabel('必会'), '必会');
        setLang('en', storage);
        equal(courseTypeLabel('HUMANITIES'), 'Humanities / Ethics Seminar');
        equal(priorityLabel('必会'), 'Core');
        equal(priorityLabel('常考'), 'High-Freq');
        equal(priorityLabel('了解'), 'Context');
        equal(priorityLabel('查表定位'), 'Ref');
        equal(docStatusLabel('OK'), 'Parsed');
        equal(taskStatusLabel('DONE'), 'Completed');
      } finally {
        setLang('zh', storage);
      }
    }]
  ]
};
