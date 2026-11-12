import { equal } from './assert.js';
import { guideFileName } from '../views/guide/download.js';

export default {
  name: 'guide-download',
  tests: [
    ['文件名包含课程名与任务标识', () => {
      equal(guideFileName('数据结构与算法', 'abcdef123456', 'DONE'), '数据结构与算法-abcdef12.html');
    }],
    ['部分完成文件名带状态后缀', () => {
      equal(guideFileName('操作系统', 'task-9', 'PARTIAL'), '操作系统-部分完成-task-9.html');
    }],
    ['非法字符被替换且长度受限', () => {
      const name = guideFileName('a/b:c*d?"e<f>g|h', 'x', 'DONE');
      equal(name.includes('/'), false);
      equal(name.includes(':'), false);
      equal(name.includes('*'), false);
      equal(name.includes('?'), false);
      equal(name.includes('<'), false);
      equal(name.includes('>'), false);
      equal(name.includes('|'), false);
      equal(name.endsWith('-x.html'), true);
    }],
    ['空课程名回退默认值', () => {
      equal(guideFileName('', 't1', 'DONE'), '复习指南-t1.html');
      equal(guideFileName('   ', '', 'DONE'), '复习指南.html');
    }]
  ]
};