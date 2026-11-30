export function guideFileName(courseName, taskId, status) {
  const raw = String(courseName || '复习指南').trim() || '复习指南';
  const safe = raw
    .replace(/[\\/:*?"<>|\u0000-\u001f]/g, '_')
    .replace(/\s+/g, ' ')
    .slice(0, 60)
    .trim() || '复习指南';
  const suffix = status === 'PARTIAL' ? '-部分完成' : '';
  const taskPart = String(taskId || '').replace(/[^a-zA-Z0-9_-]/g, '').slice(0, 8);
  return `${safe}${suffix}${taskPart ? `-${taskPart}` : ''}.html`;
}

export function downloadHtml(html, fileName) {
  const content = String(html ?? '');
  if (!content) return false;
  const blob = new Blob([content], { type: 'text/html;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = fileName || 'guide.html';
  link.rel = 'noopener';
  document.body.appendChild(link);
  link.click();
  link.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
  return true;
}

function escapeTitle(value) {
  return String(value ?? '复习指南')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;');
}

export function preparePrintableGuideHtml(html, title) {
  const raw = String(html ?? '');
  if (!raw) return '';
  const cleanTitle = String(title || '复习指南').replace(/\.html$/i, '').trim() || '复习指南';
  let result = raw.replace(/<title>[\s\S]*?<\/title>/i, `<title>${escapeTitle(cleanTitle)}</title>`);
  result = result.replace(/<details\b([^>]*class="[^"]*\bpractice-solution\b[^"]*"[^>]*)>/gi, (full, attrs) => {
    return /\bopen\b/i.test(attrs) ? full : `<details${attrs} open>`;
  });
  return result;
}

export function exportGuidePdf(html, title) {
  const content = preparePrintableGuideHtml(html, title);
  if (!content || !document || !document.body) return false;
  const iframe = document.createElement('iframe');
  iframe.setAttribute('aria-hidden', 'true');
  iframe.style.cssText = 'position:fixed;right:0;bottom:0;width:0;height:0;border:0;visibility:hidden;';

  let cleaned = false;
  const cleanup = () => {
    if (cleaned) return;
    cleaned = true;
    setTimeout(() => iframe.remove(), 300);
  };

  iframe.addEventListener('load', async () => {
    const win = iframe.contentWindow;
    if (!win) {
      cleanup();
      return;
    }
    try {
      const mj = win.MathJax;
      if (mj && mj.startup && mj.startup.promise && typeof mj.startup.promise.then === 'function') {
        await Promise.race([
          mj.startup.promise.catch(() => {}),
          new Promise(resolve => setTimeout(resolve, 4000))
        ]);
      }
    } catch (error) {
      // ignore mathjax wait failures
    }
    try {
      win.addEventListener('afterprint', cleanup, { once: true });
      win.focus();
      win.print();
    } catch (error) {
      cleanup();
      return;
    }
    setTimeout(cleanup, 15000);
  }, { once: true });

  iframe.srcdoc = content;
  document.body.appendChild(iframe);
  return true;
}