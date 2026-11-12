export function createStore(initialState = {}) {
  let state = {
    session: { status: 'unknown', user: null, reason: '' },
    runtime: null,
    view: {},
    drafts: {},
    pending: new Set(),
    ...initialState
  };
  const listeners = new Set();

  function emit() {
    listeners.forEach(listener => listener(state));
  }

  function get() {
    return state;
  }

  function set(patch) {
    state = { ...state, ...patch };
    emit();
    return state;
  }

  function subscribe(listener) {
    listeners.add(listener);
    return () => listeners.delete(listener);
  }

  function setSession(status, user = null, reason = '') {
    return set({ session: { status, user: user || null, reason } });
  }

  function clearSession(reason = '') {
    return set({ session: { status: 'anonymous', user: null, reason }, view: {}, pending: new Set() });
  }

  function acquire(key) {
    if (state.pending.has(key)) return false;
    const next = new Set(state.pending);
    next.add(key);
    set({ pending: next });
    return true;
  }

  function release(key) {
    if (!state.pending.has(key)) return;
    const next = new Set(state.pending);
    next.delete(key);
    set({ pending: next });
  }

  function isPending(key) {
    return state.pending.has(key);
  }

  function setDraft(key, value) {
    return set({ drafts: { ...state.drafts, [key]: value } });
  }

  function getDraft(key) {
    return state.drafts[key];
  }

  function clearDraft(key) {
    const next = { ...state.drafts };
    delete next[key];
    return set({ drafts: next });
  }

  function setView(patch) {
    return set({ view: { ...state.view, ...patch } });
  }

  function resetView() {
    return set({ view: {} });
  }

  return {
    get,
    set,
    subscribe,
    setSession,
    clearSession,
    acquire,
    release,
    isPending,
    setDraft,
    getDraft,
    clearDraft,
    setView,
    resetView
  };
}