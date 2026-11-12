import { equal } from './assert.js';
import { ApiError } from '../api.js';
import {
  clearPasswordOnly,
  fieldErrorMessage,
  firstErrorField,
  friendlyError
} from '../components/errors.js';

export default {
  name: 'feedback',
  tests: [
    ['401 会话失效单独分类', () => {
      const info = friendlyError(new ApiError('登录过期', { status: 401, kind: 'session' }));
      equal(info.kind, 'session');
      equal(info.title, '会话已失效');
      equal(info.retryable, false);
    }],
    ['停用账号沿用会话失效分类', () => {
      const info = friendlyError(new ApiError('账号已停用', { status: 403, code: 'USER_DISABLED', kind: 'session' }));
      equal(info.kind, 'session');
    }],
    ['5xx 为系统错误且不暴露内部正文', () => {
      const info = friendlyError(new ApiError('SQL select * from user', { status: 500, kind: 'system' }));
      equal(info.kind, 'system');
      equal(info.title, '服务暂时不可用');
      equal(info.message.includes('SQL'), false);
      equal(info.retryable, true);
    }],
    ['业务错误保留后端安全文案与错误码', () => {
      const info = friendlyError(new ApiError('邀请码无效或不可用', { status: 400, code: 'INVITE_INVALID', kind: 'business' }));
      equal(info.kind, 'business');
      equal(info.message, '邀请码无效或不可用');
      equal(info.code, 'INVITE_INVALID');
      equal(info.retryable, false);
    }],
    ['未知错误安全降级', () => {
      const info = friendlyError(null);
      equal(info.kind, 'system');
      equal(info.retryable, true);
    }],
    ['字段错误取第一个用于聚焦', () => {
      const errors = { displayName: '请输入显示名称', inviteCode: '请输入邀请码' };
      equal(firstErrorField(errors, ['username', 'displayName', 'password', 'inviteCode']), 'displayName');
      equal(firstErrorField({}, ['username']), '');
      equal(fieldErrorMessage(errors, 'inviteCode'), '请输入邀请码');
      equal(fieldErrorMessage(errors, 'password'), '');
    }],
    ['失败清理只影响密码', () => {
      const cleared = clearPasswordOnly({ username: 'alice', password: 'secret123' });
      equal(cleared.password, '');
      equal(cleared.username, 'alice');
    }]
  ]
};