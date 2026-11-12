export function assert(condition, message = '断言失败') {
  if (!condition) throw new Error(message);
}

export function equal(actual, expected, message = '') {
  if (!Object.is(actual, expected)) {
    throw new Error(`${message || '值不相等'}：期望 ${String(expected)}，实际 ${String(actual)}`);
  }
}

export function deepEqual(actual, expected, message = '') {
  const left = JSON.stringify(actual);
  const right = JSON.stringify(expected);
  if (left !== right) {
    throw new Error(`${message || '结构不相等'}：期望 ${right}，实际 ${left}`);
  }
}

export function includes(actual, expected, message = '') {
  if (!String(actual).includes(String(expected))) {
    throw new Error(`${message || '未包含期望内容'}：${String(actual)}`);
  }
}

export function throws(action, message = '期望抛出异常') {
  let thrown = false;
  try {
    action();
  } catch (error) {
    thrown = true;
  }
  if (!thrown) throw new Error(message);
}