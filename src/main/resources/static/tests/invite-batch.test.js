import { deepEqual, equal } from './assert.js';
import { batchView, inviteCountFromInput } from '../components/invite-batch-dialog.js';

export default {
  name: 'invite-batch',
  tests: [
    ['生成数量必须是 1–50 的整数', () => {
      equal(inviteCountFromInput('1'), 1);
      equal(inviteCountFromInput('50'), 50);
      equal(inviteCountFromInput('0'), null);
      equal(inviteCountFromInput('51'), null);
      equal(inviteCountFromInput('1.5'), null);
      equal(inviteCountFromInput('abc'), null);
      equal(inviteCountFromInput(''), null);
    }],
    ['批次视图只保留明文与批次号', () => {
      const view = batchView({
        batchId: 'b1',
        codes: ['ABCD1234', 'EFGH5678'],
        bonusTokens: 50000,
        expiresAt: null,
        note: '明文仅本次返回'
      });
      deepEqual(view.codes, ['ABCD1234', 'EFGH5678']);
      equal(view.count, 2);
      equal(view.batchId, 'b1');
      equal('bonusTokens' in view, false);
      equal('expiresAt' in view, false);
    }],
    ['无效响应安全降级', () => {
      const view = batchView(null);
      deepEqual(view.codes, []);
      equal(view.count, 0);
      equal(view.batchId, '');
    }],
    ['过滤空邀请码', () => {
      const view = batchView({ batchId: 'b2', codes: ['A', '', null, 'B'] });
      deepEqual(view.codes, ['A', 'B']);
      equal(view.count, 2);
    }]
  ]
};