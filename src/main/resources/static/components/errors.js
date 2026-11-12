export function friendlyError(error, context = {}) {
  if (!error) {
    return {
      kind: 'system',
      title: context.title || '加载失败',
      message: '发生了未知错误，请稍后重试。',
      retryable: true
    };
  }
  const status = Number(error.status || 0);
  if (error.kind === 'session' || status === 401) {
    return {
      kind: 'session',
      title: '会话已失效',
      message: error.message || '请重新登录。',
      retryable: false
    };
  }
  if (error.kind === 'system' || status >= 500) {
    return {
      kind: 'system',
      title: '服务暂时不可用',
      message: '请求未能完成，请稍后重试。',
      detail: error.message || '',
      retryable: true
    };
  }
  return {
    kind: 'business',
    title: context.title || '操作未完成',
    message: error.message || '请检查输入后重试。',
    code: error.code || '',
    retryable: false
  };
}

export function fieldErrorMessage(errors, field) {
  return (errors && errors[field]) || '';
}

export function firstErrorField(errors, order = []) {
  const keys = order.length ? order : Object.keys(errors || {});
  return keys.find(key => errors && errors[key]) || '';
}

export function clearPasswordOnly(values) {
  return { ...(values || {}), password: '', confirmPassword: '' };
}