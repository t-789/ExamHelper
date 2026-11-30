import { assert, deepEqual, equal } from './assert.js';
import { clearPasswordOnly, firstErrorField } from '../components/errors.js';
import {
  hasErrors,
  shouldKeepAuthDraft,
  toRegisterPayload,
  validateLoginForm,
  validateRegisterForm
} from '../model.js';
import { createStore } from '../store.js';
import { renderAuthView } from '../views/auth/form.js';
import { textOf } from './fake-dom.js';

const VALID = {
  username: 'alice_01',
  displayName: 'Alice',
  password: 'abc12345',
  confirmPassword: 'abc12345'
};

export default {
  name: 'auth',
  tests: [
    ['注册四项必填且免邀请码，一次性给出全部字段错误', () => {
      const errors = validateRegisterForm({});
      deepEqual(Object.keys(errors).sort(), [
        'confirmPassword',
        'displayName',
        'password',
        'username'
      ]);
      equal(hasErrors(errors), true);
    }],
    ['合法注册资料无错误（无需邀请码）', () => {
      deepEqual(validateRegisterForm(VALID), {});
    }],
    ['确认密码为空或不一致时阻止提交', () => {
      equal(validateRegisterForm({ ...VALID, confirmPassword: '' }).confirmPassword, '请再次输入密码');
      equal(validateRegisterForm({ ...VALID, confirmPassword: 'abc12346' }).confirmPassword, '两次输入的密码不一致');
      equal(validateRegisterForm(VALID).confirmPassword, undefined);
    }],
    ['用户名规则与后端一致', () => {
      equal(validateRegisterForm({ ...VALID, username: 'abc' }).username, '用户名需为 4–32 位字母、数字或下划线');
      equal(validateRegisterForm({ ...VALID, username: '中文名' }).username, '用户名需为 4–32 位字母、数字或下划线');
      equal(validateRegisterForm({ ...VALID, username: 'abcd' }).username, undefined);
    }],
    ['密码需 8 位且同时含字母和数字', () => {
      equal(validateRegisterForm({ ...VALID, password: 'abc123' }).password, '密码至少 8 位');
      equal(validateRegisterForm({ ...VALID, password: 'abcdefgh' }).password, '密码需同时包含字母和数字');
      equal(validateRegisterForm({ ...VALID, password: '12345678' }).password, '密码需同时包含字母和数字');
    }],
    ['密码不能与用户名相同', () => {
      equal(validateRegisterForm({ ...VALID, username: 'alice_01', password: 'alice_01' }).password, '密码不能与用户名相同');
    }],
    ['显示名称必填且限制长度', () => {
      equal(validateRegisterForm({ ...VALID, displayName: '   ' }).displayName, '请输入显示名称');
      equal(validateRegisterForm({ ...VALID, displayName: 'x'.repeat(33) }).displayName, '显示名称不能超过 32 个字符');
    }],
    ['登录只校验用户名与密码', () => {
      deepEqual(validateLoginForm({ username: '', password: '' }), {
        username: '请输入用户名',
        password: '请输入密码'
      });
      deepEqual(validateLoginForm({ username: 'alice_01', password: 'x' }), {});
    }],
    ['失败后只清两个密码字段，其他草稿保留', () => {
      const cleared = clearPasswordOnly(VALID);
      equal(cleared.password, '');
      equal(cleared.confirmPassword, '');
      equal(cleared.username, VALID.username);
      equal(cleared.displayName, VALID.displayName);
    }],
    ['确认密码与邀请码不提交、确认密码不进入草稿', () => {
      const payload = toRegisterPayload({ ...VALID, inviteCode: 'ABCD1234' });
      deepEqual(payload, {
        username: 'alice_01',
        password: 'abc12345',
        displayName: 'Alice'
      });
      equal('confirmPassword' in payload, false);
      equal('inviteCode' in payload, false);
      equal(shouldKeepAuthDraft('confirmPassword'), false);
      equal(shouldKeepAuthDraft('password'), true);
      equal(shouldKeepAuthDraft('username'), true);
    }],
    ['注册表单不再渲染邀请码输入框且提示开放注册', () => {
      const host = document.createElement('div');
      renderAuthView({ host, api: {}, store: createStore(), navigate: () => {} }, 'register');
      equal(host.querySelector('input[name="inviteCode"]'), null);
      assert(textOf(host).includes('账号享有每日免费额度'));
    }],
    ['按字段顺序定位第一个错误用于聚焦', () => {
      const errors = validateRegisterForm({ ...VALID, displayName: '' });
      equal(firstErrorField(errors, ['username', 'displayName', 'password', 'confirmPassword']), 'displayName');
      const passwordErrors = validateRegisterForm({ ...VALID, password: 'short', confirmPassword: 'short' });
      equal(firstErrorField(passwordErrors, ['username', 'displayName', 'password', 'confirmPassword']), 'password');
      const confirmErrors = validateRegisterForm({ ...VALID, confirmPassword: 'other123' });
      equal(firstErrorField(confirmErrors, ['username', 'displayName', 'password', 'confirmPassword']), 'confirmPassword');
    }]
  ]
};
