import { equal } from './assert.js';
import { buildUsersQuery, normalizeUserFilters } from '../views/admin/users.js';

export default {
  name: 'admin-users',
  tests: [
    ['页码至少为 1 且搜索词去空白', () => {
      const filters = normalizeUserFilters({ page: 0, q: '  alice  ', status: 'ACTIVE' });
      equal(filters.page, 1);
      equal(filters.q, 'alice');
      equal(filters.status, 'ACTIVE');
    }],
    ['未知状态被忽略', () => {
      equal(normalizeUserFilters({ status: 'BANNED' }).status, '');
      equal(normalizeUserFilters({ status: '' }).status, '');
      equal(normalizeUserFilters({ status: 'DISABLED' }).status, 'DISABLED');
    }],
    ['搜索提交回到第 1 页', () => {
      const query = buildUsersQuery({ page: 1, q: 'bob', status: 'ACTIVE' });
      equal(query, 'page=1&size=20&q=bob&status=ACTIVE');
    }],
    ['空筛选不携带 q 与 status', () => {
      const query = buildUsersQuery({ page: 2, q: '   ', status: 'OTHER' });
      equal(query, 'page=2&size=20');
    }],
    ['分页大小可指定', () => {
      equal(buildUsersQuery({ page: 3 }, 50), 'page=3&size=50');
    }]
  ]
};