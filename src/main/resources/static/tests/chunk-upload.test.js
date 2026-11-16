import { equal } from './assert.js';
import {
  DEFAULT_CHUNK_SIZE,
  applyChunkAck,
  buildCreateSessionPayload,
  chunkByteRange,
  chunkCountFor,
  chunkProgressText,
  chunkSessionLabel,
  chunkSha256,
  confirmedCountOf,
  createClientToken,
  fileMetaOf,
  matchUploadSessions,
  missingChunkIndexes,
  normalizeConfirmedChunks,
  uploadErrorText,
  uploadFileInChunks
} from '../views/course/chunk-upload.js';

function fakeFile(size, name = '资料.zip', lastModified = 1700000000000) {
  return {
    name,
    size,
    lastModified,
    slice(start, end) {
      return {
        async arrayBuffer() {
          return new Uint8Array(end - start).buffer;
        }
      };
    }
  };
}

function fakeSession(overrides = {}) {
  return {
    uploadId: 'up-1',
    fileName: '资料.zip',
    fileSize: 10,
    lastModified: 1700000000000,
    chunkSize: 4,
    totalChunks: 3,
    confirmedChunks: [],
    ...overrides
  };
}

export default {
  name: 'chunk-upload',
  tests: [
    ['分片数、字节区间与最后一片大小', () => {
      equal(chunkCountFor(10, 4), 3);
      equal(chunkCountFor(12, 4), 3);
      equal(chunkCountFor(0, 4), 0);
      equal(DEFAULT_CHUNK_SIZE, 8 * 1024 * 1024);
      equal(chunkByteRange(0, 10, 4).start, 0);
      equal(chunkByteRange(0, 10, 4).end, 4);
      equal(chunkByteRange(2, 10, 4).end, 10);
      equal(chunkByteRange(3, 10, 4), null);
      equal(chunkByteRange(-1, 10, 4), null);
    }],
    ['已确认分片去重、过滤非法序号并计算缺失片', () => {
      equal(JSON.stringify(normalizeConfirmedChunks([2, 0, 2, 9, -1, '1'], 5)), JSON.stringify([0, 1, 2]));
      equal(JSON.stringify(missingChunkIndexes(5, [0, 2, 2, 9, -1])), JSON.stringify([1, 3, 4]));
      equal(missingChunkIndexes(0, [0]).length, 0);
      equal(chunkProgressText(2, 5), '已确认 2/5 个分片');
      equal(chunkProgressText(9, 5), '已确认 5/5 个分片');
      equal(chunkProgressText(2, 5).includes('%'), false);
    }],
    ['重复分片确认不抬高计数', () => {
      let confirmed = applyChunkAck([0, 1], { chunkIndex: 1, duplicate: true }, 3);
      equal(confirmed.length, 2);
      confirmed = applyChunkAck(confirmed, { chunkIndex: 2, duplicate: false }, 3);
      equal(confirmed.length, 3);
      confirmed = applyChunkAck(confirmed, { chunkIndex: 2, duplicate: true }, 3);
      equal(confirmed.length, 3);
    }],
    ['按文件名/大小/lastModified/片大小匹配续传会话', () => {
      const meta = fileMetaOf(fakeFile(10), 4);
      const sessions = [
        fakeSession(),
        fakeSession({ uploadId: 'up-2' }),
        fakeSession({ uploadId: 'up-size', fileSize: 11 }),
        fakeSession({ uploadId: 'up-name', fileName: '其他.zip' }),
        fakeSession({ uploadId: 'up-time', lastModified: 1 }),
        fakeSession({ uploadId: 'up-chunk', chunkSize: 8 })
      ];
      const matches = matchUploadSessions(sessions, meta, 4);
      equal(matches.length, 2);
      equal(matches[0].uploadId, 'up-1');
      equal(matches[1].uploadId, 'up-2');
      equal(chunkSessionLabel(fakeSession({ confirmedChunks: [0, 2], receivedChunks: 2 }), 0), '会话 1 · 已确认 2/3 个分片');
      equal(confirmedCountOf(fakeSession({ confirmedChunks: [], receivedChunks: 2 })), 2);
      equal(chunkSessionLabel(fakeSession({ confirmedChunks: [], receivedChunks: 2 }), 1), '会话 2 · 已确认 2/3 个分片');
      equal(confirmedCountOf(fakeSession({ confirmedChunks: null, receivedChunks: 0 })), 0);
    }],
    ['创建会话请求体包含总片数与客户端 token', () => {
      const payload = buildCreateSessionPayload(fakeFile(10), 4, 'token-1');
      equal(payload.fileName, '资料.zip');
      equal(payload.fileSize, 10);
      equal(payload.chunkSize, 4);
      equal(payload.totalChunks, 3);
      equal(payload.clientToken, 'token-1');
    }],
    ['会话过期与分片错误文案', () => {
      equal(uploadErrorText({ status: 410, code: 'UPLOAD_SESSION_EXPIRED' }), '上传会话已失效，请重新上传');
      equal(uploadErrorText({ status: 409, code: 'CHUNK_CONFLICT' }), '当前分片内容与已上传记录不一致，请重新选择原 zip 文件');
      equal(uploadErrorText({ status: 400, code: 'CHUNK_INTEGRITY_ERROR' }), '分片校验失败，请重试当前分片');
      equal(uploadErrorText({ status: 409, code: 'UPLOAD_INCOMPLETE' }), '仍有分片未确认，请重试缺失分片');
      equal(uploadErrorText({ status: 413 }), '压缩包超过上传上限，请拆分后再试');
      equal(uploadErrorText({ status: 404 }), '上传会话不存在或不可访问，请重新上传');
    }],
    ['无 crypto.subtle 时省略客户端哈希', async () => {
      equal(await chunkSha256(new Uint8Array([1]).buffer, {}), null);
      equal(await chunkSha256(new Uint8Array([1]).buffer, null), null);
      const sha = await chunkSha256(new Uint8Array([1]).buffer, {
        subtle: {
          async digest() {
            return new Uint8Array([0xab, 0xcd]).buffer;
          }
        }
      });
      equal(sha, 'abcd');
    }],
    ['客户端 token 不依赖 localStorage 且格式可用', () => {
      equal(createClientToken({ randomUUID: () => 'uuid-1' }), 'uuid-1');
      const token = createClientToken({ getRandomValues: bytes => bytes });
      equal(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/.test(token), true);
      equal(typeof globalThis.localStorage, 'undefined');
    }],
    ['分片上传跳过已确认片并按顺序确认', async () => {
      const calls = [];
      const progress = [];
      const api = {
        async putUploadChunk(courseId, uploadId, chunkIndex, body, sha256) {
          calls.push({ courseId, uploadId, chunkIndex, size: body.byteLength, sha256 });
          return { uploadId, chunkIndex, duplicate: false };
        },
        async completeUploadSession() {
          return { importJobId: 'job-1', status: 'COMPLETED' };
        }
      };
      const result = await uploadFileInChunks({
        file: fakeFile(10),
        api,
        courseId: 'c1',
        session: fakeSession(),
        confirmedChunks: [0],
        cryptoImpl: {},
        onProgress: event => progress.push(event)
      });
      equal(calls.length, 2);
      equal(calls[0].chunkIndex, 1);
      equal(calls[1].chunkIndex, 2);
      equal(calls[0].size, 4);
      equal(calls[1].size, 2);
      equal(calls[0].sha256, '');
      equal(result.receivedChunks, 3);
      equal(result.complete.importJobId, 'job-1');
      equal(progress.some(event => event.phase === 'completed'), true);
    }],
    ['重复片确认不计数且失败只重传当前及缺失片', async () => {
      let failOnce = true;
      const calls = [];
      const api = {
        async putUploadChunk(courseId, uploadId, chunkIndex) {
          calls.push(chunkIndex);
          if (chunkIndex === 1 && failOnce) {
            failOnce = false;
            const error = new Error('network');
            error.status = 500;
            throw error;
          }
          return { uploadId, chunkIndex, duplicate: chunkIndex === 1 };
        },
        async completeUploadSession() {
          return { importJobId: 'job-2' };
        }
      };
      let failed;
      try {
        await uploadFileInChunks({
          file: fakeFile(10),
          api,
          courseId: 'c1',
          session: fakeSession(),
          confirmedChunks: [0],
          cryptoImpl: {},
          onProgress() {}
        });
      } catch (error) {
        failed = error;
      }
      equal(failed.failedChunkIndex, 1);
      equal(JSON.stringify(failed.confirmedChunks), JSON.stringify([0]));
      equal(JSON.stringify(calls), JSON.stringify([1]));
      const result = await uploadFileInChunks({
        file: fakeFile(10),
        api,
        courseId: 'c1',
        session: fakeSession(),
        confirmedChunks: failed.confirmedChunks,
        cryptoImpl: {},
        onProgress() {}
      });
      equal(JSON.stringify(calls), JSON.stringify([1, 1, 2]));
      equal(result.confirmedChunks.length, 3);
    }]
  ]
};