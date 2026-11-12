import { h, replaceChildren, toast } from '../../components/feedback.js';
import { clearPasswordOnly, firstErrorField } from '../../components/errors.js';
import {
  hasErrors,
  shouldKeepAuthDraft,
  toRegisterPayload,
  validateLoginForm,
  validateRegisterForm
} from '../../model.js';

const LOGIN_FIELDS = ['username', 'password'];
const REGISTER_FIELDS = ['username', 'displayName', 'password', 'confirmPassword', 'inviteCode'];

function field(options) {
  const id = `auth-${options.name}`;
  const errorId = `${id}-error`;
  const input = h('input', {
    id,
    name: options.name,
    type: options.type || 'text',
    autocomplete: options.autocomplete || 'off',
    placeholder: options.placeholder || '',
    value: options.value || '',
    'aria-describedby': options.error ? errorId : null,
    'aria-invalid': options.error ? 'true' : null
  });
  if (options.uppercase) input.addEventListener('input', () => {
    input.value = input.value.toUpperCase();
  });
  const wrap = h('div', { className: 'field' }, [
    h('label', { className: 'small muted', for: id, text: options.label }),
    input,
    options.hint ? h('p', { className: 'field-hint small muted', text: options.hint }) : null,
    options.error ? h('p', { className: 'field-error', id: errorId, role: 'alert', text: options.error }) : null
  ]);
  wrap._input = input;
  return wrap;
}

function readValues(form) {
  const values = {};
  form.querySelectorAll('input').forEach(input => {
    values[input.name] = input.name === 'inviteCode' ? input.value.trim().toUpperCase() : input.value;
  });
  return values;
}

function showFieldErrors(form, errors) {
  form.querySelectorAll('.field-error').forEach(node => node.remove());
  form.querySelectorAll('input').forEach(input => {
    input.removeAttribute('aria-invalid');
    input.removeAttribute('aria-describedby');
  });
  Object.entries(errors || {}).forEach(([name, message]) => {
    const input = form.querySelector(`input[name="${name}"]`);
    if (!input) return;
    input.setAttribute('aria-invalid', 'true');
    input.setAttribute('aria-describedby', `auth-${name}-error`);
    const node = h('p', {
      className: 'field-error',
      id: `auth-${name}-error`,
      role: 'alert',
      text: message
    });
    input.parentElement.appendChild(node);
  });
}

export function renderAuthView(ctx, mode) {
  const { host, api, store, navigate } = ctx;
  const fields = mode === 'register' ? REGISTER_FIELDS : LOGIN_FIELDS;
  const drafts = store.get().drafts || {};
  const prefix = `auth:${mode}:`;
  const values = {};
  fields.forEach(name => {
    values[name] = drafts[prefix + name] || '';
  });

  const form = h('form', { className: 'auth-form', novalidate: 'novalidate' }, []);
  form.appendChild(field({ name: 'username', label: '用户名', value: values.username, autocomplete: 'username' }));
  if (mode === 'register') {
    form.appendChild(field({
      name: 'displayName',
      label: '显示名称',
      value: values.displayName,
      autocomplete: 'nickname',
      hint: '必填，用于界面展示'
    }));
  }
  form.appendChild(field({
    name: 'password',
    label: '密码',
    type: 'password',
    value: '',
    autocomplete: mode === 'register' ? 'new-password' : 'current-password',
    hint: mode === 'register' ? '至少 8 位，需包含字母和数字' : ''
  }));
  if (mode === 'register') {
    form.appendChild(field({
      name: 'confirmPassword',
      label: '确认密码',
      type: 'password',
      value: '',
      autocomplete: 'new-password',
      hint: '请再次输入密码'
    }));
    form.appendChild(field({
      name: 'inviteCode',
      label: '邀请码',
      value: values.inviteCode,
      autocomplete: 'off',
      placeholder: '8 位邀请码',
      uppercase: true,
      hint: '邀请码仅用于注册，每个邀请码只能注册一个用户'
    }));
  }

  const errorBox = h('div', { className: 'notice notice-error', role: 'alert', hidden: 'hidden' }, []);
  const submit = h('button', {
    type: 'submit',
    className: 'primary wide',
    text: mode === 'register' ? '注册并登录' : '登录'
  });

  form.appendChild(errorBox);
  form.appendChild(submit);

  form.addEventListener('input', event => {
    const input = event.target;
    if (!input || !input.name) return;
    if (!shouldKeepAuthDraft(input.name)) return;
    store.setDraft(prefix + input.name, input.value);
  });

  form.addEventListener('submit', async event => {
    event.preventDefault();
    const current = readValues(form);
    const errors = mode === 'register' ? validateRegisterForm(current) : validateLoginForm(current);
    if (hasErrors(errors)) {
      showFieldErrors(form, errors);
      errorBox.hidden = true;
      const first = firstErrorField(errors, fields);
      const input = first ? form.querySelector(`input[name="${first}"]`) : null;
      if (input) input.focus();
      return;
    }
    showFieldErrors(form, {});
    errorBox.hidden = true;
    submit.disabled = true;
    submit.textContent = mode === 'register' ? '注册中…' : '登录中…';
    try {
      const body = mode === 'register'
        ? toRegisterPayload(current)
        : { username: current.username.trim(), password: current.password };
      const response = await api.post(`/api/auth/${mode}`, body);
      const user = response && response.user;
      fields.forEach(name => store.clearDraft(prefix + name));
      store.setSession('authenticated', user);
      toast(mode === 'register' ? '注册成功' : '登录成功');
      navigate(user && user.role === 'ADMIN' ? 'admin' : 'home');
    } catch (error) {
      const message = (error && error.message) || '请求失败，请稍后重试';
      errorBox.textContent = message;
      errorBox.hidden = false;
      const cleared = clearPasswordOnly(current);
      const passwordInput = form.querySelector('input[name="password"]');
      const confirmInput = form.querySelector('input[name="confirmPassword"]');
      if (passwordInput) passwordInput.value = cleared.password;
      if (confirmInput) confirmInput.value = cleared.confirmPassword;
      store.setDraft(prefix + 'password', '');
      store.setDraft(prefix + 'confirmPassword', '');
      submit.disabled = false;
      submit.textContent = mode === 'register' ? '注册并登录' : '登录';
      if (passwordInput) passwordInput.focus();
    }
  });

  replaceChildren(host, h('div', { className: 'auth-wrap' }, [
    h('section', { className: 'card auth-card' }, [
      h('h1', { className: 'auth-title', text: 'ExamHelper' }),
      h('p', { className: 'muted small', text: '上传课程资料，按章生成带原文出处的复习指南。' }),
      h('div', { className: 'auth-tabs', role: 'tablist' }, [
        h('button', {
          type: 'button',
          className: mode === 'login' ? 'active' : '',
          text: '登录',
          onclick: () => { if (mode !== 'login') navigate('login'); }
        }),
        h('button', {
          type: 'button',
          className: mode === 'register' ? 'active' : '',
          text: '注册',
          onclick: () => { if (mode !== 'register') navigate('register'); }
        })
      ]),
      form,
      h('p', { className: 'small muted auth-foot', text: '注册需要管理员发放的邀请码；邀请码不增加额度。' })
    ])
  ]));
  return form;
}