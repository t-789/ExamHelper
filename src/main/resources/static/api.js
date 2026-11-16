export class ApiError extends Error {
  constructor(message, options = {}) {
    super(message || '请求失败');
    this.name = 'ApiError';
    this.status = Number(options.status || 0);
    this.code = options.code || '';
    this.kind = options.kind || 'business';
    this.cause = options.cause;
  }
}

function isJsonResponse(response) {
  const type = response.headers && response.headers.get
    ? response.headers.get('content-type') || ''
    : '';
  return type.includes('application/json');
}

export function createApiClient(options = {}) {
  const fetchImpl = options.fetchImpl || ((...args) => fetch(...args));
  const baseUrl = options.baseUrl || '';
  const onSessionExpired = typeof options.onSessionExpired === 'function'
    ? options.onSessionExpired
    : () => {};

  async function request(path, requestOptions = {}) {
    const method = String(requestOptions.method || 'GET').toUpperCase();
    const headers = { ...(requestOptions.headers || {}) };
    const init = { method, credentials: 'same-origin', headers };
    if (method !== 'GET' && method !== 'HEAD') {
      if (!headers['X-Requested-With']) headers['X-Requested-With'] = 'XMLHttpRequest';
    }
    if (requestOptions.json !== undefined) {
      headers['Content-Type'] = 'application/json';
      init.body = JSON.stringify(requestOptions.json);
    } else if (requestOptions.body !== undefined) {
      init.body = requestOptions.body;
    }

    let response;
    try {
      response = await fetchImpl(baseUrl + path, init);
    } catch (cause) {
      throw new ApiError('网络连接失败，请检查网络后重试', { kind: 'system', cause });
    }

    let data = null;
    try {
      data = isJsonResponse(response) ? await response.json() : await response.text();
    } catch (cause) {
      data = null;
    }

    if (!response.ok) {
      const message = data && typeof data === 'object' && data.error
        ? String(data.error)
        : `请求失败（HTTP ${response.status}）`;
      const code = data && typeof data === 'object' && data.code ? String(data.code) : '';
      if (response.status === 401 && !String(path).startsWith('/api/auth/')) {
        onSessionExpired({ reason: 'expired', status: response.status, code });
        throw new ApiError(message, { status: 401, code, kind: 'session' });
      }
      if (response.status === 403 && code === 'USER_DISABLED') {
        onSessionExpired({ reason: 'disabled', status: 403, code });
        throw new ApiError(message, { status: 403, code, kind: 'session' });
      }
      throw new ApiError(message, {
        status: response.status,
        code,
        kind: response.status >= 500 ? 'system' : 'business'
      });
    }

    return data;
  }

  return {
    request,
    get(path) {
      return request(path);
    },
    getText(path) {
      return request(path);
    },
    post(path, json) {
      return request(path, { method: 'POST', json });
    },
    postForm(path, form) {
      return request(path, { method: 'POST', body: form });
    },
    put(path, json) {
      return request(path, { method: 'PUT', json });
    },
    del(path) {
      return request(path, { method: 'DELETE' });
    },
    getDocument(courseId, docId) {
      return request(`/api/courses/${encodeURIComponent(courseId)}/documents/${encodeURIComponent(docId)}`);
    },
    retryDocument(courseId, docId, idempotencyKey) {
      return request(`/api/courses/${encodeURIComponent(courseId)}/documents/${encodeURIComponent(docId)}/retry`, {
        method: 'POST',
        json: {},
        headers: idempotencyKey ? { 'Idempotency-Key': String(idempotencyKey) } : {}
      });
    },
    createUploadSession(courseId, payload) {
      return request(`/api/courses/${encodeURIComponent(courseId)}/upload-sessions`, {
        method: 'POST',
        json: payload
      });
    },
    listActiveUploadSessions(courseId) {
      return request(`/api/courses/${encodeURIComponent(courseId)}/upload-sessions?active=true`);
    },
    getUploadSession(courseId, uploadId) {
      return request(`/api/courses/${encodeURIComponent(courseId)}/upload-sessions/${encodeURIComponent(uploadId)}`);
    },
    putUploadChunk(courseId, uploadId, chunkIndex, body, sha256) {
      const headers = { 'Content-Type': 'application/octet-stream' };
      if (sha256) headers['X-Chunk-SHA256'] = String(sha256);
      return request(
        `/api/courses/${encodeURIComponent(courseId)}/upload-sessions/${encodeURIComponent(uploadId)}/chunks/${Number(chunkIndex)}`,
        { method: 'PUT', body, headers }
      );
    },
    completeUploadSession(courseId, uploadId) {
      return request(`/api/courses/${encodeURIComponent(courseId)}/upload-sessions/${encodeURIComponent(uploadId)}/complete`, {
        method: 'POST',
        json: {}
      });
    }
  };
}