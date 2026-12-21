/**
 * Minimal offline DOM mock for Node tests of assets/render.js.
 * Implements only the standard DOM APIs the renderer is allowed to use:
 * createElement, createTextNode, createDocumentFragment, appendChild,
 * removeChild, replaceChildren, classList, attributes, textContent,
 * addEventListener / click, and a configurable execCommand for copy fallback.
 * Never uses innerHTML or eval.
 */

class MockText {
  constructor(doc, data) {
    this.ownerDocument = doc;
    this.nodeType = 3;
    this.nodeName = '#text';
    this.data = data;
    this.parentNode = null;
  }

  get textContent() {
    return this.data;
  }

  set textContent(value) {
    this.data = String(value);
  }
}

class MockFragment {
  constructor(doc) {
    this.ownerDocument = doc;
    this.nodeType = 11;
    this.nodeName = '#fragment';
    this.childNodes = [];
    this.parentNode = null;
  }

  appendChild(node) {
    if (node.parentNode) {
      node.parentNode.removeChild(node);
    }
    this.childNodes.push(node);
    node.parentNode = this;
    return node;
  }

  removeChild(node) {
    const index = this.childNodes.indexOf(node);
    if (index === -1) {
      throw new Error('Node not found');
    }
    this.childNodes.splice(index, 1);
    node.parentNode = null;
    return node;
  }

  get firstChild() {
    return this.childNodes[0] || null;
  }

  get textContent() {
    return this.childNodes.map((child) => child.textContent).join('');
  }
}

class MockElement {
  constructor(doc, tagName) {
    this.ownerDocument = doc;
    this.nodeType = 1;
    this.tagName = String(tagName).toUpperCase();
    this.nodeName = this.tagName;
    this.childNodes = [];
    this.parentNode = null;
    this.attributes = new Map();
    this._classes = new Set();
    this.style = {};
    this._listeners = new Map();
    this.value = '';
    this.defaultPrevented = false;
    this._selection = null;

    const element = this;
    this.classList = {
      add(name) {
        element._classes.add(String(name));
      },
      remove(name) {
        element._classes.delete(String(name));
      },
      contains(name) {
        return element._classes.has(String(name));
      },
      toggle(name, force) {
        const key = String(name);
        const shouldAdd = force === undefined ? !element._classes.has(key) : Boolean(force);
        if (shouldAdd) {
          element._classes.add(key);
        } else {
          element._classes.delete(key);
        }
        return shouldAdd;
      }
    };
  }

  get className() {
    return Array.from(this._classes).join(' ');
  }

  set className(value) {
    this._classes = new Set(
      String(value)
        .split(/\s+/)
        .filter(Boolean)
    );
  }

  setAttribute(name, value) {
    const key = String(name);
    this.attributes.set(key, String(value));
    if (key === 'class') {
      this.className = value;
    }
  }

  getAttribute(name) {
    const key = String(name);
    return this.attributes.has(key) ? this.attributes.get(key) : null;
  }

  hasAttribute(name) {
    return this.attributes.has(String(name));
  }

  appendChild(node) {
    if (node.nodeType === 11) {
      const children = node.childNodes.slice();
      for (const child of children) {
        this.appendChild(child);
      }
      return node;
    }
    if (node.parentNode) {
      node.parentNode.removeChild(node);
    }
    this.childNodes.push(node);
    node.parentNode = this;
    return node;
  }

  removeChild(node) {
    const index = this.childNodes.indexOf(node);
    if (index === -1) {
      throw new Error('Node not found');
    }
    this.childNodes.splice(index, 1);
    node.parentNode = null;
    return node;
  }

  replaceChildren(...nodes) {
    for (const child of this.childNodes.slice()) {
      child.parentNode = null;
    }
    this.childNodes = [];
    for (const node of nodes) {
      this.appendChild(node);
    }
  }

  remove() {
    if (this.parentNode) {
      this.parentNode.removeChild(this);
    }
  }

  get firstChild() {
    return this.childNodes[0] || null;
  }

  get children() {
    return this.childNodes.filter((child) => child.nodeType === 1);
  }

  get textContent() {
    return this.childNodes.map((child) => child.textContent).join('');
  }

  set textContent(value) {
    for (const child of this.childNodes) {
      child.parentNode = null;
    }
    this.childNodes = [];
    const text = value === null || value === undefined ? '' : String(value);
    if (text.length > 0) {
      this.appendChild(this.ownerDocument.createTextNode(text));
    }
  }

  addEventListener(type, handler) {
    const key = String(type);
    if (!this._listeners.has(key)) {
      this._listeners.set(key, []);
    }
    this._listeners.get(key).push(handler);
  }

  removeEventListener(type, handler) {
    const list = this._listeners.get(String(type));
    if (!list) {
      return;
    }
    const index = list.indexOf(handler);
    if (index !== -1) {
      list.splice(index, 1);
    }
  }

  dispatchEvent(event) {
    const evt =
      event && typeof event === 'object'
        ? event
        : { type: String(event), target: this, defaultPrevented: false };
    if (typeof evt.preventDefault !== 'function') {
      evt.preventDefault = () => {
        evt.defaultPrevented = true;
      };
    }
    if (!evt.target) {
      evt.target = this;
    }
    const list = this._listeners.get(String(evt.type)) || [];
    for (const handler of list.slice()) {
      handler.call(this, evt);
    }
    return !evt.defaultPrevented;
  }

  click() {
    return this.dispatchEvent({
      type: 'click',
      target: this,
      defaultPrevented: false,
      preventDefault() {
        this.defaultPrevented = true;
      }
    });
  }

  focus() {
    this.ownerDocument.activeElement = this;
  }

  select() {
    this._selection = [0, String(this.value).length];
  }

  setSelectionRange(start, end) {
    this._selection = [start, end];
  }
}

export function createDocument() {
  const doc = {
    createdTags: [],
    execCommandCalls: [],
    activeElement: null,
    execCommand() {
      return false;
    }
  };
  doc.createElement = (tag) => {
    const el = new MockElement(doc, tag);
    doc.createdTags.push(el.tagName);
    return el;
  };
  doc.createTextNode = (text) => new MockText(doc, String(text));
  doc.createDocumentFragment = () => new MockFragment(doc);
  doc.body = doc.createElement('body');
  doc.documentElement = doc.createElement('html');
  doc.documentElement.appendChild(doc.body);
  return doc;
}

export function walk(node, visitor) {
  visitor(node);
  if (node && Array.isArray(node.childNodes)) {
    for (const child of node.childNodes) {
      walk(child, visitor);
    }
  }
}

export function findAll(root, predicate) {
  const result = [];
  walk(root, (node) => {
    if (node.nodeType === 1 && predicate(node)) {
      result.push(node);
    }
  });
  return result;
}

export function findByTag(root, tag) {
  const upper = String(tag).toUpperCase();
  return findAll(root, (node) => node.tagName === upper);
}

export function findByClass(root, className) {
  return findAll(root, (node) => node.classList.contains(className));
}

export function allText(node) {
  let text = '';
  walk(node, (current) => {
    if (current.nodeType === 3) {
      text += current.data;
    }
  });
  return text;
}
