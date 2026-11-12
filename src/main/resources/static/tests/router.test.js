import { deepEqual, equal } from './assert.js';
import {
  homeForRole,
  parseHash,
  resolveRoute,
  routeHash
} from '../router.js';

const USER_SESSION = { status: 'authenticated', user: { id: 'u1', role: 'USER' } };
const ADMIN_SESSION = { status: 'authenticated', user: { id: 'a1', role: 'ADMIN' } };
const ANONYMOUS = { status: 'anonymous', user: null };

export default {
  name: 'router',
  tests: [
    ['解析学生与管理路由', () => {
      deepEqual(parseHash('#/home'), { name: 'home', params: {}, path: '/home' });
      equal(parseHash('#/courses/c1').name, 'course');
      equal(parseHash('#/courses/c1').params.id, 'c1');
      equal(parseHash('#/tasks/t1').name, 'task');
      equal(parseHash('#/tasks/t1/guide').name, 'guide');
      equal(parseHash('#/admin').name, 'admin');
      equal(parseHash('#/admin/users/u1').name, 'adminUser');
      equal(parseHash('#/admin/users/u1').params.id, 'u1');
      equal(parseHash('#/admin/invites').name, 'adminInvites');
      equal(parseHash('#/admin/audit').name, 'adminAudit');
    }],
    ['历史兑换地址与未知路由归为 unknown', () => {
      equal(parseHash('#/invites/redeem').name, 'unknown');
      equal(parseHash('#/nope/deep').name, 'unknown');
    }],
    ['身份未知时只显示加载态', () => {
      deepEqual(resolveRoute({ name: 'home' }, { status: 'unknown', user: null }), { type: 'loading' });
    }],
    ['游客访问受保护页跳登录，认证页可渲染', () => {
      deepEqual(resolveRoute({ name: 'home' }, ANONYMOUS), { type: 'redirect', name: 'login', reason: 'anonymous' });
      deepEqual(resolveRoute({ name: 'admin' }, ANONYMOUS), { type: 'redirect', name: 'login', reason: 'anonymous' });
      deepEqual(resolveRoute({ name: 'login' }, ANONYMOUS), { type: 'render' });
      deepEqual(resolveRoute({ name: 'register' }, ANONYMOUS), { type: 'render' });
    }],
    ['学生访问管理路由回首页且不渲染', () => {
      deepEqual(resolveRoute({ name: 'admin' }, USER_SESSION), { type: 'redirect', name: 'home', reason: 'forbidden' });
      deepEqual(resolveRoute({ name: 'adminInvites' }, USER_SESSION), { type: 'redirect', name: 'home', reason: 'forbidden' });
      deepEqual(resolveRoute({ name: 'home' }, USER_SESSION), { type: 'render' });
      deepEqual(resolveRoute({ name: 'course' }, USER_SESSION), { type: 'render' });
    }],
    ['管理员访问学生路由回管理首页', () => {
      deepEqual(resolveRoute({ name: 'home' }, ADMIN_SESSION), { type: 'redirect', name: 'admin', reason: 'admin-only' });
      deepEqual(resolveRoute({ name: 'course' }, ADMIN_SESSION), { type: 'redirect', name: 'admin', reason: 'admin-only' });
      deepEqual(resolveRoute({ name: 'guide' }, ADMIN_SESSION), { type: 'redirect', name: 'admin', reason: 'admin-only' });
      deepEqual(resolveRoute({ name: 'login' }, ADMIN_SESSION), { type: 'redirect', name: 'admin', reason: 'authenticated' });
      deepEqual(resolveRoute({ name: 'adminUser' }, ADMIN_SESSION), { type: 'render' });
    }],
    ['未知路由按角色回首页', () => {
      deepEqual(resolveRoute({ name: 'unknown' }, USER_SESSION), { type: 'redirect', name: 'home', reason: 'unknown' });
      deepEqual(resolveRoute({ name: 'unknown' }, ADMIN_SESSION), { type: 'redirect', name: 'admin', reason: 'unknown' });
      deepEqual(resolveRoute({ name: 'unknown' }, ANONYMOUS), { type: 'redirect', name: 'login', reason: 'unknown' });
    }],
    ['routeHash 与 parseHash 往返一致', () => {
      equal(routeHash({ name: 'home' }), '#/home');
      equal(routeHash({ name: 'course', params: { id: 'c 1' } }), '#/courses/c%201');
      equal(parseHash(routeHash({ name: 'course', params: { id: 'c1' } })).params.id, 'c1');
      equal(parseHash(routeHash({ name: 'adminUser', params: { id: 'u1' } })).name, 'adminUser');
      equal(parseHash(routeHash({ name: 'guide', params: { id: 't1' } })).name, 'guide');
    }],
    ['角色首页固定', () => {
      equal(homeForRole('ADMIN'), 'admin');
      equal(homeForRole('USER'), 'home');
      equal(homeForRole(undefined), 'home');
    }]
  ]
};