import { deepEqual, equal } from './assert.js';
import { firstErrorField } from '../components/errors.js';
import { PRIORITIES } from '../views/guide/navigation.js';
import { auditActionLabel, auditTargetLabel } from '../views/admin/audit.js';

export default {
  name: 'accessibility',
  tests: [
    ['指南优先级筛选覆盖全部标签', () => {
      deepEqual([...PRIORITIES], ['必会', '常考', '了解', '查表定位']);
    }],
    ['表单错误按视觉顺序聚焦', () => {
      const errors = {
        inviteCode: '请输入邀请码',
        password: '密码至少 8 位'
      };
      equal(firstErrorField(errors, ['username', 'displayName', 'password', 'inviteCode']), 'password');
    }],
    ['管理动作与对象有中文可读名称', () => {
      equal(auditActionLabel('USER_QUOTA_RESET'), '充值恢复额度');
      equal(auditActionLabel('INVITE_DISABLE'), '停用邀请码');
      equal(auditTargetLabel('USER'), '用户');
      equal(auditTargetLabel('INVITE'), '邀请码');
      equal(auditActionLabel('UNKNOWN_ACTION'), 'UNKNOWN_ACTION');
    }],
    ['空错误集合不强制聚焦', () => {
      equal(firstErrorField({}, ['username', 'password']), '');
      equal(firstErrorField(null, ['username']), '');
    }]
  ]
};