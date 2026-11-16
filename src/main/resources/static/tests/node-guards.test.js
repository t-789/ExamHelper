import { test } from 'node:test';
import { readFileSync, readdirSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join, relative } from 'node:path';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');

function read(relativePath) {
  return readFileSync(join(root, relativePath), 'utf8');
}

function productionFiles(directory = root, collected = []) {
  for (const entry of readdirSync(directory, { withFileTypes: true })) {
    if (entry.name === 'tests' || entry.name === 'node_modules') continue;
    const full = join(directory, entry.name);
    if (entry.isDirectory()) productionFiles(full, collected);
    else if (entry.name.endsWith('.js') || entry.name.endsWith('.html')) collected.push(full);
  }
  return collected;
}

test('生产前端不写 localStorage/sessionStorage', () => {
  const offenders = productionFiles()
    .filter(file => /localStorage|sessionStorage/.test(readFileSync(file, 'utf8')))
    .map(file => relative(root, file));
  if (offenders.length) throw new Error(`发现浏览器存储写入：${offenders.join(', ')}`);
});

test('上传界面不提供多文件选择或单文件课件直传', () => {
  const upload = read('views/course/upload.js');
  const chunk = read('views/course/chunk-upload.js');
  if (/\bmultiple\b/.test(upload) || /\bmultiple\b/.test(chunk)) {
    throw new Error('上传界面不应出现 multiple 多文件选择');
  }
  if (/课件直传|单文件上传/.test(upload)) {
    throw new Error('上传界面不应提供单文件课件直传');
  }
});

test('网络轮询固定 1000ms，本地 ticker 也是 1000ms', () => {
  const polling = read('polling.js');
  if (!/Number\(options\.interval\)\s*:\s*1000/.test(polling)) {
    throw new Error('polling.js 默认网络轮询应为 1000ms');
  }
  const indexing = read('views/course/indexing.js');
  if (!/setInterval\([\s\S]*?,\s*1000\)/.test(indexing)) {
    throw new Error('索引本地 ticker 应为 1000ms');
  }
  const tickerBody = indexing.match(/ticker = setInterval\(\(\) => \{([\s\S]*?)\},\s*1000\)/);
  if (!tickerBody) throw new Error('未找到本地 ticker');
  if (/\.api\.|api\.get|api\.post/.test(tickerBody[1])) {
    throw new Error('本地 ticker 不应发起请求');
  }
  const status = read('views/task/status.js');
  if (/每\s*[23]\s*秒/.test(status)) {
    throw new Error('任务页不应声明 2/3 秒刷新');
  }
});

test('生产文案不含“排队中”“已取消”', () => {
  const offenders = productionFiles()
    .filter(file => /排队中|已取消/.test(readFileSync(file, 'utf8')))
    .map(file => relative(root, file));
  if (offenders.length) throw new Error(`发现禁用文案：${offenders.join(', ')}`);
});

test('不引入 CDN、前端框架或上传库', () => {
  const index = readFileSync(join(root, 'index.html'), 'utf8');
  if (/https?:\/\/[^"']+\.(js|css)/i.test(index)) {
    throw new Error('index.html 不应引用 CDN 资源');
  }
  const offenders = productionFiles()
    .filter(file => /node_modules|cdn\.|unpkg|jsdelivr/.test(readFileSync(file, 'utf8')))
    .map(file => relative(root, file));
  if (offenders.length) throw new Error(`发现外部前端依赖：${offenders.join(', ')}`);
});