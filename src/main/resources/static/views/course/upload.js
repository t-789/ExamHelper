import { h, replaceChildren, toast } from '../../components/feedback.js';
import { friendlyError } from '../../components/errors.js';
import { isZipFileName, projectImportState, formatNumber } from '../../model.js';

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

  const fileInput = h('input', { type: 'file', id: `upload-file-${courseId}`, accept: '.zip,application/zip' });
  const fileMeta = h('p', { className: 'muted small', text: '选择包含 PPT/PPTX、PDF、DOC、DOCX 资料的 zip 压缩包，系统会自动清洗、去重并保留相对路径。' });
  const progressHost = h('div', { className: 'import-progress', 'aria-live': 'polite' });
  const button = h('button', { type: 'button', className: 'primary', text: '上传并解析' });

  function drawProgress() {
    if (!state || state.status === 'IDLE') {
      replaceChildren(progressHost, []);
      return;
    }
    if (state.running) {
      replaceChildren(progressHost, [
        h('div', { className: 'row space-between' }, [
          h('span', { className: 'small', text: state.phase === 'DISCOVERING' ? '正在扫描资料…' : '服务器导入中' }),
          h('span', { className: 'muted small', text: state.total > 0 ? `${formatNumber(state.done)} / ${formatNumber(state.total)}` : '处理中' })
        ]),
        progressBar(state.ratio, state.total === 0),
        state.message ? h('p', { className: 'muted small', text: state.message }) : null
      ]);
      return;
    }
    if (state.failed) {
      replaceChildren(progressHost, [
        h('div', { className: 'notice notice-error', role: 'alert' }, [
          h('strong', { text: '导入失败' }),
          h('p', { className: 'notice-message', text: state.message || '请检查压缩包后重试。' })
        ])
      ]);
      return;
    }
    replaceChildren(progressHost, [
      h('div', { className: 'notice notice-success', role: 'status' }, [
        h('strong', { text: '导入完成' }),
        h('p', { className: 'notice-message', text: state.message || '资料已更新，可继续建立索引。' })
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
      button.disabled = false;
      button.textContent = '上传并解析';
      fileInput.disabled = false;
      if (state.failed) toast('导入失败，请查看原因');
      else {
        toast('资料导入完成');
        if (typeof options.onChanged === 'function') options.onChanged();
      }
      return false;
    });
  }

  fileInput.addEventListener('change', () => {
    selectedFile = fileInput.files && fileInput.files[0] ? fileInput.files[0] : null;
    if (!selectedFile) {
      fileMeta.textContent = '尚未选择文件。';
      fileMeta.className = 'muted small';
      button.disabled = false;
      return;
    }
    const sizeMb = (selectedFile.size / 1024 / 1024).toFixed(1);
    if (!isZipFileName(selectedFile.name)) {
      fileMeta.textContent = `${selectedFile.name} 不是 zip 文件，请将多种资料打包为 zip 后上传。`;
      fileMeta.className = 'field-error';
      button.disabled = true;
      return;
    }
    fileMeta.textContent = `${selectedFile.name} · ${sizeMb} MB`;
    fileMeta.className = 'muted small';
    button.disabled = store.isPending(lockKey);
  });

  button.addEventListener('click', async () => {
    if (!selectedFile) {
      toast('请先选择 zip 文件');
      fileInput.focus();
      return;
    }
    if (!isZipFileName(selectedFile.name)) {
      toast('只接受 zip 压缩包');
      return;
    }
    if (!store.acquire(lockKey)) return;
    button.disabled = true;
    button.textContent = '上传中…';
    fileInput.disabled = true;
    replaceChildren(progressHost, [
      h('p', { className: 'small', text: '正在上传文件…' }),
      progressBar(0, true)
    ]);
    try {
      const form = new FormData();
      form.append('file', selectedFile, selectedFile.name);
      await api.postForm(`/api/courses/${courseId}/upload`, form);
      button.textContent = '服务器导入中…';
      watchImport();
    } catch (error) {
      store.release(lockKey);
      button.disabled = false;
      button.textContent = '上传并解析';
      fileInput.disabled = false;
      const info = friendlyError(error, { title: '上传失败' });
      const message = error && error.status === 413
        ? '压缩包超过上传上限，请拆分后再试。'
        : info.message;
      replaceChildren(progressHost, [
        h('div', { className: 'notice notice-error', role: 'alert' }, [
          h('strong', { text: '上传失败' }),
          h('p', { className: 'notice-message', text: message })
        ])
      ]);
    }
  });

  if (state && state.running) {
    button.disabled = true;
    button.textContent = '服务器导入中…';
    fileInput.disabled = true;
    watchImport();
  } else if (state && state.terminal) {
    drawProgress();
  }

  replaceChildren(container, [
    h('div', { className: 'row space-between' }, [
      h('h2', { text: '上传资料' }),
      h('span', { className: 'muted small', text: '仅接受 zip · 多样文件' })
    ]),
    h('div', { className: 'field' }, [
      h('label', { className: 'small muted', for: `upload-file-${courseId}`, text: '课程资料压缩包' }),
      fileInput,
      fileMeta
    ]),
    button,
    progressHost
  ]);
}