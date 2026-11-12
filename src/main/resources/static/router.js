export function parseHash(hash) {
  const raw = String(hash ?? '').replace(/^#/, '');
  const path = raw.trim() || '/';
  const parts = path.split('/').filter(Boolean);
  if (!parts.length) return { name: 'home', params: {}, path };

  const [head, ...rest] = parts;
  if (head === 'login') return { name: 'login', params: {}, path };
  if (head === 'register') return { name: 'register', params: {}, path };
  if (head === 'home') return { name: 'home', params: {}, path };
  if (head === 'courses' && rest[0]) {
    return { name: 'course', params: { id: decodeURIComponent(rest[0]) }, path };
  }
  if (head === 'tasks' && rest[0]) {
    const id = decodeURIComponent(rest[0]);
    if (rest[1] === 'guide') return { name: 'guide', params: { id }, path };
    return { name: 'task', params: { id }, path };
  }
  if (head === 'admin') {
    if (rest[0] === 'users' && rest[1]) {
      return { name: 'adminUser', params: { id: decodeURIComponent(rest[1]) }, path };
    }
    if (rest[0] === 'invites') return { name: 'adminInvites', params: {}, path };
    if (rest[0] === 'audit') return { name: 'adminAudit', params: {}, path };
    return { name: 'admin', params: {}, path };
  }
  return { name: 'unknown', params: { path }, path };
}

export const PUBLIC_ROUTES = Object.freeze(['login', 'register']);
export const USER_ROUTES = Object.freeze(['home', 'course', 'task', 'guide']);
export const ADMIN_ROUTES = Object.freeze(['admin', 'adminUser', 'adminInvites', 'adminAudit']);

export function routeHash(route) {
  const name = route && route.name;
  const params = (route && route.params) || {};
  if (name === 'login') return '#/login';
  if (name === 'register') return '#/register';
  if (name === 'home') return '#/home';
  if (name === 'course') return `#/courses/${encodeURIComponent(params.id)}`;
  if (name === 'task') return `#/tasks/${encodeURIComponent(params.id)}`;
  if (name === 'guide') return `#/tasks/${encodeURIComponent(params.id)}/guide`;
  if (name === 'admin') return '#/admin';
  if (name === 'adminUser') return `#/admin/users/${encodeURIComponent(params.id)}`;
  if (name === 'adminInvites') return '#/admin/invites';
  if (name === 'adminAudit') return '#/admin/audit';
  return '#/home';
}

export function homeForRole(role) {
  return role === 'ADMIN' ? 'admin' : 'home';
}

export function resolveRoute(route, session) {
  const status = (session && session.status) || 'unknown';
  const user = session && session.user;
  const name = route && route.name;

  if (status === 'unknown') return { type: 'loading' };
  if (name === 'unknown') {
    if (status !== 'authenticated') return { type: 'redirect', name: 'login', reason: 'unknown' };
    return { type: 'redirect', name: homeForRole(user && user.role), reason: 'unknown' };
  }

  if (status !== 'authenticated') {
    if (PUBLIC_ROUTES.includes(name)) return { type: 'render' };
    return { type: 'redirect', name: 'login', reason: 'anonymous' };
  }

  const role = user && user.role;
  if (role === 'ADMIN') {
    if (PUBLIC_ROUTES.includes(name)) return { type: 'redirect', name: 'admin', reason: 'authenticated' };
    if (ADMIN_ROUTES.includes(name)) return { type: 'render' };
    return { type: 'redirect', name: 'admin', reason: 'admin-only' };
  }

  if (ADMIN_ROUTES.includes(name)) return { type: 'redirect', name: 'home', reason: 'forbidden' };
  if (PUBLIC_ROUTES.includes(name)) return { type: 'redirect', name: 'home', reason: 'authenticated' };
  if (PUBLIC_ROUTES.includes(name)) return { type: 'render' };
  return { type: 'render' };
}

export function createRouter(options = {}) {
  const windowRef = options.window || window;
  const getSession = options.getSession;
  const views = options.views || {};
  const onDecision = options.onDecision || (() => {});
  let started = false;
  let current = { route: null, decision: { type: 'loading' } };

  function resolveCurrent() {
    const route = parseHash(windowRef.location.hash);
    let decision = resolveRoute(route, getSession());
    if (decision.type === 'redirect') {
      const target = routeHash({ name: decision.name });
      if (windowRef.location.hash !== target) {
        windowRef.location.hash = target;
        current = { route, decision };
        return current;
      }
      decision = { type: 'render', reason: 'guard-loop' };
    }
    current = { route, decision };
    onDecision({ route, decision, views });
    return current;
  }

  function start() {
    if (started) return;
    started = true;
    windowRef.addEventListener('hashchange', resolveCurrent);
    resolveCurrent();
  }

  function stop() {
    if (!started) return;
    started = false;
    windowRef.removeEventListener('hashchange', resolveCurrent);
  }

  return {
    start,
    stop,
    resolveCurrent,
    currentRoute: () => current.route,
    currentDecision: () => current.decision
  };
}