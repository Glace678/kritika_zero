// 【职责】显示来自本机服务的统计卡片和真实最近一分钟曲线。
// 【上下游】既有快照与实时事件交入本单元；采样用单调时钟，时钟标签用本地墙钟。
// 【不变量】只保留曲线需要的两个数字；不把断线前的点移进当前时间窗。
// 【修改指南】检查满一分钟、断线后首点和离开后立即重连。
import {$, el} from "./app-views.js";

const WINDOW_MS = 60000;
const stats = [
  ['online', '在线角色', '人'], ['framesPerSec', '报文速率', '帧/s'], ['heapMiB', 'JVM 堆', 'MiB'],
  ['rssMiB', '常驻内存', 'MiB'], ['rxPerSec', '入站', 'B/s'], ['txPerSec', '出站', 'B/s'],
  ['queue', '写入队列', '项'], ['errors', '写入错误', '次']
];

export class RecentSamples {
  constructor() {
    this.reset();
  }

  reset() {
    this.rows = [];
    this.last = -Infinity;
  }

  observe(now, info) {
    const cutoff = now - WINDOW_MS;
    let expired = 0;
    while (expired < this.rows.length && this.rows[expired].at < cutoff) {
      expired++;
    }
    if (expired) {
      this.rows.splice(0, expired);
    }
    if (now - this.last > 800) {
      this.rows.push({at: now, online: info.online, heapMiB: info.heapMiB});
      this.last = now;
    }
    return this.rows;
  }
}

function chart(samples, now, key, label, color) {
  const wrap = el('div', null, 'card'), c = el('canvas'), g = c.getContext('2d');
  c.setAttribute('aria-label', label + ' · ' + samples.length + ' 个观测点');
  c.setAttribute('role', 'img');
  c.width = 800;
  c.height = 230;
  wrap.append(el('label', label), c);
  $('#charts').append(wrap);
  const points = samples.map(sample => [3 + 793 * (1 - (now - sample.at) / WINDOW_MS),
                                        Math.max(0, sample[key])]);
  const max = Math.max(1, ...points.map(point => point[1])) * 1.1;
  for (let y = 25; y <= 225; y += 50) {
    g.strokeStyle = '#2b393c';
    g.beginPath();
    g.moveTo(0, y);
    g.lineTo(800, y);
    g.stroke();
  }
  g.strokeStyle = color;
  g.lineWidth = 5;
  g.lineJoin = 'round';
  g.beginPath();
  points.forEach(([x, v]) => g.lineTo(x, 220 - 210 * v / max));
  g.stroke();
  if (points.length) {
    g.fillStyle = color;
    g.beginPath();
    const [x, value] = points.at(-1);
    g.arc(x, 220 - 210 * value / max, 6, 0, Math.PI * 2);
    g.fill();
  }
}
export function updateDashboard(history, info, visible) {
  const now = performance.now();
  const samples = history.observe(now, info);
  if (!visible) {
    return;
  }
  $('#cards').replaceChildren();
  $('#charts').replaceChildren();
  for (const [key, name, unit] of stats) {
    const card = el('div', null, 'card'),
          value = el('div', info[key] < 0 ? '—' : Number(info[key]).toLocaleString(), 'value');
    value.append(el('small', unit));
    card.append(el('label', name), value);
    $('#cards').append(card);
  }
  chart(samples, now, 'online', '在线角色 · 最近 60 秒', '#acf6a5');
  chart(samples, now, 'heapMiB', '堆内存 · 最近 60 秒', '#8abff7');
  $('#note').textContent =
      '连续运行 ' + Math.floor(info.uptime / 60) + ' 分钟　·　' + info.connections + ' 条连接';
  $('#updated').textContent = new Date().toLocaleTimeString();
}
