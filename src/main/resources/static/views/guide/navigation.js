export const PRIORITIES = Object.freeze(['必会', '常考', '了解', '查表定位']);

export function collectGuideModel(doc) {
  const titleNode = doc.querySelector('header.top h1');
  const metaNode = doc.querySelector('header.top .meta');
  const scopeNode = doc.querySelector('header.top .scope');
  const tocLinks = Array.from(doc.querySelectorAll('nav.toc ol a'));
  const toc = tocLinks.map(link => {
    const id = String(link.getAttribute('href') || '').replace(/^#/, '');
    return { id, label: String(link.textContent || '').trim() };
  }).filter(item => item.id && item.label && item.id !== 'sources' && item.id !== 'notes');

  const topics = Array.from(doc.querySelectorAll('main .topic')).map((element, index) => ({
    index,
    priority: String(element.getAttribute('data-priority') || '').trim(),
    text: String(element.textContent || '').toLowerCase()
  }));

  return {
    title: titleNode ? String(titleNode.textContent || '').trim() : '复习指南',
    request: metaNode ? String(metaNode.textContent || '').trim() : '',
    scope: scopeNode ? String(scopeNode.textContent || '').trim() : '',
    toc,
    topics,
    hasSources: Boolean(doc.querySelector('#sources'))
  };
}

export function topicMatches(topic, term, priority, unmasteredOnly = false, masteredSet = null) {
  const keyword = String(term ?? '').trim().toLowerCase();
  const selected = priority || 'all';
  const matchText = !keyword || topic.text.includes(keyword);
  const matchPriority = selected === 'all' || topic.priority === selected;
  const matchMastery = !unmasteredOnly || !(masteredSet instanceof Set && masteredSet.has(topic.index));
  return matchText && matchPriority && matchMastery;
}

export function countVisibleTopics(topics, term, priority, unmasteredOnly = false, masteredSet = null) {
  return (Array.isArray(topics) ? topics : [])
    .filter(topic => topicMatches(topic, term, priority, unmasteredOnly, masteredSet)).length;
}

export function applyTopicFilter(doc, options = {}) {
  const term = String(options.term ?? '').trim().toLowerCase();
  const priority = options.priority || 'all';
  const unmasteredOnly = Boolean(options.unmasteredOnly);
  const masteredSet = options.masteredSet instanceof Set ? options.masteredSet : null;
  const topics = Array.from(doc.querySelectorAll('main .topic'));
  topics.forEach((topic, index) => {
    const rawIdx = topic.getAttribute('data-topic-idx');
    const topicIdx = rawIdx !== null && rawIdx !== '' ? Number(rawIdx) : index;
    const text = String(topic.textContent || '').toLowerCase();
    const matchText = !term || text.includes(term);
    const matchPriority = priority === 'all' || topic.getAttribute('data-priority') === priority;
    const matchMastery = !unmasteredOnly || !(masteredSet && masteredSet.has(topicIdx));
    topic.classList.toggle('hidden', !(matchText && matchPriority && matchMastery));
  });
  Array.from(doc.querySelectorAll('main .section')).forEach(section => {
    if (section.id === 'sources') return;
    const sectionTopics = Array.from(section.querySelectorAll('.topic'));
    if (!sectionTopics.length) {
      section.classList.remove('hidden');
      return;
    }
    const visible = sectionTopics.some(topic => !topic.classList.contains('hidden'));
    section.classList.toggle('hidden', !visible);
  });
  return topics.length;
}

export function focusGuideSection(container, id) {
  if (!container || !id) return false;
  const target = container.querySelector(`#${CSS.escape(id)}`);
  if (!target) return false;
  if (!target.hasAttribute('tabindex')) target.setAttribute('tabindex', '-1');
  target.focus({ preventScroll: true });
  target.scrollIntoView({ block: 'start', behavior: 'smooth' });
  return true;
}