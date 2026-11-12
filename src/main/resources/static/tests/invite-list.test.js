import { equal } from './assert.js';
import { normalizeInvite } from '../views/admin/invites.js';

export default {
  name: 'invite-list',
  tests: [
    ['适配器不消费奖励与有效期字段', () => {
      const invite = normalizeInvite({
        code: 'SECRET12',
        codeMasked: 'SE****12',
        status: 'UNUSED',
        bonusTokens: 50000,
        expiresAt: 123456,
        usedBy: null,
        batchId: 'b1',
        createdAt: 1000
      });
      equal('bonusTokens' in invite, false);
      equal('expiresAt' in invite, false);
      equal(invite.codeMasked, 'SE****12');
    }],
    ['状态映射与停用权限', () => {
      equal(normalizeInvite({ status: 'UNUSED' }).statusLabel, '未使用');
      equal(normalizeInvite({ status: 'UNUSED' }).canDisable, true);
      equal(normalizeInvite({ status: 'USED' }).statusLabel, '已使用');
      equal(normalizeInvite({ status: 'USED' }).canDisable, false);
      equal(normalizeInvite({ status: 'DISABLED' }).statusLabel, '已停用');
      equal(normalizeInvite({ status: 'DISABLED' }).canDisable, false);
      equal(normalizeInvite({ status: 'EXPIRED' }).statusLabel, '不可用的历史数据');
      equal(normalizeInvite({ status: 'EXPIRED' }).canDisable, false);
    }],
    ['未知状态不提供停用能力', () => {
      const invite = normalizeInvite({ status: 'WEIRD', codeMasked: 'AB****CD' });
      equal(invite.statusLabel, '未知');
      equal(invite.canDisable, false);
    }],
    ['已使用项保留唯一绑定用户', () => {
      const invite = normalizeInvite({ status: 'USED', usedBy: 'u_123', usedAt: 2000 });
      equal(invite.usedBy, 'u_123');
      equal(invite.usedAt, 2000);
    }],
    ['空响应安全降级', () => {
      const invite = normalizeInvite(null);
      equal(invite.codeMasked, '');
      equal(invite.canDisable, false);
      equal(invite.createdAt, 0);
    }]
  ]
};