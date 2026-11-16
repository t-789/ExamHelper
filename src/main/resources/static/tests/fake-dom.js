class FakeClassList {
  constructor() {
    this.values = new Set();
  }

  add(...names) {
    names.forEach(name => this.values.add(String(name)));
  }

  remove(...names) {
    names.forEach(name => this.values.delete(String(name)));
  }

  toggle(name, force) {
    const value = String(name);
    const on = force === undefined ? !this.values.has(value) : Boolean(force);
    if (on) this.values.add(value);
    else this.values.delete(value);
    return on;
  }

  contains(name) {
    return this.values.has(String(name));
  }
}

class FakeTextNode {
  constructor(text) {
    this.nodeType = 3;
    this.textContent = String(text);
    this.children = [];
    this.parentNode = null;
  }
}

class FakeElement {
  constructor(tagName) {
    this.nodeType = 1;
    this.tagName = String(tagName || 'div').toUpperCase();
    this.children = [];
    this.childNodes = this.children;
    this.attributes = {};
    this.dataset = {};
    this.className = '';
    this.textContent = '';
    this.classList = new FakeClassList();
    this.listeners = {};
    this.value = '';
    this.hidden = false;
    this.disabled = false;
    this.files = null;
    this.isConnected = true;
    this.parentNode = null;
  }

  appendChild(node) {
    if (!node) return node;
    this.children.push(node);
    node.parentNode = this;
    return node;
  }

  replaceChildren(...nodes) {
    this.children = [];
    this.childNodes = this.children;
    nodes.forEach(node => {
      if (node) this.appendChild(node);
    });
  }

  removeChild(node) {
    this.children = this.children.filter(item => item !== node);
  }

  remove() {
    if (this.parentNode) this.parentNode.removeChild(this);
  }

  setAttribute(name, value) {
    this.attributes[String(name)] = String(value);
    if (name === 'class') this.className = String(value);
    if (name === 'value') this.value = String(value);
    if (String(name).startsWith('data-')) {
      this.dataset[String(name).slice(5)] = String(value);
    }
  }

  getAttribute(name) {
    return Object.prototype.hasOwnProperty.call(this.attributes, name)
      ? this.attributes[name]
      : null;
  }

  hasAttribute(name) {
    return Object.prototype.hasOwnProperty.call(this.attributes, name);
  }

  removeAttribute(name) {
    delete this.attributes[name];
  }

  addEventListener(type, handler) {
    if (!this.listeners[type]) this.listeners[type] = [];
    this.listeners[type].push(handler);
  }

  dispatchEvent(event) {
    const payload = event || { type: 'click', currentTarget: this, target: this, stopPropagation() {} };
    (this.listeners[payload.type] || []).forEach(handler => handler(payload));
    return true;
  }

  click() {
    return this.dispatchEvent({ type: 'click', currentTarget: this, target: this, stopPropagation() {} });
  }

  focus() {}

  scrollIntoView() {}

  querySelector(selector) {
    return this.querySelectorAll(selector)[0] || null;
  }

  querySelectorAll(selector) {
    const result = [];
    const visit = node => {
      if (!node || node.nodeType !== 1) return;
      if (matches(node, selector)) result.push(node);
      node.children.forEach(visit);
    };
    this.children.forEach(visit);
    return result;
  }
}

function matches(element, selector) {
  const query = String(selector || '').trim();
  if (!query) return false;
  const inputType = query.match(/^input\[type=(.+)\]$/);
  if (inputType) {
    return element.tagName === 'INPUT'
      && element.getAttribute('type') === inputType[1].replace(/["']/g, '');
  }
  if (query.startsWith('[') && query.endsWith(']')) {
    const name = query.slice(1, -1);
    return element.hasAttribute(name) || Object.prototype.hasOwnProperty.call(element.dataset, name.replace(/^data-/, ''));
  }
  return element.tagName === query.toUpperCase();
}

export function textOf(node) {
  if (!node) return '';
  if (node.nodeType === 3) return node.textContent || '';
  const children = Array.from(node.children || []);
  const own = children.length === 0 ? (node.textContent || '') : '';
  return own + children.map(textOf).join('');
}

export function installFakeDom() {
  const documentStub = {
    createElement(tag) {
      return new FakeElement(tag);
    },
    createTextNode(text) {
      return new FakeTextNode(text);
    },
    querySelector() {
      return null;
    },
    body: new FakeElement('body')
  };
  globalThis.document = documentStub;
  return documentStub;
}

export { FakeElement, FakeTextNode };