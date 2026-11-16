export function createPollingRegistry(options = {}) {
  const interval = Number.isFinite(Number(options.interval)) ? Number(options.interval) : 1000;
  const schedule = options.setTimeoutImpl || ((fn, ms) => setTimeout(fn, ms));
  const cancel = options.clearTimeoutImpl || (id => clearTimeout(id));
  const entries = new Map();
  let paused = false;

  function isCurrent(key, entry) {
    return entries.get(key) === entry;
  }

  function stop(key) {
    const entry = entries.get(key);
    if (!entry) return;
    entries.delete(key);
    cancel(entry.timer);
    entry.timer = null;
  }

  function stopAll() {
    entries.forEach(entry => cancel(entry.timer));
    entries.clear();
  }

  function pause() {
    if (paused) return;
    paused = true;
    entries.forEach(entry => {
      cancel(entry.timer);
      entry.timer = null;
    });
  }

  function resume() {
    if (!paused) return;
    paused = false;
    entries.forEach(entry => {
      if (entry.timer === null && !entry.running) entry.run();
    });
  }

  function start(key, task) {
    if (typeof task !== 'function') throw new TypeError('polling task must be a function');
    stop(key);
    const entry = { timer: null, running: false, task };

    entry.run = async () => {
      if (!isCurrent(key, entry) || entry.running) return;
      entry.running = true;
      let result;
      try {
        result = await entry.task({ key });
      } catch (error) {
        if (error && error.kind === 'session') {
          stopAll();
          return;
        }
        result = undefined;
      } finally {
        entry.running = false;
      }
      if (!isCurrent(key, entry) || paused) return;
      if (result === false) {
        stop(key);
        return;
      }
      entry.timer = schedule(() => {
        entry.timer = null;
        entry.run();
      }, interval);
    };

    entries.set(key, entry);
    entry.run();
    return () => stop(key);
  }

  function restart(key) {
    const entry = entries.get(key);
    if (!entry) return;
    cancel(entry.timer);
    entry.timer = null;
    if (!entry.running) entry.run();
  }

  return {
    interval,
    start,
    stop,
    stopAll,
    pause,
    resume,
    restart,
    has: key => entries.has(key),
    activeKeys: () => Array.from(entries.keys())
  };
}