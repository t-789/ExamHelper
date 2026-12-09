import { h, replaceChildren, toast } from '../../components/feedback.js';
import { friendlyError } from '../../components/errors.js';
import { tr } from '../../i18n.js';
import { isZipFileName, projectImportState, formatNumber } from '../../model.js';
import {
  DEFAULT_CHUNK_SIZE,
  buildCreateSessionPayload,
  chunkProgressText,
  chunkSessionLabel,
  confirmedCountOf,
  createClientToken,
  fileMetaOf,
  matchUploadSessions,
  missingChunkIndexes,
  normalizeConfirmedChunks,
  uploadErrorText,
  uploadFileInChunks
} from './chunk-upload.js';

function progressBar(ratio, indeterminate) {
  return h('div', {
    className: `progress${indeterminate ? ' indeterminate' : ''}`,
    role: 'progressbar',
    'aria-valuemin': '0',
    'aria-valuemax': '100',
    'aria-valuenow': indeterminate ? null : String(Math.round(ratio * 100))
  }, [h('span', { style: `width:${indeterminate ? 40 : Math.round(ratio * 100)}%` })]);
}

export function renderUpload(container, ctx, course, options = {}) {
  const { api, store, polling } = ctx;
  const courseId = course.id;
  const lockKey = `upload:${courseId}`;
  let selectedFile = null;
  let state = options.importState ? projectImportState(options.importState) : null;
  const chunk = {
    matches: [],
    selection: null,
    activeSession: null,
    clientToken: '',
    confirmedChunks: [],
    failedChunkIndex: null,
    phase: 'idle'
  };

  const fileInput = h('input', { type: 'file', id: `upload-file-${courseId}`, accept: '.zip,application/zip' });
  const fileMeta = h('p', {
    className: 'muted small',
    text: tr(
      '选择包含 PPT/PPTX、PDF、DOC、DOCX 资料的 zip 压缩包，系统会自动清洗、去重并保留相对路径。',
      'Select a .zip archive containing course slides or readings (PPT/PPTX, PDF, DOC, DOCX). Files are cleaned, deduplicated, and indexed with relative paths preserved.'
    )
  });
  const sessionHost = h('div', { className: 'chunk-session', 'aria-live': 'polite' });
  const progressHost = h('div', { className: 'import-progress', 'aria-live': 'polite' });
  const chunkButton = h('button', { type: 'button', className: 'primary', text: tr('上传并解析', 'Upload & Parse') });

  function busy() {
    return store.isPending(lockKey);
  }

  function setBusy(on, label) {
    chunkButton.disabled = on || !selectedFile || chunk.selection === undefined || busy();
    fileInput.disabled = on;
    if (on && label) chunkButton.textContent = label;
    else if (!on) {
      chunkButton.textContent = chunk.failedChunkIndex === null
        ? tr('上传并解析', 'Upload & Parse')
        : tr('重试当前分片', 'Retry Current Chunk');
    }
  }

  function drawChunkProgress() {
    if (!chunk.activeSession) {
      replaceChildren(progressHost, []);
      return;
    }
    const total = Number(chunk.activeSession.totalChunks) || 0;
    const confirmed = chunk.confirmedChunks.length;
    const children = [
      h('p', { className: 'small', text: chunkProgressText(confirmed, total) })
    ];
    if (chunk.failedChunkIndex !== null) {
      children.push(h('p', {
        className: 'field-error',
        text: `第 ${chunk.failedChunkIndex + 1}/${total} 个分片上传失败，已确认分片会保留。`
      }));
    }
    if (chunk.phase === 'completing') {
      children.push(h('p', { className: 'muted small', text: '分片已到齐，正在合并并创建导入任务…' }));
    }
    replaceChildren(progressHost, children);
  }

  function drawSessionChoice() {
    if (!selectedFile) {
      replaceChildren(sessionHost, []);
      return;
    }
    if (chunk.selection === undefined && chunk.matches.length === 0) {
      replaceChildren(sessionHost, [
        h('p', { className: 'muted small', text: '正在查询可续传的上传会话…' })
      ]);
      return;
    }
    if (chunk.selection === undefined && chunk.matches.length > 1) {
      replaceChildren(sessionHost, [
        h('p', { className: 'muted small', text: '发现多个同 zip 的未完成上传会话，请明确选择要续传的会话。' }),
        h('select', {
          id: `upload-session-${courseId}`,
          'aria-label': '选择续传会话',
          onchange: event => {
            const value = event.currentTarget.value;
            chunk.selection = value === 'new' ? null : chunk.matches.find(item => item.uploadId === value) || null;
            chunk.activeSession = null;
            chunk.failedChunkIndex = null;
            chunk.confirmedChunks = [];
            drawSessionChoice();
            drawChunkProgress();
            setBusy(false);
          }
        }, [
          h('option', { value: '', text: '请选择续传会话或重新上传' }),
          ...chunk.matches.map((session, index) => h('option', {
            value: session.uploadId,
            text: chunkSessionLabel(session, index)
          })),
          h('option', { value: 'new', text: '重新上传（不使用旧会话）' })
        ])
      ]);
      return;
    }
    if (chunk.selection && Array.isArray(chunk.selection.confirmedChunks)) {
      const total = Number(chunk.selection.totalChunks) || 0;
      const confirmed = confirmedCountOf(chunk.selection);
      replaceChildren(sessionHost, [
        h('p', {
          className: 'muted small',
          text: `发现未完成的上传会话，将从已确认 ${confirmed}/${total} 个分片之后继续。`
        })
      ]);
      return;
    }
    replaceChildren(sessionHost, [
      h('p', {
        className: 'muted small',
        text: chunk.matches.length
          ? '已选择重新上传，将创建新的分片会话。'
          : '未发现可续传的上传会话，将创建新的分片会话。'
      })
    ]);
  }

  async function loadResumableSessions() {
    if (!selectedFile) return;
    chunk.matches = [];
    chunk.selection = null;
    chunk.activeSession = null;
    chunk.clientToken = '';
    chunk.confirmedChunks = [];
    chunk.failedChunkIndex = null;
    chunk.phase = 'idle';
    try {
      const sessions = await api.listActiveUploadSessions(courseId);
      chunk.matches = matchUploadSessions(sessions, fileMetaOf(selectedFile, DEFAULT_CHUNK_SIZE), DEFAULT_CHUNK_SIZE);
      if (chunk.matches.length === 1) chunk.selection = chunk.matches[0];
      else if (chunk.matches.length > 1) chunk.selection = undefined;
    } catch (error) {
      chunk.matches = [];
      chunk.selection = null;
    }
    drawSessionChoice();
    drawChunkProgress();
    setBusy(false);
  }

  function drawProgress() {
    if (!state || state.status === 'IDLE') {
      replaceChildren(progressHost, []);
      return;
    }
    if (state.running) {
      replaceChildren(progressHost, [
        h('div', { className: 'row space-between' }, [
          h('span', { className: 'small', text: state.phase === 'DISCOVERING' ? tr('正在扫描资料…', 'Scanning files…') : tr('服务器导入中', 'Importing on server') }),
          h('span', { className: 'muted small', text: state.total > 0 ? `${formatNumber(state.done)} / ${formatNumber(state.total)}` : tr('处理中', 'Processing') })
        ]),
        progressBar(state.ratio, state.total === 0),
        state.message ? h('p', { className: 'muted small', text: state.message }) : null
      ]);
      return;
    }
    if (state.failed) {
      replaceChildren(progressHost, [
        h('div', { className: 'notice notice-error', role: 'alert' }, [
          h('strong', { text: tr('导入失败', 'Import Failed') }),
          h('p', { className: 'notice-message', text: state.message || tr('请检查压缩包后重试。', 'Please verify the zip archive and try again.') })
        ])
      ]);
      return;
    }
    replaceChildren(progressHost, [
      h('div', { className: 'notice notice-success', role: 'status' }, [
        h('strong', { text: tr('导入完成', 'Import Complete') }),
        h('p', { className: 'notice-message', text: state.message || tr('资料已更新，可继续建立索引。', 'Materials updated. You can now build the course index.') })
      ])
    ]);
  }

  function watchImport() {
    polling.start(`import:${courseId}`, async () => {
      const raw = await api.get(`/api/courses/${courseId}/import-status`);
      state = projectImportState(raw);
      drawProgress();
      if (!state.terminal) return undefined;
      store.release(lockKey);
      setBusy(false);
      chunk.phase = 'idle';
      chunk.activeSession = null;
      chunk.selection = null;
      chunk.clientToken = '';
      chunk.confirmedChunks = [];
      chunk.failedChunkIndex = null;
      drawSessionChoice();
      if (state.failed) toast('导入失败，请查看原因');
      else {
        toast('资料导入完成');
        if (typeof options.onChanged === 'function') options.onChanged();
      }
      return false;
    });
  }

  async function startChunkedUpload() {
    if (!selectedFile) {
      toast('请先选择 zip 文件');
      fileInput.focus();
      return;
    }
    if (!isZipFileName(selectedFile.name)) {
      toast('只接受 zip 压缩包');
      return;
    }
    if (chunk.selection === undefined) {
      toast('请先选择要续传的上传会话');
      return;
    }
    if (!store.acquire(lockKey)) return;
    setBusy(true, chunk.failedChunkIndex === null ? '分片上传中…' : '重传当前分片…');

    let session = chunk.activeSession || chunk.selection;
    try {
      if (!session) {
        if (!chunk.clientToken) chunk.clientToken = createClientToken();
        session = await api.createUploadSession(courseId, buildCreateSessionPayload(
          selectedFile,
          DEFAULT_CHUNK_SIZE,
          chunk.clientToken
        ));
        chunk.confirmedChunks = normalizeConfirmedChunks(session.confirmedChunks, session.totalChunks);
      } else if (!chunk.activeSession) {
        session = await api.getUploadSession(courseId, session.uploadId);
        chunk.confirmedChunks = normalizeConfirmedChunks(session.confirmedChunks, session.totalChunks);
      }
      chunk.activeSession = session;
      chunk.phase = 'uploading';
      chunk.failedChunkIndex = null;
      drawChunkProgress();

      const expectedMissing = missingChunkIndexes(session.totalChunks, chunk.confirmedChunks).length;
      if (expectedMissing === 0) {
        chunk.phase = 'completing';
        drawChunkProgress();
      }

      const result = await uploadFileInChunks({
        file: selectedFile,
        api,
        courseId,
        session,
        confirmedChunks: chunk.confirmedChunks,
        cryptoImpl: globalThis.crypto,
        onProgress: progress => {
          chunk.confirmedChunks = normalizeConfirmedChunks(progress.confirmedChunks, progress.totalChunks);
          chunk.failedChunkIndex = null;
          if (progress.phase === 'completing') chunk.phase = 'completing';
          drawChunkProgress();
        }
      });
      chunk.confirmedChunks = result.confirmedChunks;
      chunk.phase = 'completing';
      drawChunkProgress();
      if (!result.complete || !result.complete.importJobId) {
        const error = new Error('分片已合并，但服务器未返回导入任务，请稍后重新查询');
        error.code = 'IMPORT_JOB_MISSING';
        throw error;
      }
      chunkButton.textContent = '服务器导入中…';
      watchImport();
    } catch (error) {
      if (Array.isArray(error && error.confirmedChunks)) {
        chunk.confirmedChunks = normalizeConfirmedChunks(error.confirmedChunks, chunk.activeSession && chunk.activeSession.totalChunks);
      }
      chunk.failedChunkIndex = Number.isInteger(error && error.failedChunkIndex)
        ? error.failedChunkIndex
        : null;
      chunk.phase = 'failed';
      const message = uploadErrorText(error);
      const expired = (error && error.code === 'UPLOAD_SESSION_EXPIRED')
        || Number(error && error.status) === 410;
      if (expired) {
        chunk.activeSession = null;
        chunk.selection = null;
        chunk.matches = [];
        chunk.clientToken = '';
        chunk.confirmedChunks = [];
        chunk.failedChunkIndex = null;
        drawSessionChoice();
      }
      store.release(lockKey);
      setBusy(false);
      drawChunkProgress();
      const info = friendlyError(error, { title: '分片上传失败' });
      replaceChildren(progressHost, [
        h('div', { className: 'notice notice-error', role: 'alert' }, [
          h('strong', { text: expired ? '上传会话已失效' : '分片上传失败' }),
          h('p', { className: 'notice-message', text: message || info.message })
        ])
      ]);
    }
  }

  fileInput.addEventListener('change', () => {
    selectedFile = fileInput.files && fileInput.files[0] ? fileInput.files[0] : null;
    chunk.matches = [];
    chunk.selection = undefined;
    chunk.activeSession = null;
    chunk.confirmedChunks = [];
    chunk.failedChunkIndex = null;
    chunk.phase = 'idle';
    replaceChildren(sessionHost, []);
    replaceChildren(progressHost, []);
    if (!selectedFile) {
      fileMeta.textContent = '尚未选择文件。';
      fileMeta.className = 'muted small';
      setBusy(false);
      return;
    }
    const sizeMb = (selectedFile.size / 1024 / 1024).toFixed(1);
    if (!isZipFileName(selectedFile.name)) {
      fileMeta.textContent = `${selectedFile.name} 不是 zip 文件，请将多种资料打包为 zip 后上传。`;
      fileMeta.className = 'field-error';
      setBusy(false);
      return;
    }
    fileMeta.textContent = `${selectedFile.name} · ${sizeMb} MB`;
    fileMeta.className = 'muted small';
    setBusy(false);
    loadResumableSessions();
  });

  chunkButton.addEventListener('click', startChunkedUpload);

  if (state && state.running) {
    setBusy(true, '服务器导入中…');
    watchImport();
  } else if (state && state.terminal) {
    drawProgress();
  }

  replaceChildren(container, [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: tr('上传资料', 'Upload Course Materials') }),
      h('span', { className: 'muted small', text: tr('仅接受单个 zip · 多样文件', 'Single .zip archive · PDF/PPTX/DOCX') })
    ]),
    h('div', { className: 'field' }, [
      h('label', { className: 'small muted', for: `upload-file-${courseId}`, text: tr('课程资料压缩包', 'Course Archive (.zip)') }),
      fileInput,
      fileMeta
    ]),
    sessionHost,
    h('div', { className: 'row' }, [chunkButton]),
    progressHost,
    h('div', { className: 'ethics-notice', role: 'note' }, [
      h('strong', { text: tr('学术使用与版权声明', 'Academic Use & Copyright Notice') }),
      h('span', {
        text: tr(
          '上传的课件与笔记仅用于个人学习复习，存储于私有本地数据库，不会进入公共模型训练或对外再分发。请尊重授课教师与教材版权。',
          'Uploaded slides and readings are stored privately in local SQLite for personal study only—never redistributed or used for public model training. Please respect instructor and publisher copyright.'
        )
      })
    ])
  ]);
  setBusy(false);
}