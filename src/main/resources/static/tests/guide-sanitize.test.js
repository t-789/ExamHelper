import { equal } from './assert.js';
import {
  extractSourceChunkId,
  isSafeAnchorHref,
  isSafeImageSrc
} from '../views/guide/sanitize.js';
import { countVisibleTopics, topicMatches } from '../views/guide/navigation.js';

export default {
  name: 'guide-sanitize',
  tests: [
    ['只允许页内锚点', () => {
      equal(isSafeAnchorHref('#sec-1'), true);
      equal(isSafeAnchorHref('#src-abc'), true);
      equal(isSafeAnchorHref('https://evil.example/x'), false);
      equal(isSafeAnchorHref('javascript:alert(1)'), false);
      equal(isSafeAnchorHref(''), false);
    }],
    ['图片只允许 data:image', () => {
      equal(isSafeImageSrc('data:image/png;base64,AAA'), true);
      equal(isSafeImageSrc('https://evil.example/a.png'), false);
      equal(isSafeImageSrc('/api/file.png'), false);
      equal(isSafeImageSrc(''), false);
    }],
    ['出处锚点解析 chunk id', () => {
      equal(extractSourceChunkId('#src-c_123'), 'c_123');
      equal(extractSourceChunkId('#src-c%201'), 'c 1');
      equal(extractSourceChunkId('#sec-1'), '');
      equal(extractSourceChunkId(''), '');
    }],
    ['搜索与优先级筛选组合', () => {
      const topic = { priority: '必会', text: '时间复杂度 分析' };
      equal(topicMatches(topic, '', 'all'), true);
      equal(topicMatches(topic, '复杂度', 'all'), true);
      equal(topicMatches(topic, '哈希表', 'all'), false);
      equal(topicMatches(topic, '', '必会'), true);
      equal(topicMatches(topic, '', '常考'), false);
      equal(topicMatches(topic, '复杂度', '常考'), false);
    }],
    ['匹配计数忽略空白关键词', () => {
      const topics = [
        { priority: '必会', text: 'a' },
        { priority: '常考', text: 'b' }
      ];
      equal(countVisibleTopics(topics, '   ', 'all'), 2);
      equal(countVisibleTopics(topics, 'a', 'all'), 1);
      equal(countVisibleTopics(topics, '', '常考'), 1);
      equal(countVisibleTopics([], 'a', 'all'), 0);
    }]
  ]
};