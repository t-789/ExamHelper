import { equal } from './assert.js';
import { createStore } from '../store.js';
import { validateNonNegativeInteger } from '../model.js';

export default {
  name: 'admin-actions',
  tests: [
    ['基础额度只接受非负整数', () => {
      equal(validateNonNegativeInteger('0'), null);
      equal(validateNonNegativeInteger('1000'), null);
      equal(validateNonNegativeInteger('-1'), '额度必须是非负整数');
      equal(validateNonNegativeInteger('1.5'), '额度必须是非负整数');
      equal(validateNonNegativeInteger('1e3'), '额度必须是非负整数');
      equal(validateNonNegativeInteger('abc'), '额度必须是非负整数');
      equal(validateNonNegativeInteger(''), '请输入额度');
    }],
    ['额度超出范围被拒绝', () => {
      equal(validateNonNegativeInteger('1000000001'), '额度超出允许范围');
    }],
    ['充值 pending 锁阻止重复提交', () => {
      const store = createStore();
      equal(store.acquire('admin:recharge:u1'), true);
      equal(store.acquire('admin:recharge:u1'), false);
      store.release('admin:recharge:u1');
      equal(store.acquire('admin:recharge:u1'), true);
      store.release('admin:recharge:u1');
    }],
    ['不同用户的操作锁互不影响', () => {
      const store = createStore();
      equal(store.acquire('admin:status:u1'), true);
      equal(store.acquire('admin:status:u2'), true);
      store.release('admin:status:u1');
      store.release('admin:status:u2');
    }],
    ['取消操作不消耗锁的状态可恢复', () => {
      const store = createStore();
      const acquired = store.acquire('admin:budget:u1');
      equal(acquired, true);
      store.release('admin:budget:u1');
      equal(store.isPending('admin:budget:u1'), false);
    }]
  ]
};