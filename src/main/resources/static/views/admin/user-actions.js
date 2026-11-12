import { confirmAction } from '../../components/confirm-dialog.js';
import { friendlyError } from '../../components/errors.js';
import { validateNonNegativeInteger } from '../../model.js';

function lockKey(action, user) {
  return `admin:${action}:${user.id}`;
}

export async function rechargeUser(options) {
  const { api, store, user } = options;
  const key = lockKey('recharge', user);
  if (!store.acquire(key)) return null;
  try {
    const confirmed = await confirmAction({
      title: '确认充值？',
      message: `将把「${user.displayName || user.username}」今日已用额度清零，恢复到原始额度。历史用量与审计记录不会被删除。`,
      confirmLabel: '确认充值'
    });
    if (!confirmed) return null;
    const data = await api.post(`/api/admin/users/${encodeURIComponent(user.id)}/quota/reset`, {});
    return {
      ok: true,
      usedToday: data.usedToday,
      resetAt: data.resetAt
    };
  } catch (error) {
    const info = friendlyError(error, { title: '充值失败' });
    return { ok: false, message: info.message };
  } finally {
    store.release(key);
  }
}

export async function setUserBudget(options) {
  const { api, store, user, value } = options;
  const error = validateNonNegativeInteger(value, { label: '基础日额度' });
  if (error) return { ok: false, message: error };
  const key = lockKey('budget', user);
  if (!store.acquire(key)) return null;
  try {
    const updated = await api.put(`/api/admin/users/${encodeURIComponent(user.id)}/budget`, {
      dailyBudgetTokens: Number(String(value).trim())
    });
    return { ok: true, user: updated };
  } catch (caught) {
    const info = friendlyError(caught, { title: '额度更新失败' });
    return { ok: false, message: info.message };
  } finally {
    store.release(key);
  }
}

export async function toggleUserStatus(options) {
  const { api, store, user } = options;
  const nextStatus = user.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE';
  const key = lockKey('status', user);
  if (!store.acquire(key)) return null;
  try {
    const confirmed = await confirmAction({
      title: nextStatus === 'DISABLED' ? '确认停用账号？' : '确认启用账号？',
      message: nextStatus === 'DISABLED'
        ? `停用后「${user.displayName || user.username}」将立即失去访问权限，已登录会话会在下次请求时被拒绝。`
        : `启用后「${user.displayName || user.username}」可以重新登录和使用。`,
      confirmLabel: nextStatus === 'DISABLED' ? '确认停用' : '确认启用',
      danger: nextStatus === 'DISABLED'
    });
    if (!confirmed) return null;
    const updated = await api.request(`/api/admin/users/${encodeURIComponent(user.id)}/status`, {
      method: 'PATCH',
      json: { status: nextStatus }
    });
    return { ok: true, user: updated };
  } catch (caught) {
    const info = friendlyError(caught, { title: '状态更新失败' });
    return { ok: false, message: info.message };
  } finally {
    store.release(key);
  }
}