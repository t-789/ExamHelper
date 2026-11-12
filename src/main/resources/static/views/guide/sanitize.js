const BLOCKED_TAGS = ['script', 'iframe', 'object', 'embed', 'form', 'link', 'meta', 'base', 'input', 'button', 'textarea', 'select'];

export function isSafeAnchorHref(href) {
  return String(href ?? '').trim().startsWith('#');
}

export function isSafeImageSrc(src) {
  return /^data:image\//i.test(String(src ?? '').trim());
}

export function extractSourceChunkId(href) {
  const match = /^#src-(.+)$/.exec(String(href ?? '').trim());
  return match ? decodeURIComponent(match[1]) : '';
}

function scrubStyleElement(style) {
  const text = style.textContent || '';
  if (!/@import|url\(\s*['"]?https?:/i.test(text)) return;
  style.textContent = text
    .replace(/@import[^;]+;/gi, '')
    .replace(/url\(\s*['"]?https?:[^)]*\)/gi, 'none');
}

export function sanitizeGuideDocument(doc) {
  BLOCKED_TAGS.forEach(tag => {
    doc.querySelectorAll(tag).forEach(element => element.remove());
  });

  doc.querySelectorAll('style').forEach(scrubStyleElement);

  doc.querySelectorAll('*').forEach(element => {
    Array.from(element.attributes || []).forEach(attribute => {
      const name = String(attribute.name || '').toLowerCase();
      const value = String(attribute.value ?? '');
      if (name.startsWith('on')) {
        element.removeAttribute(attribute.name);
        return;
      }
      if (name === 'style' && /url\s*\(|@import|expression\s*\(/i.test(value)) {
        element.removeAttribute(attribute.name);
        return;
      }
      if (name === 'href' && !isSafeAnchorHref(value)) {
        element.removeAttribute(attribute.name);
        return;
      }
      if ((name === 'src' || name === 'xlink:href') && !isSafeImageSrc(value)) {
        element.removeAttribute(attribute.name);
      }
    });
  });

  return doc;
}

export function sanitizeGuideHtml(html) {
  const parser = new DOMParser();
  const doc = parser.parseFromString(String(html ?? ''), 'text/html');
  return sanitizeGuideDocument(doc);
}