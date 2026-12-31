// 【职责】提供零 XSS 注入槽的安全 DOM 原语、合帧调度器与有界增量列表更新器。
// 【上下游】被 warroom.js 与 topology.js 调用以渲染四视口节点；仅依赖标准 DOM API。
// 【线程/不变量】严禁使用任何 HTML 字符串解析接口；增量列表按 id 复用节点且严格限制节点上限。
// 【修改验证入口】运行 node admin-console/warroom/test_warroom.mjs 验证门禁与 250 条推入上限。

export function createEl(tag, className, text, doc = document) {
  const node = doc.createElement(tag);
  if (className) {
    node.className = className;
  }
  if (text !== undefined && text !== null) {
    node.textContent = String(text);
  }
  return node;
}

export function setText(node, value) {
  if (!node) {
    return;
  }
  const next = value === undefined || value === null ? '' : String(value);
  if (node.textContent !== next) {
    node.textContent = next;
  }
}

export function setAttrs(node, attrs) {
  if (!node || !attrs) {
    return;
  }
  for (const [key, val] of Object.entries(attrs)) {
    if (val === undefined || val === null || val === false) {
      node.removeAttribute(key);
    } else {
      node.setAttribute(key, val === true ? '' : String(val));
    }
  }
}

export function on(node, eventName, handler, options) {
  if (!node || typeof node.addEventListener !== 'function') {
    return () => {};
  }
  node.addEventListener(eventName, handler, options);
  return () => node.removeEventListener(eventName, handler, options);
}

export function clearNode(node) {
  if (!node) {
    return;
  }
  while (node.firstChild) {
    node.removeChild(node.firstChild);
  }
}

export function scheduleFrame(fn) {
  if (typeof globalThis.requestAnimationFrame === 'function') {
    return globalThis.requestAnimationFrame(fn);
  }
  return setTimeout(fn, 0);
}

export function cancelFrame(id) {
  if (typeof globalThis.cancelAnimationFrame === 'function') {
    globalThis.cancelAnimationFrame(id);
    return;
  }
  clearTimeout(id);
}

export class RafBatcher {
  constructor(flushFn) {
    this.flushFn = flushFn;
    this.frameId = null;
    this.dirty = false;
  }

  request() {
    if (this.dirty) {
      return;
    }
    this.dirty = true;
    this.frameId = scheduleFrame(() => {
      this.dirty = false;
      this.frameId = null;
      this.flushFn();
    });
  }

  flushNow() {
    if (this.frameId !== null) {
      cancelFrame(this.frameId);
      this.frameId = null;
    }
    this.dirty = false;
    this.flushFn();
  }

  cancel() {
    if (this.frameId !== null) {
      cancelFrame(this.frameId);
      this.frameId = null;
    }
    this.dirty = false;
  }
}

/**
 * 增量差量列表：按 item id 复用既有 DOM 节点，限制环形缓冲上限，不触发整容器重建。
 */
export class IncrementalList {
  constructor(container, options) {
    this.container = container;
    this.maxItems = options.maxItems || 200;
    this.getKey = options.getKey || (item => String(item.id));
    this.createRow = options.createRow;
    this.updateRow = options.updateRow;
    this.nodeMap = new Map();
    this.order = [];
    this.createdCount = 0;
    this.reusedCount = 0;
  }

  sync(items) {
    const bounded = items.slice(0, this.maxItems);
    const keepKeys = new Set();
    const nextOrder = [];

    for (const item of bounded) {
      const key = this.getKey(item);
      if (keepKeys.has(key)) {
        continue;
      }
      keepKeys.add(key);
      nextOrder.push(key);
      this.upsertNode(key, item);
    }

    this.pruneRemoved(keepKeys);
    this.reorderNodes(nextOrder);
    this.order = nextOrder;
  }

  upsertNode(key, item) {
    let node = this.nodeMap.get(key);
    if (!node) {
      node = this.createRow(item);
      this.nodeMap.set(key, node);
      this.createdCount += 1;
    } else {
      this.reusedCount += 1;
    }
    this.updateRow(node, item);
  }

  pruneRemoved(keepKeys) {
    for (const [key, node] of this.nodeMap.entries()) {
      if (keepKeys.has(key)) {
        continue;
      }
      if (node.parentNode === this.container) {
        this.container.removeChild(node);
      }
      this.nodeMap.delete(key);
    }
  }

  reorderNodes(nextOrder) {
    for (let i = 0; i < nextOrder.length; i += 1) {
      const node = this.nodeMap.get(nextOrder[i]);
      const currentAt = this.container.childNodes[i] || null;
      if (currentAt !== node) {
        this.container.insertBefore(node, currentAt);
      }
    }
  }

  size() {
    return this.nodeMap.size;
  }

  clear() {
    for (const node of this.nodeMap.values()) {
      if (node.parentNode === this.container) {
        this.container.removeChild(node);
      }
    }
    this.nodeMap.clear();
    this.order = [];
  }
}
