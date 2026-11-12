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