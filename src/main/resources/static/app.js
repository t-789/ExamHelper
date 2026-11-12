const app = document.getElementById('app');
const modeEl = document.getElementById('mode');

let pollTimer = null;
let runtime = { llmAvailable: false, mode: 'offline', authEnabled: true };
let currentUser = null;

const STATUS = {
  OK: ['已解析', 'ok'],
  SKIPPED: ['已跳过', 'skip'],
  LOW_TEXT: ['需 OCR', 'low'],
  ERROR: ['失败', 'err'],
  PROCESSING: ['处理中', 'run']
};

const TASK_STATUS = {
  PENDING: '排队中',
  RUNNING: '生成中',
  DONE: '已完成',
  PARTIAL: '部分完成（额度或预算用尽）',
  FAILED: '失败'
};

const TYPE = {
  HARD: ['硬核核心课', 'hard'],
  PASS: ['及格导向课', 'pass'],
  LOOKUP: ['开卷查阅课', 'lookup']
};

const ROLE = {
  LECTURE: '课件',
  EXAM: '真题',
  HOMEWORK: '作业',
  OTHER: '其他'
};

function esc(value) {
  return String(value ?? '').replace(/[&<>"']/g, ch => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
  }[ch]));
}

function fmt(n) {
  return Number(n || 0).toLocaleString('zh-CN');
}

function pct(value) {
  return (value * 100).toFixed(1) + '%';
}

function shortTime(ms) {
  if (!ms) return '—';
  const d = new Date(ms);
  const pad = n => String(n).padStart(2, '0');
  return `${d.getMonth() + 1}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

function schedule(fn, ms) {
  clearTimeout(pollTimer);
  pollTimer = setTimeout(fn, ms);
}

async function api(path, options) {
  const opts = options ? { ...options } : {};
  const method = (opts.method || 'GET').toUpperCase();
  if (method !== 'GET') {
    opts.headers = Object.assign({ 'X-Requested-With': 'XMLHttpRequest' }, opts.headers || {});
  }
  const res = await fetch(path, opts);
  const type = res.headers.get('content-type') || '';
  const data = type.includes('application/json') ? await res.json() : await res.text();
  if (!res.ok) {
    const err = new Error(data && data.error ? data.error : `请求失败（${res.status}）`);
    err.status = res.status;
    err.code = data && data.code;
    if (res.status === 401 && !path.startsWith('/api/auth/')) {
      currentUser = null;
      renderUserBox();
      renderAuth();
    }
    throw err;
  }
  return data;
}

function toast(message) {
  let el = document.querySelector('.toast');
  if (!el) {
    el = document.createElement('div');
    el.className = 'toast';
    document.body.appendChild(el);
  }
  el.textContent = message;
  el.classList.add('show');
  clearTimeout(el._timer);
  el._timer = setTimeout(() => el.classList.remove('show'), 2600);
}

function typeBadge(type) {
  const [label, cls] = TYPE[type] || TYPE.HARD;
  return `<span class="badge ${cls}">${label}</span>`;
}

function statusBadge(status) {
  const [label, cls] = STATUS[status] || [status || '未知', 'skip'];
  return `<span class="badge ${cls}">${label}</span>`;
}

// ---------------- 路由 ----------------

function route() {
  clearTimeout(pollTimer);
  const hash = location.hash.replace(/^#/, '') || '/';
  const parts = hash.split('/').filter(Boolean);
  if (parts[0] === 'course' && parts[1]) {
    renderCourse(parts[1]).catch(showFatal);
  } else if (parts[0] === 'task' && parts[1]) {
    loadTask(parts[1], true);
  } else if (parts[0] === 'admin') {
    renderAdmin().catch(showFatal);
  } else {
    renderHome().catch(showFatal);
  }
}

function showFatal(err) {
  app.innerHTML = `<div class="error-box">加载失败：${esc(err.message)}</div>`;
}

async function init() {
  try {
    runtime = await api('/api/health');
  } catch (e) {
    runtime = { llmAvailable: false, mode: 'offline', authEnabled: true, modelPro: '-' };
  }
  updateMode();
  window.addEventListener('hashchange', route);
  if (runtime.authEnabled === false) {
    currentUser = null;
    renderUserBox();
    route();
    return;
  }
  try {
    const me = await api('/api/auth/me');
    currentUser = me.user;
  } catch (e) {
    currentUser = null;
  }
  renderUserBox();
  if (currentUser) {
    route();
  } else {
    renderAuth();
  }
}

function updateMode() {
  const online = runtime.llmAvailable;
  modeEl.textContent = online
    ? `在线模式 · ${runtime.modelPro || '-'}`
    : '离线模式 · 规则抽取（未配置 API Key）';
  modeEl.className = 'mode ' + (online ? 'online' : 'offline');
}

function renderUserBox() {
  const box = document.getElementById('user-box');
  if (!box) return;
  if (!currentUser) {
    box.innerHTML = '';
    return;
  }
  box.innerHTML = `
    ${currentUser.role === 'ADMIN' ? '<a class="small" href="#/admin">管理后台</a>' : ''}
    <span class="small muted">${esc(currentUser.displayName || currentUser.username)}
      ${currentUser.role === 'ADMIN' ? '<span class="badge run">管理员</span>' : ''}</span>
    <button class="small" id="logout-btn">退出</button>`;
  const btn = document.getElementById('logout-btn');
  if (btn) {
    btn.addEventListener('click', async () => {
      try {
        await api('/api/auth/logout', { method: 'POST' });
      } catch (e) {
        // 会话可能已失效，忽略
      }
      currentUser = null;
      renderUserBox();
      renderAuth();
    });
  }
}

// ---------------- 登录 / 注册 ----------------

function renderAuth() {
  clearTimeout(pollTimer);
  app.innerHTML = `
    <div class="auth-wrap">
      <section class="card auth-card">
        <h1 style="margin-top:0">ExamHelper</h1>
        <p class="muted small">上传课程资料，按章生成带原文出处的复习指南。</p>
        <div class="auth-tabs">
          <button id="tab-login" class="active">登录</button>
          <button id="tab-register">注册</button>
        </div>
        <div id="auth-form"></div>
      </section>
    </div>`;
  document.getElementById('tab-login').addEventListener('click', () => authForm('login'));
  document.getElementById('tab-register').addEventListener('click', () => authForm('register'));
  authForm('login');
}

function authForm(kind) {
  document.querySelectorAll('.auth-tabs button').forEach(b => b.classList.remove('active'));
  document.getElementById(kind === 'login' ? 'tab-login' : 'tab-register').classList.add('active');
  const host = document.getElementById('auth-form');
  if (kind === 'login') {
    host.innerHTML = `
      <label class="small muted" for="auth-username">用户名</label>
      <input id="auth-username" type="text" autocomplete="username" style="margin:6px 0 12px">
      <label class="small muted" for="auth-password">密码</label>
      <input id="auth-password" type="password" autocomplete="current-password" style="margin:6px 0 12px">
      <button class="primary" id="auth-submit" style="width:100%">登录</button>
      <p class="small muted" style="margin-bottom:0">没有账号？点击右上角「注册」，需要管理员发放的邀请码。</p>`;
  } else {
    host.innerHTML = `
      <label class="small muted" for="auth-username">用户名</label>
      <input id="auth-username" type="text" autocomplete="username"
        placeholder="4–32 位字母、数字或下划线" style="margin:6px 0 12px">
      <label class="small muted" for="auth-display">昵称（可选）</label>
      <input id="auth-display" type="text" style="margin:6px 0 12px">
      <label class="small muted" for="auth-password">密码</label>
      <input id="auth-password" type="password" autocomplete="new-password"
        placeholder="至少 8 位，含字母和数字" style="margin:6px 0 12px">
      <label class="small muted" for="auth-invite">邀请码</label>
      <input id="auth-invite" type="text" placeholder="8 位，例如 A7K2M9QX"
        style="margin:6px 0 12px;text-transform:uppercase">
      <button class="primary" id="auth-submit" style="width:100%">注册并登录</button>`;
  }
  document.getElementById('auth-submit').addEventListener('click', () => submitAuth(kind));
}

async function submitAuth(kind) {
  const btn = document.getElementById('auth-submit');
  const username = document.getElementById('auth-username').value.trim();
  const password = document.getElementById('auth-password').value;
  if (!username || !password) {
    toast('请填写用户名和密码');
    return;
  }
  const body = kind === 'login'
    ? { username, password }
    : {
        username,
        password,
        displayName: document.getElementById('auth-display').value.trim(),
        inviteCode: document.getElementById('auth-invite').value.trim().toUpperCase()
      };
  btn.disabled = true;
  btn.textContent = kind === 'login' ? '登录中…' : '注册中…';
  try {
    const resp = await api(`/api/auth/${kind}`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body)
    });
    currentUser = resp.user;
    renderUserBox();
    location.hash = '#/';
    route();
    toast(kind === 'login' ? '已登录' : '注册成功');
  } catch (e) {
    toast(e.message);
    btn.disabled = false;
    btn.textContent = kind === 'login' ? '登录' : '注册并登录';
  }
}

// ---------------- 课程列表 ----------------

async function renderHome() {
  const list = await api('/api/courses');
  const items = list.map(item => {
    const c = item.course;
    return `
      <a class="course-item" href="#/course/${esc(c.id)}">
        <div class="grow">
          <div class="name">${esc(c.name)}</div>
          <div class="meta">${item.documentCount} 份资料 · ${item.chunkCount} 个片段 ·
            基线 ${fmt(item.baselineTokens)} tokens · ${item.taskCount} 个任务</div>
        </div>
        ${typeBadge(c.type)}
        <span class="muted">→</span>
      </a>`;
  }).join('');

  app.innerHTML = `
    <div class="grid">
      <section class="card">
        <h2>我的课程</h2>
        ${list.length ? `<div class="course-list">${items}</div>`
          : '<p class="muted">还没有课程。先在右侧创建一门课，再导入老师下发的资料。</p>'}
        <p class="small muted" style="margin-top:14px">
          ${currentUser && currentUser.role === 'ADMIN'
            ? '下载课件后可以直接上传 zip；管理员也可以从服务器目录导入 <span class="mono">资料样例</span>。'
            : '下载课件后直接上传 zip 压缩包即可，系统会保留相对路径并自动跳过无关文件。'}
        </p>
      </section>
      <section class="card">
        <h2>新建课程</h2>
        <label class="small muted" for="course-name">课程名称</label>
        <input id="course-name" type="text" placeholder="例如：概率论与数理统计" style="margin:6px 0 12px">
        <label class="small muted" for="course-type">课程类型（决定生成深度）</label>
        <select id="course-type" style="margin:6px 0 12px">
          <option value="HARD">硬核核心课 · 定义/定理/综合题</option>
          <option value="PASS">及格导向课 · 必考点优先</option>
          <option value="LOOKUP">开卷查阅课 · 索引为主，不出题</option>
        </select>
        <button class="primary" id="create-course">创建课程</button>
        <p class="small muted" style="margin-top:12px">
          当前：${runtime.llmAvailable ? '已检测到 LLM API Key，将使用按章生成' : '未配置 LLM API Key，将使用离线抽取式生成'}
        </p>
      </section>
    </div>`;

  document.getElementById('create-course').addEventListener('click', async () => {
    const name = document.getElementById('course-name').value.trim();
    const type = document.getElementById('course-type').value;
    if (!name) {
      toast('请先填写课程名称');
      return;
    }
    try {
      const course = await api('/api/courses', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ name, type })
      });
      location.hash = `#/course/${course.id}`;
    } catch (e) {
      toast(e.message);
    }
  });
}

// ---------------- 课程详情 ----------------

async function renderCourse(id) {
  const isAdmin = !!(currentUser && currentUser.role === 'ADMIN');
  const [courseResp, docs, map, stats, tasks, roots, importState, indexState, km] = await Promise.all([
    api(`/api/courses`).then(list => list.find(x => x.course.id === id)?.course),
    api(`/api/courses/${id}/documents`),
    api(`/api/courses/${id}/map`),
    api(`/api/courses/${id}/stats`),
    api(`/api/courses/${id}/tasks`),
    isAdmin ? api('/api/import-roots').catch(() => ({ roots: [] })) : Promise.resolve({ roots: [] }),
    api(`/api/courses/${id}/import-status`),
    api(`/api/courses/${id}/index-status`).catch(() => ({ status: 'IDLE', phase: 'IDLE' })),
    api(`/api/courses/${id}/knowledge-map`).catch(() => null)
  ]);
  if (!courseResp) {
    app.innerHTML = '<div class="error-box">课程不存在或已删除</div>';
    return;
  }
  const course = courseResp;

  const rootOptions = [];
  roots.roots.forEach(root => {
    rootOptions.push(`<option value="${esc(root.path)}">${esc(root.name)}（整个目录）</option>`);
    root.children.forEach(child => {
      rootOptions.push(`<option value="${esc(child.path)}">${esc(child.name)}</option>`);
    });
  });

  const docRows = docs.slice(0, 400).map(d => `
    <tr>
      <td class="path">${esc(d.relPath)}</td>
      <td>${ROLE[d.role] || d.role || '—'}</td>
      <td>${d.pages || 0}</td>
      <td>${fmt(d.rawChars)} → ${fmt(d.cleanChars)}</td>
      <td>${statusBadge(d.status)}</td>
      <td class="small muted">${esc(d.skipReason || '')}</td>
    </tr>`).join('');

  const mapRows = map.map(ch => `
    <tr>
      <td><strong>${esc(ch.name)}</strong></td>
      <td>${ch.documents}</td>
      <td>${ch.chunks}</td>
      <td>${fmt(ch.estTokens)}</td>
    </tr>`).join('');

  const treeChapters = (km && km.tree && km.tree.chapters) || [];
  const treeHtml = treeChapters.length ? treeChapters.map(ch => `
    <details class="tree-node">
      <summary><strong>${esc(ch.name)}</strong>
        <span class="small muted">· ${ch.chunkCount} 片段 · ${fmt(ch.estTokens)} tokens</span></summary>
      <ul class="small">
        ${(ch.sections || []).map(sec => `
          <li>${esc(sec.name)}
            <span class="muted">· ${fmt(sec.estTokens)} tokens</span>
            <ul>${(sec.points || []).slice(0, 8).map(p => `
              <li><a href="/api/chunks/${esc(p.chunkId)}" target="_blank" rel="noopener">
                ${esc(p.summary || p.chunkId)}</a>
                <span class="muted">· ${esc(p.priority)}</span></li>`).join('')}</ul>
          </li>`).join('')}
      </ul>
    </details>`).join('') : '<p class="muted small">建立索引后可展开三级地图。</p>';

  const taskItems = tasks.map(item => `
    <a class="task-item" href="#/task/${esc(item.task.id)}">
      <div class="grow">
        <div>${esc(item.task.request)}</div>
        <div class="small muted">${shortTime(item.task.createdAt)} · ${item.sections} 章 ·
          ${fmt(item.tokens.promptTokens + item.tokens.completionTokens)} tokens</div>
      </div>
      <span class="badge ${item.task.status === 'DONE' ? 'ok' : item.task.status === 'PARTIAL' ? 'low' : item.task.status === 'FAILED' ? 'err' : 'run'}">
        ${TASK_STATUS[item.task.status] || item.task.status}
      </span>
    </a>`).join('');

  app.innerHTML = `
    <p class="small"><a href="#/">← 返回课程列表</a></p>
    <div class="row" style="margin-bottom:14px">
      <div class="grow" style="flex:1">
        <h1>${esc(course.name)} ${typeBadge(course.type)}</h1>
        <p class="muted small" style="margin:0">课程 ID <span class="mono">${esc(course.id)}</span></p>
      </div>
      <button class="danger" id="delete-course">删除课程</button>
    </div>

    <div class="card">
      <div class="stats">
        <div class="stat"><div class="num">${stats.documents}</div><div class="label">资料文件</div></div>
        <div class="stat"><div class="num">${stats.chunks}</div><div class="label">可检索片段</div></div>
        <div class="stat"><div class="num">${fmt(stats.baselineTokens)}</div><div class="label">清洗后 token 基线</div></div>
        <div class="stat"><div class="num">${fmt(stats.rawBaselineTokens)}</div><div class="label">原始全文 token 基线</div></div>
      </div>
    </div>

    <div class="grid">
      <div>
        <section class="card">
          <h2>导入资料</h2>
          ${isAdmin ? `
          <div class="row" style="margin-bottom:10px">
            <select id="root-select" style="max-width:520px">
              ${rootOptions.join('') || '<option value="">未配置可导入目录</option>'}
            </select>
            <button class="primary" id="import-dir">从服务器目录导入</button>
          </div>
          <div class="row" style="margin-bottom:10px">
            <input id="custom-path" type="text" placeholder="或手填允许范围内的绝对路径">
            <button id="import-custom">导入该路径</button>
          </div>
          <hr style="border:0;border-top:1px solid var(--line);margin:14px 0">` : ''}
          <div class="row">
            <input type="file" id="zip-file" accept=".zip" class="file-input">
            <button id="pick-zip">选择 zip 压缩包</button>
            <button class="primary" id="upload-zip" disabled>上传并解析</button>
            <span id="import-status" class="small muted">${esc(importState.status === 'RUNNING' ? importState.message : '')}</span>
          </div>
          <p class="small muted" style="margin-bottom:0">
            只解析 pdf / ppt / pptx / doc / docx；自动跳过 <span class="mono">~$</span> 锁文件、
            隐藏文件与非白名单文件，并记录跳过原因。
          </p>
          <div id="import-progress" class="small muted" style="margin-top:8px">
            ${importState.status === 'RUNNING' ? `已处理 ${importState.done} / ${importState.total}` : ''}
          </div>
        </section>

        <section class="card">
          <div class="row" style="justify-content:space-between;margin-bottom:8px">
            <h2 style="margin:0">资料清单</h2>
            <button class="small" id="refresh-docs">刷新</button>
          </div>
          ${docs.length ? `
            <div class="table-wrap table-scroll">
              <table>
                <thead><tr><th>相对路径</th><th>角色</th><th>页/张</th><th>字数（原→净）</th><th>状态</th><th>说明</th></tr></thead>
                <tbody>${docRows}</tbody>
              </table>
            </div>
            ${docs.length > 400 ? `<p class="small muted">仅显示前 400 个文件，共 ${docs.length} 个。</p>` : ''}
          ` : '<p class="muted">还没有资料，先导入课件。</p>'}
        </section>
      </div>

      <div>
        <section class="card">
          <h2>知识地图</h2>
          <div class="row" style="margin-bottom:8px">
            <button id="build-index">建立索引</button>
            <span id="index-status" class="small muted">
              ${esc(indexState.status === 'RUNNING'
                ? `索引中：${indexState.processed} / ${indexState.total}`
                : indexState.mapVersion ? `地图 v${indexState.mapVersion} · ${indexState.mode}` : '未建立')}
            </span>
          </div>
          ${map.length ? `
            <div class="table-wrap">
              <table>
                <thead><tr><th>章节</th><th>文件</th><th>片段</th><th>tokens</th></tr></thead>
                <tbody>${mapRows}</tbody>
              </table>
            </div>
            <p class="small muted">按相对路径自动归纳章节，不消耗 token。</p>
            <div class="tree">${treeHtml}</div>
          ` : '<p class="muted">导入资料后自动生成。</p>'}
        </section>

        <section class="card">
          <h2>生成复习指南</h2>
          <textarea id="request" placeholder="例如：重点整理第三章，列出必考点、公式适用条件和易错点"></textarea>
          <div class="row" style="margin-top:10px">
            <button class="primary" id="generate">开始生成</button>
            <span class="small muted">按章循环，只把章节摘要带到下一章</span>
          </div>
        </section>

        <section class="card">
          <h2>生成任务</h2>
          ${taskItems || '<p class="muted">还没有生成任务。</p>'}
        </section>
      </div>
    </div>`;

  bindCourseEvents(id);
  if (importState.status === 'RUNNING') {
    schedule(() => pollImport(id), 1500);
  }
  if (indexState.status === 'RUNNING') {
    schedule(() => pollIndex(id), 1500);
  }
  if (tasks.some(t => t.task.status === 'RUNNING' || t.task.status === 'PENDING')) {
    schedule(() => renderCourse(id).catch(showFatal), 2500);
  }
}

function bindCourseEvents(id) {
  const zipInput = document.getElementById('zip-file');
  const uploadBtn = document.getElementById('upload-zip');

  document.getElementById('delete-course').addEventListener('click', async () => {
    if (!confirm('删除课程会一并删除解析结果与生成记录，确定吗？')) return;
    try {
      await api(`/api/courses/${id}`, { method: 'DELETE' });
      location.hash = '#/';
    } catch (e) {
      toast(e.message);
    }
  });

  const importDirBtn = document.getElementById('import-dir');
  if (importDirBtn) {
    importDirBtn.addEventListener('click', () => {
      const path = document.getElementById('root-select').value;
      if (!path) {
        toast('没有可导入的服务器目录');
        return;
      }
      startImport(id, path);
    });
  }

  const importCustomBtn = document.getElementById('import-custom');
  if (importCustomBtn) {
    importCustomBtn.addEventListener('click', () => {
      const path = document.getElementById('custom-path').value.trim();
      if (!path) {
        toast('请填写路径');
        return;
      }
      startImport(id, path);
    });
  }

  document.getElementById('pick-zip').addEventListener('click', () => zipInput.click());

  zipInput.addEventListener('change', () => {
    uploadBtn.disabled = !zipInput.files.length;
  });

  uploadBtn.addEventListener('click', async () => {
    if (!zipInput.files.length) return;
    const form = new FormData();
    form.append('file', zipInput.files[0]);
    uploadBtn.disabled = true;
    uploadBtn.textContent = '上传中…';
    try {
      await api(`/api/courses/${id}/upload`, { method: 'POST', body: form });
      toast('已开始上传解析');
      pollImport(id);
    } catch (e) {
      toast(e.message);
      uploadBtn.disabled = false;
      uploadBtn.textContent = '上传并解析';
    }
  });

  document.getElementById('refresh-docs').addEventListener('click', () => {
    renderCourse(id).catch(showFatal);
  });

  const buildIndex = document.getElementById('build-index');
  if (buildIndex) {
    buildIndex.addEventListener('click', async () => {
      buildIndex.disabled = true;
      try {
        await api(`/api/courses/${id}/index`, { method: 'POST' });
        toast('已开始建立索引');
        pollIndex(id);
      } catch (e) {
        toast(e.message);
        buildIndex.disabled = false;
      }
    });
  }

  document.getElementById('generate').addEventListener('click', async () => {
    const request = document.getElementById('request').value.trim() || '生成完整复习提纲';
    const btn = document.getElementById('generate');
    btn.disabled = true;
    btn.textContent = '正在创建任务…';
    try {
      const task = await api(`/api/courses/${id}/tasks`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ request })
      });
      location.hash = `#/task/${task.id}`;
    } catch (e) {
      toast(e.message);
      btn.disabled = false;
      btn.textContent = '开始生成';
    }
  });
}

async function startImport(id, path) {
  try {
    await api(`/api/courses/${id}/import`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ path })
    });
    toast('已开始解析，页面会自动刷新');
    pollImport(id);
  } catch (e) {
    toast(e.message);
  }
}

async function pollIndex(id) {
  try {
    const st = await api(`/api/courses/${id}/index-status`);
    const el = document.getElementById('index-status');
    if (el) {
      el.textContent = st.status === 'RUNNING'
        ? `索引中：${st.processed} / ${st.total}（${st.phase}）`
        : st.status === 'DONE' ? `完成 · 地图 v${st.mapVersion} · ${st.mode}`
          : st.status === 'FAILED' ? '索引失败' : '未建立';
    }
    if (st.status === 'RUNNING') {
      schedule(() => pollIndex(id), 1500);
    } else {
      toast(st.status === 'DONE' ? '索引完成' : st.status === 'FAILED' ? '索引失败' : '');
      schedule(() => renderCourse(id).catch(showFatal), 800);
    }
  } catch (e) {
    // 页面已切走时忽略
  }
}

async function pollImport(id) {
  try {
    const st = await api(`/api/courses/${id}/import-status`);
    const text = document.getElementById('import-status');
    const progress = document.getElementById('import-progress');
    if (text) text.textContent = st.message || '';
    if (progress && st.total) progress.textContent = `已处理 ${st.done} / ${st.total}`;
    if (st.status === 'RUNNING') {
      schedule(() => pollImport(id), 1500);
    } else if (st.status === 'DONE' || st.status === 'FAILED') {
      toast(st.status === 'DONE' ? '导入完成' : st.message);
      schedule(() => renderCourse(id).catch(showFatal), 800);
    }
  } catch (e) {
    // 页面已切走时忽略
  }
}

// ---------------- 任务与 token 看板 ----------------

async function loadTask(id) {
  let data;
  try {
    data = await api(`/api/tasks/${id}`);
  } catch (e) {
    app.innerHTML = `<div class="error-box">${esc(e.message)}</div>`;
    return;
  }
  const [tokenData, reviewData] = await Promise.all([
    api(`/api/tasks/${id}/tokens`).catch(() => null),
    api(`/api/tasks/${id}/review`).catch(() => null)
  ]);
  renderTaskView(id, data, tokenData, reviewData);
  if (data.task.status === 'PENDING' || data.task.status === 'RUNNING') {
    schedule(() => loadTask(id), 1500);
  }
}

function renderTaskView(id, data, tokenData, reviewData) {
  const task = data.task;
  const tokens = data.tokens || { promptTokens: 0, cacheHitTokens: 0, completionTokens: 0, calls: 0 };
  const used = (tokens.promptTokens || 0) + (tokens.completionTokens || 0);
  const baseline = task.baselineTokens || 0;
  const rawBaseline = data.rawBaselineTokens || 0;
  const saved = baseline > 0 ? 1 - used / baseline : 0;
  const cacheRate = tokens.promptTokens > 0 ? tokens.cacheHitTokens / tokens.promptTokens : 0;
  const chapters = (data.plan && data.plan.chapters) || [];
  const doneCount = (data.sections || []).length;
  const progress = chapters.length ? doneCount / chapters.length : 0;
  const warnings = data.warnings || [];
  const running = task.status === 'PENDING' || task.status === 'RUNNING';

  const traceRows = (data.traces || []).map(t => `
    <tr>
      <td>${esc(t.agent)}</td>
      <td class="mono">${esc(t.model)}</td>
      <td>${fmt(t.promptTokens)}</td>
      <td>${fmt(t.cacheHitTokens)}</td>
      <td>${fmt(t.completionTokens)}</td>
      <td>${fmt(t.latencyMs)} ms</td>
    </tr>`).join('');

  const sectionRows = (data.sections || []).map(s => `
    <tr>
      <td>${s.idx + 1}</td>
      <td><strong>${esc(s.chapter)}</strong></td>
      <td>${fmt(s.inputTokens)}</td>
      <td>${fmt(s.outputTokens)}</td>
      <td class="small muted">${esc(s.memory || '')}</td>
    </tr>`).join('');

  const findings = (reviewData && reviewData.findings) || [];
  const reviewSummary = (reviewData && reviewData.summary) || { fatal: 0, warning: 0, rewritten: 0 };
  const warnHtml = warnings.length
    ? `<div class="warn-box"><strong>质检提示（${warnings.length}）</strong><ul style="margin:6px 0 0;padding-left:20px">
        ${warnings.map(w => `<li>${esc(w)}</li>`).join('')}</ul></div>`
    : '';
  const findingHtml = findings.length ? `
    <section class="card">
      <h2>质检结果</h2>
      <p class="small muted">致命 ${reviewSummary.fatal} · 警告 ${reviewSummary.warning} ·
        已重写 ${reviewSummary.rewritten} · LLM 复核 ${reviewSummary.llmReviewed ? '已执行' : '未执行'}</p>
      <ul class="small">${findings.map(f => `<li>
        <span class="badge ${f.severity === 'FATAL' ? 'err' : 'run'}">${f.severity === 'FATAL' ? '致命' : '警告'}</span>
        ${esc(f.message)}
        <span class="muted">（${esc(f.rule)} · ${f.source === 'LLM' ? '模型复核' : '规则'}${Number(f.resolved) === 1 ? ' · 已修复' : ''}）</span></li>`).join('')}</ul>
    </section>` : '';

  const agentRows = tokenData && tokenData.byAgent
    ? tokenData.byAgent.map(g => `<tr>
        <td>${esc(g.key)}</td><td>${fmt(g.promptTokens)}</td>
        <td>${fmt(g.cacheHitTokens)}</td><td>${fmt(g.completionTokens)}</td>
        <td>${g.calls}</td></tr>`).join('')
    : '';

  const errorHtml = task.status === 'FAILED'
    ? `<div class="error-box"><strong>生成失败：</strong>${esc(task.error || '未知错误')}</div>`
    : '';

  app.innerHTML = `
    <p class="small"><a href="#/course/${esc(task.courseId)}">← 返回课程</a></p>
    <div class="row" style="margin-bottom:14px">
      <div style="flex:1">
        <h1>${esc(task.request)}</h1>
        <p class="muted small" style="margin:0">
          任务 <span class="mono">${esc(task.id)}</span> ·
          ${TASK_STATUS[task.status] || task.status} ·
          ${shortTime(task.createdAt)}
        </p>
      </div>
      ${task.status === 'DONE' || task.status === 'PARTIAL'
        ? `<a href="/api/tasks/${esc(task.id)}/guide" target="_blank" rel="noopener">
             <button class="primary">打开复习指南 ↗</button></a>`
        : ''}
    </div>
    ${errorHtml}
    ${running ? `
      <div class="card">
        <h2>生成进度</h2>
        <div class="progress"><span style="width:${Math.round(progress * 100)}%"></span></div>
        <p class="small muted" style="margin:0">
          ${doneCount} / ${chapters.length || '?'} 章 · 当前状态：${TASK_STATUS[task.status] || task.status}
        </p>
      </div>` : ''}
    ${warnHtml}
    ${findingHtml}

    <div class="grid">
      <section class="card">
        <h2>token 看板</h2>
        <div class="stats">
          <div class="stat"><div class="num">${fmt(tokens.promptTokens)}</div><div class="label">输入 tokens</div></div>
          <div class="stat"><div class="num">${fmt(tokens.cacheHitTokens)}</div><div class="label">缓存命中 tokens</div></div>
          <div class="stat"><div class="num">${fmt(tokens.completionTokens)}</div><div class="label">输出 tokens</div></div>
          <div class="stat"><div class="num">${fmt(used)}</div><div class="label">本次合计</div></div>
        </div>
        <div class="progress" style="margin-top:14px">
          <span style="width:${Math.min(100, Math.max(0, Math.round(saved * 100)))}%"></span>
        </div>
        <p class="small muted" style="margin:4px 0 0">
          对照「清洗后全文一次输入」基线 ${fmt(baseline)} tokens：
          ${baseline > 0
            ? (used <= baseline
              ? `<strong>节省 ${pct(saved)}</strong>（仅用 ${fmt(used)} tokens）`
              : `本次比基线多 ${fmt(used - baseline)} tokens（章节较多或模型输出较长）`)
            : '暂无基线'}
        </p>
        <p class="small muted" style="margin:4px 0 0">
          原始全文基线 ${fmt(rawBaseline)} tokens · 缓存命中率 ${pct(cacheRate)} · 调用 ${tokens.calls || 0} 次
        </p>
        ${tokenData ? `<p class="small muted" style="margin:4px 0 0">
          可复算口径：缓存命中率 ${pct(tokenData.cacheRate)} ·
          节省率 ${pct(tokenData.savingRate)} · 基线 ${fmt(tokenData.baselineTokens)} tokens
        </p>` : ''}
        ${!runtime.llmAvailable && used === 0
          ? '<p class="small muted" style="margin-top:8px">离线模式未调用 LLM，因此实际消耗为 0；配置 API Key 后可看到真实用量。</p>'
          : ''}
        ${agentRows ? `
          <h3 style="font-size:.95rem;margin:16px 0 6px">按 Agent 汇总</h3>
          <div class="table-wrap"><table>
            <thead><tr><th>Agent</th><th>输入</th><th>缓存命中</th><th>输出</th><th>调用</th></tr></thead>
            <tbody>${agentRows}</tbody>
          </table></div>` : ''}
      </section>

      <section class="card">
        <h2>计划章节</h2>
        ${chapters.length ? `<ol class="chapter-list">
          ${chapters.map((c, i) => `<li>${esc(c.chapter)}
            <span class="small muted">· ${c.chunkCount ?? (c.chunkIds || []).length} 个片段 ·
            ${fmt(c.estTokens)} tokens</span>
            ${i < doneCount ? '<span class="badge ok">已完成</span>' : ''}</li>`).join('')}
        </ol>` : '<p class="muted">计划生成中…</p>'}
      </section>
    </div>

    ${traceRows ? `
      <section class="card">
        <h2>调用明细</h2>
        <div class="table-wrap">
          <table>
            <thead><tr><th>Agent</th><th>模型</th><th>输入</th><th>缓存命中</th><th>输出</th><th>耗时</th></tr></thead>
            <tbody>${traceRows}</tbody>
          </table>
        </div>
      </section>` : ''}

    ${sectionRows ? `
      <section class="card">
        <h2>章节与记忆</h2>
        <p class="small muted">每章完成后压缩为摘要（section_memory），仅摘要进入下一章，原文不重复传递。</p>
        <div class="table-wrap">
          <table>
            <thead><tr><th>#</th><th>章节</th><th>输入</th><th>输出</th><th>压缩记忆</th></tr></thead>
            <tbody>${sectionRows}</tbody>
          </table>
        </div>
      </section>` : ''}
  `;
}

// ---------------- 管理后台 ----------------

async function renderAdmin() {
  if (!currentUser || currentUser.role !== 'ADMIN') {
    app.innerHTML = '<div class="error-box">需要管理员权限</div>';
    return;
  }
  const [users, invites, audits] = await Promise.all([
    api('/api/admin/users?size=50'),
    api('/api/admin/invites?size=20'),
    api('/api/admin/audit?size=20')
  ]);

  const userRows = users.items.map(u => `
    <tr>
      <td><strong>${esc(u.username)}</strong>
        <div class="small muted">${esc(u.displayName || '')}</div></td>
      <td>${u.role === 'ADMIN' ? '管理员' : '学生'}</td>
      <td>${u.status === 'ACTIVE' ? '正常' : '已停用'}</td>
      <td>${fmt(u.effectiveDailyLimit)}</td>
      <td class="small">${fmt(u.usedToday)} / ${fmt(u.totalUsed)}</td>
      <td class="small">
        <button class="small" data-budget="${esc(u.id)}">改额度</button>
        <button class="small" data-reset="${esc(u.id)}">重置今日</button>
        <button class="small" data-status="${esc(u.id)}" data-next="${u.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE'}">
          ${u.status === 'ACTIVE' ? '停用' : '启用'}</button>
      </td>
    </tr>`).join('');

  const inviteRows = invites.items.map(i => `
    <tr>
      <td class="mono">${esc(i.codeMasked)}</td>
      <td>${fmt(i.bonusTokens)}</td>
      <td>${esc(i.status)}</td>
      <td class="small muted">${i.expiresAt ? shortTime(i.expiresAt) : '永久'}</td>
      <td>${i.status === 'UNUSED'
        ? '<button class="small danger" data-disable="' + esc(i.code) + '">停用</button>' : ''}</td>
    </tr>`).join('');

  const auditRows = audits.items.map(a => `
    <tr>
      <td class="small">${esc(a.action)}</td>
      <td class="small">${esc(a.targetId || '')}</td>
      <td class="small muted">${shortTime(a.createdAt)}</td>
    </tr>`).join('');

  app.innerHTML = `
    <p class="small"><a href="#/">← 返回课程列表</a></p>
    <h1>管理后台</h1>
    <div class="grid">
      <section class="card">
        <h2>发放邀请码</h2>
        <label class="small muted">数量（1–50）</label>
        <input id="invite-count" type="number" min="1" max="50" value="1" style="margin:6px 0 12px">
        <label class="small muted">每码奖励日额度</label>
        <input id="invite-bonus" type="number" min="1" value="50000" style="margin:6px 0 12px">
        <label class="small muted">有效天数（留空为永久）</label>
        <input id="invite-days" type="number" min="1" max="365" style="margin:6px 0 12px">
        <button class="primary" id="create-invites">生成</button>
        <div id="invite-result" class="small mono" style="margin-top:12px"></div>
      </section>
      <section class="card">
        <h2>用户（${users.total}）</h2>
        <div class="table-wrap"><table>
          <thead><tr><th>用户</th><th>角色</th><th>状态</th><th>有效额度</th><th>今日 / 累计</th><th>操作</th></tr></thead>
          <tbody>${userRows || '<tr><td colspan="6" class="muted">暂无用户</td></tr>'}</tbody>
        </table></div>
      </section>
    </div>
    <section class="card">
      <h2>邀请码</h2>
      <div class="table-wrap"><table>
        <thead><tr><th>码（脱敏）</th><th>奖励</th><th>状态</th><th>过期</th><th>操作</th></tr></thead>
        <tbody>${inviteRows || '<tr><td colspan="5" class="muted">暂无</td></tr>'}</tbody>
      </table></div>
    </section>
    <section class="card">
      <h2>审计日志</h2>
      <div class="table-wrap"><table>
        <thead><tr><th>动作</th><th>目标</th><th>时间</th></tr></thead>
        <tbody>${auditRows || '<tr><td colspan="3" class="muted">暂无</td></tr>'}</tbody>
      </table></div>
    </section>`;

  document.getElementById('create-invites').addEventListener('click', async () => {
    const count = Number(document.getElementById('invite-count').value || 1);
    const bonus = Number(document.getElementById('invite-bonus').value || 0);
    const daysRaw = document.getElementById('invite-days').value;
    const body = { count, bonusTokens: bonus };
    if (daysRaw) body.expiresInDays = Number(daysRaw);
    try {
      const resp = await api('/api/admin/invites', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body)
      });
      document.getElementById('invite-result').innerHTML =
        '本次生成（仅显示一次）：<br>' + resp.codes.map(esc).join('<br>');
      toast('已生成邀请码');
    } catch (e) {
      toast(e.message);
    }
  });

  document.querySelectorAll('[data-budget]').forEach(btn => {
    btn.addEventListener('click', async () => {
      const value = prompt('每日基础额度（0 = 全局默认 + 邀请码奖励）', '50000');
      if (value === null) return;
      try {
        await api(`/api/admin/users/${btn.dataset.budget}/budget`, {
          method: 'PUT',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ dailyBudgetTokens: Number(value) })
        });
        toast('已更新额度');
        renderAdmin().catch(showFatal);
      } catch (e) {
        toast(e.message);
      }
    });
  });

  document.querySelectorAll('[data-reset]').forEach(btn => {
    btn.addEventListener('click', async () => {
      if (!confirm('重置该用户今日额度计数？不会删除历史调用记录。')) return;
      try {
        await api(`/api/admin/users/${btn.dataset.reset}/quota/reset`, { method: 'POST' });
        toast('已重置');
        renderAdmin().catch(showFatal);
      } catch (e) {
        toast(e.message);
      }
    });
  });

  document.querySelectorAll('[data-status]').forEach(btn => {
    btn.addEventListener('click', async () => {
      try {
        await api(`/api/admin/users/${btn.dataset.status}/status`, {
          method: 'PATCH',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ status: btn.dataset.next })
        });
        toast('已更新状态');
        renderAdmin().catch(showFatal);
      } catch (e) {
        toast(e.message);
      }
    });
  });

  document.querySelectorAll('[data-disable]').forEach(btn => {
    btn.addEventListener('click', async () => {
      try {
        await api(`/api/admin/invites/${btn.dataset.disable}`, { method: 'PATCH' });
        toast('已停用');
        renderAdmin().catch(showFatal);
      } catch (e) {
        toast(e.message);
      }
    });
  });
}

init();