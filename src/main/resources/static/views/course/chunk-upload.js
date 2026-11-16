export const DEFAULT_CHUNK_SIZE = 8 * 1024 * 1024;
export const MIN_CHUNK_SIZE = 1 * 1024 * 1024;
export const MAX_CHUNK_SIZE = 16 * 1024 * 1024;

function positiveInteger(value) {
  const number = Number(value);
  if (!Number.isFinite(number) || number <= 0) return 0;
  return Math.floor(number);
}

export function chunkCountFor(fileSize, chunkSize = DEFAULT_CHUNK_SIZE) {
  const size = positiveInteger(fileSize);
  const chunk = positiveInteger(chunkSize);
  if (size <= 0 || chunk <= 0) return 0;
  return Math.ceil(size / chunk);
}

export function chunkByteRange(index, fileSize, chunkSize = DEFAULT_CHUNK_SIZE) {
  const chunkIndex = Number(index);
  const size = positiveInteger(fileSize);
  const chunk = positiveInteger(chunkSize);
  if (!Number.isInteger(chunkIndex) || chunkIndex < 0 || size <= 0 || chunk <= 0) return null;
  const start = chunkIndex * chunk;
  if (start >= size) return null;
  return { start, end: Math.min(size, start + chunk) };
}

export function normalizeConfirmedChunks(chunks, totalChunks) {
  const total = positiveInteger(totalChunks);
  const source = Array.isArray(chunks) ? chunks : [];
  const values = new Set();
  source.forEach(value => {
    const index = Number(value);
    if (Number.isInteger(index) && index >= 0 && index < total) values.add(index);
  });
  return Array.from(values).sort((a, b) => a - b);
}

export function missingChunkIndexes(totalChunks, confirmedChunks) {
  const total = positiveInteger(totalChunks);
  const confirmed = new Set(normalizeConfirmedChunks(confirmedChunks, total));
  const missing = [];
  for (let index = 0; index < total; index += 1) {
    if (!confirmed.has(index)) missing.push(index);
  }
  return missing;
}

/** 服务端重复分片返回 duplicate=true；Set 语义保证重复确认不会把计数抬高。 */
export function applyChunkAck(confirmedChunks, ack, totalChunks) {
  const total = positiveInteger(totalChunks);
  const confirmed = new Set(normalizeConfirmedChunks(confirmedChunks, total));
  const index = Number(ack && ack.chunkIndex);
  if (Number.isInteger(index) && index >= 0 && index < total) confirmed.add(index);
  return Array.from(confirmed).sort((a, b) => a - b);
}

export function chunkProgressText(confirmedCount, totalChunks) {
  const total = positiveInteger(totalChunks);
  const confirmed = Math.min(total, Math.max(0, Number(confirmedCount) || 0));
  return `已确认 ${confirmed}/${total} 个分片`;
}

export function fileMetaOf(file, chunkSize = DEFAULT_CHUNK_SIZE) {
  return {
    name: String(file && file.name || ''),
    size: positiveInteger(file && file.size),
    lastModified: Number(file && file.lastModified) || 0,
    chunkSize: positiveInteger(chunkSize) || DEFAULT_CHUNK_SIZE
  };
}

export function matchUploadSessions(sessions, fileMeta, chunkSize = DEFAULT_CHUNK_SIZE) {
  const meta = fileMeta && fileMeta.name !== undefined
    ? fileMeta
    : fileMetaOf(fileMeta, chunkSize);
  const desiredChunkSize = positiveInteger(meta.chunkSize) || positiveInteger(chunkSize);
  const list = Array.isArray(sessions) ? sessions : [];
  return list.filter(session => {
    if (!session) return false;
    return String(session.fileName || '') === String(meta.name || '')
      && positiveInteger(session.fileSize) === positiveInteger(meta.size)
      && (Number(session.lastModified) || 0) === (Number(meta.lastModified) || 0)
      && positiveInteger(session.chunkSize) === desiredChunkSize;
  });
}

export function confirmedCountOf(session) {
  const total = positiveInteger(session && session.totalChunks);
  const confirmed = normalizeConfirmedChunks(session && session.confirmedChunks, total);
  if (confirmed.length > 0) return Math.min(total, confirmed.length);
  return Math.min(total, positiveInteger(session && session.receivedChunks));
}

export function chunkSessionLabel(session, position = 0) {
  const total = positiveInteger(session && session.totalChunks);
  const received = confirmedCountOf(session);
  return `会话 ${position + 1} · 已确认 ${received}/${total} 个分片`;
}

export function buildCreateSessionPayload(file, chunkSize = DEFAULT_CHUNK_SIZE, clientToken) {
  const chunk = positiveInteger(chunkSize) || DEFAULT_CHUNK_SIZE;
  return {
    fileName: String(file && file.name || ''),
    fileSize: positiveInteger(file && file.size),
    lastModified: Number(file && file.lastModified) || 0,
    chunkSize: chunk,
    totalChunks: chunkCountFor(file && file.size, chunk),
    clientToken
  };
}

export function uploadErrorText(error) {
  const code = String(error && error.code || '').toUpperCase();
  const status = Number(error && error.status || 0);
  if (code === 'UPLOAD_SESSION_EXPIRED' || status === 410) return '上传会话已失效，请重新上传';
  if (code === 'UPLOAD_SESSION_CONFLICT') return '该 zip 的上传会话与当前文件不一致，请重新上传';
  if (code === 'CHUNK_CONFLICT') return '当前分片内容与已上传记录不一致，请重新选择原 zip 文件';
  if (code === 'CHUNK_INTEGRITY_ERROR') return '分片校验失败，请重试当前分片';
  if (code === 'UPLOAD_INCOMPLETE') return '仍有分片未确认，请重试缺失分片';
  if (code === 'UPLOAD_TOO_LARGE' || code === 'ZIP_TOO_LARGE' || status === 413) {
    return '压缩包超过上传上限，请拆分后再试';
  }
  if (status === 404) return '上传会话不存在或不可访问，请重新上传';
  return (error && error.message) || '上传失败，请重试';
}

function bytesToHex(buffer) {
  const view = new Uint8Array(buffer);
  let hex = '';
  for (let index = 0; index < view.length; index += 1) {
    hex += view[index].toString(16).padStart(2, '0');
  }
  return hex;
}

/** Web Crypto 不可用时返回 null，调用方必须省略 X-Chunk-SHA256，由服务端计算。 */
export async function chunkSha256(buffer, cryptoImpl = globalThis.crypto) {
  const subtle = cryptoImpl && cryptoImpl.subtle;
  if (!subtle || typeof subtle.digest !== 'function' || !buffer) return null;
  try {
    const digest = await subtle.digest('SHA-256', buffer);
    return bytesToHex(digest);
  } catch (error) {
    return null;
  }
}

export function createClientToken(cryptoImpl = globalThis.crypto) {
  if (cryptoImpl && typeof cryptoImpl.randomUUID === 'function') {
    return cryptoImpl.randomUUID();
  }
  const bytes = new Uint8Array(16);
  if (cryptoImpl && typeof cryptoImpl.getRandomValues === 'function') {
    cryptoImpl.getRandomValues(bytes);
  } else {
    for (let index = 0; index < bytes.length; index += 1) {
      bytes[index] = Math.floor(Math.random() * 256);
    }
  }
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  const hex = bytesToHex(bytes);
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

async function readChunk(file, range) {
  const slice = file && typeof file.slice === 'function' ? file.slice(range.start, range.end) : file;
  if (!slice || typeof slice.arrayBuffer !== 'function') {
    const error = new Error('当前浏览器不支持分片读取，请使用整包上传');
    error.code = 'CHUNK_READ_UNSUPPORTED';
    throw error;
  }
  return slice.arrayBuffer();
}

/**
 * 顺序上传缺失分片；已确认分片不会重复发送。
 * 失败时抛出原错误并附带 confirmedChunks/failedChunkIndex，供界面只重传当前片及其后续缺失片。
 */
export async function uploadFileInChunks(options = {}) {
  const file = options.file;
  const api = options.api;
  const courseId = options.courseId;
  const session = options.session || {};
  const uploadId = session.uploadId;
  const chunkSize = positiveInteger(session.chunkSize) || positiveInteger(options.chunkSize)
    || DEFAULT_CHUNK_SIZE;
  const fileSize = positiveInteger(file && file.size) || positiveInteger(session.fileSize);
  const totalChunks = positiveInteger(session.totalChunks) || chunkCountFor(fileSize, chunkSize);
  const cryptoImpl = options.cryptoImpl === undefined ? globalThis.crypto : options.cryptoImpl;
  const onProgress = typeof options.onProgress === 'function' ? options.onProgress : () => {};
  let confirmed = normalizeConfirmedChunks(options.confirmedChunks, totalChunks);
  const pending = missingChunkIndexes(totalChunks, confirmed);
  const payload = { confirmedChunks: confirmed, receivedChunks: confirmed.length, totalChunks };

  for (const chunkIndex of pending) {
    const range = chunkByteRange(chunkIndex, fileSize, chunkSize);
    if (!range) {
      const error = new Error('分片范围非法，请重新选择原 zip 文件');
      error.code = 'CHUNK_RANGE_INVALID';
      error.failedChunkIndex = chunkIndex;
      error.confirmedChunks = confirmed;
      throw error;
    }
    let buffer;
    try {
      buffer = await readChunk(file, range);
    } catch (error) {
      error.failedChunkIndex = chunkIndex;
      error.confirmedChunks = confirmed;
      throw error;
    }
    const sha256 = await chunkSha256(buffer, cryptoImpl);
    onProgress({ ...payload, phase: 'uploading', chunkIndex, confirmedChunks: confirmed });
    let ack;
    try {
      ack = await api.putUploadChunk(courseId, uploadId, chunkIndex, buffer, sha256 || '');
    } catch (error) {
      error.failedChunkIndex = chunkIndex;
      error.confirmedChunks = confirmed;
      throw error;
    }
    confirmed = applyChunkAck(confirmed, ack || { chunkIndex }, totalChunks);
    onProgress({
      ...payload,
      phase: 'confirmed',
      chunkIndex,
      duplicate: Boolean(ack && ack.duplicate),
      confirmedChunks: confirmed,
      receivedChunks: confirmed.length,
      sha256: ack && ack.sha256 ? ack.sha256 : sha256
    });
  }

  onProgress({ phase: 'completing', confirmedChunks: confirmed, receivedChunks: confirmed.length, totalChunks });
  const complete = await api.completeUploadSession(courseId, uploadId);
  onProgress({ phase: 'completed', confirmedChunks: confirmed, receivedChunks: confirmed.length, totalChunks });
  return {
    uploadId,
    confirmedChunks: confirmed,
    receivedChunks: confirmed.length,
    totalChunks,
    complete
  };
}