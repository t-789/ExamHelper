import { deepEqual, equal } from './assert.js';
import { auditActionLabel, parseAuditDetail } from '../views/admin/audit.js';

export default {
  name: 'audit',
  tests: [
    ['合法 JSON 详情解析为键值', () => {
      const parsed = parseAuditDetail('{"date":"2026-11-12","beforeUsed":1200}');
      equal(parsed.ok, true);
      deepEqual(parsed.entries, [
        { key: 'date', value: '2026-11-12' },
        { key: 'beforeUsed', value: '1200' }
      ]);
    }],
    ['非法 JSON 显示详情不可用', () => {
      equal(parseAuditDetail('{oops').ok, false);
      equal(parseAuditDetail('').ok, false);
      equal(parseAuditDetail(null).ok, false);
    }],
    ['数组与原始值不作为合法详情对象', () => {
      equal(parseAuditDetail('[1,2]').ok, false);
      equal(parseAuditDetail('"text"').ok, false);
      equal(parseAuditDetail('123').ok, false);
    }],
    ['空对象返回无附加详情', () => {
      const parsed = parseAuditDetail('{}');
      equal(parsed.ok, true);
      deepEqual(parsed.entries, []);
    }],
    ['动作中文映射与未知动作回退', () => {
      equal(auditActionLabel('USER_QUOTA_RESET'), '充值恢复额度');
      equal(auditActionLabel('USER_BUDGET_SET'), '设置基础额度');
      equal(auditActionLabel('INVITE_CREATE'), '生成邀请码');
      equal(auditActionLabel('SOMETHING_NEW'), 'SOMETHING_NEW');
      equal(auditActionLabel(null), '未知操作');
    }],
    ['嵌套对象序列化为文本而不执行', () => {
      const parsed = parseAuditDetail('{"a":{"b":1}}');
      equal(parsed.entries[0].value, '{"b":1}');
    }]
  ]
};