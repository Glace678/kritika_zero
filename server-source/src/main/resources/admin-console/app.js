'use strict';
const $ = s => document.querySelector(s), el = (tag, text, css) => {
  const n = document.createElement(tag);
  if (text != null) {
    n.textContent = text;
  }
  if (css) {
    n.className = css;
  }
  return n;
};
const tabs = [
  ['live', '运行总览', 'LIVE', '每 1.5 秒采样。报文速率按服务器实际接收帧数计算，不等同于模拟帧率。'],
  ['players', '在线会话', 'SESSIONS', '仅列出已进入游戏的角色。可查阅其背包快照。'],
  ['characters', '角色档案', 'ROSTER', '按角色名或数字 ID 搜索。每页最多显示 100 项。'],
  ['fairplay', '公平性记录', 'FAIR PLAY', '可查看最近 100 条证据。无记录不代表已启用所有检测。'],
  ['tuning', '参数参考', 'RULES', '策略默认值。不代表已经覆盖线上倍率。'],
  ['world', '活跃场景', 'INSTANCES', '按在线角色列出当前场景和已收到的帧数。'],
  [
    'backups', '备份校验', 'SAVE GUARDIAN',
    '单击“逐块复核”可校验存档的全部分块和拼接摘要，不会重建、覆盖存档或执行数据库体检。'
  ],
  ['audit', '访问审计', 'ACCESS LOG', '持久化或当前周期的操作摘要链。读写模式下支持按回滚令牌一键撤销。'],
  ['patches', '补丁清单', 'DISTRIBUTION', '由启动参数指定的本机清单。SHA-256 用于下载后核对。'],
  ['bans', '封禁列表', 'SUSPENSIONS', '查看生效及历史停权记录。读写模式下支持封禁与一键解封。'],
  ['telemetry', '性能遥测', 'FRAME / JVM', '仅当前 JVM 的堆与已观测的 GC 暂停；未知不从客户端帧率推算。'],
];
const fields = {
  id: '编号',
  account_id: '账号 ID',
  level: '等级',
  gold: '金币',
  name: '角色名',
  exp: '经验',
  class_id: '职业 ID',
  stage: '场景',
  rx: '接收 B',
  tx: '发送 B',
  frames: '帧数',
  key: '参数',
  default: '当前值',
  time: '时间',
  actor: '操作员',
  role: '角色权限',
  event: '事件',
  target: '目标',
  rollback_token: '回滚令牌',
  digest: '摘要',
  previous: '前序',
  slot_index: '槽位',
  item_id: '物品',
  stack_count: '数量',
  equipped: '穿戴',
  enhance_level: '强化',
  sha256: '复原数据 SHA-256',
  blocks: '分块数',
  payloadVerified: '逐块校验',
  manifest: '清单',
  indexVerified: '索引校验',
  size: '字节',
  bytes: '字节',
  target_type: '类型',
  target_value: '目标标识',
  reason: '原因',
  active: '生效',
  created_at: '创建时间',
  expires_at: '到期时间',
  unbanned_by: '解封人'
};
const stats = [
  ['online', '在线角色', '人'], ['framesPerSec', '报文速率', '帧/s'], ['heapMiB', 'JVM 堆', 'MiB'],
  ['rssMiB', '常驻内存', 'MiB'], ['rxPerSec', '入站', 'B/s'], ['txPerSec', '出站', 'B/s'],
  ['queue', '写入队列', '项'], ['errors', '写入错误', '次']
];
let lastRevision, which = 0, epoch = 0, session, source, samples = [], dataRows = [], tail = 0;
function state(v, ok = false) {
  $('#state').textContent = v;
  $('#state').className = ok ? 'ok' : '';
}
function exit() {
  source?.close();
  session = null;
  state('未连接');
  $('#identity').textContent = '';
  $('#login').hidden = false;
  $('#leave').hidden = $('#app').hidden = true;
  dataRows = [];
  samples = [];
  epoch++;
  for (const k of ['#cards', '#grid', '#charts', '#signals', '#lab']) {
    $(k).replaceChildren();
  }
}
async function api(url, params) {
  const init = {cache: 'no-store', credentials: 'same-origin'};
  if (params) {
    init.method = 'POST';
    init.body = new URLSearchParams(params);
    if (session) {
      init.headers = {'X-P9-CSRF': session.csrf};
    }
  }
  const r = await fetch('/api/' + url, init);
  if (!r.ok) {
    if (r.status === 401 && session) {
      exit();
    }

    throw new Error(
        ({403: '当前身份无权读取这项信息',
          401: '凭据无效或会话过期',
          429: '请求过于频繁，请稍后重试'})[r.status] ||
        '服务暂不可用');
  }
  return r.json();
}
function chart(key, label, color) {
  const wrap = el('div', null, 'card'), c = el('canvas'), g = c.getContext('2d');
  c.setAttribute('aria-label', label);
  c.setAttribute('role', 'img');
  c.width = 800;
  c.height = 230;
  wrap.append(el('label', label), c);
  $('#charts').append(wrap);
  const values = samples.map(x => Math.max(0, x[key])), max = Math.max(...values, 1) * 1.1;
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
  values.forEach((v, i) => g.lineTo(3 + 793 * i / Math.max(1, values.length - 1), 220 - 210 * v / max));
  g.stroke();
  if (values.length) {
    g.fillStyle = color;
    g.beginPath();
    g.arc(values.length === 1 ? 4 : 795, 220 - 210 * values.at(-1) / max, 6, 0, Math.PI * 2);
    g.fill();
  }
}
function hud(info) {
  const t = Date.now();
  if (t - tail > 800) {
    samples.push(info);
    tail = t;
    if (samples.length > 40) {
      samples.shift();
    }
  }
  if (which !== 0) {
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
  chart('online', '在线角色 · 最近 60 秒', '#acf6a5');
  chart('heapMiB', '堆内存 · 最近 60 秒', '#8abff7');
  $('#note').textContent =
      '连续运行 ' + Math.floor(info.uptime / 60) + ' 分钟　·　' + info.connections + ' 条连接';
  $('#updated').textContent = new Date(t).toLocaleTimeString();
}
function table(rows, inventory = false) {
  const grid = $('#grid');
  grid.replaceChildren();
  $('#note').textContent = rows.length ? '显示 ' + rows.length + ' 条记录' : '暂无匹配的记录';
  if (!rows.length) {
    return;
  }

  const keys = Object.keys(rows[0]), t = el('table'), tr = el('tr');
  const audit = which === 6 && session?.role === 'SUPER_ADMIN' && keys.includes('manifest');
  const action = audit || ([1, 2].includes(which) && !inventory);
  if (action) {
    tr.append(el('th', '查看'));
  }
  for (const k of keys) {
    tr.append(el('th', fields[k] || k));
  }

  t.append(tr);
  for (const row of rows) {
    const r = el('tr');
    if (action) {
      const td = el('td'), b = el('button', audit ? '逐块复核' : '背包');
      b.onclick = audit ? () => view('inspect', '&manifest=' + encodeURIComponent(row.manifest)) :
                          () => view('inventory', '&id=' + encodeURIComponent(row.id));
      td.append(b);
      r.append(td);
    }
    for (const k of keys) {
      r.append(el('td', k === 'time' ? new Date(row[k] * 1000).toLocaleString() : String(row[k] ?? '—')));
    }

    t.append(r);
  }
  grid.append(t);
}
async function view(key = tabs[which][0], args = '') {
  const request = ++epoch;
  $('#lab').replaceChildren();
  $('#signals').replaceChildren();
  $('#note').textContent = '读取中…';
  $('#grid').replaceChildren();
  try {
    const d = await api('view?view=' + key + args);
    if (request !== epoch) {
      return;
    }
    dataRows = d.rows;
    if (key === 'live') {
      hud(dataRows[0]);
      await signals(request);
    } else if (key === 'fairplay') {
      $('#note').textContent = '本次读取 ' + dataRows.length + ' 条记录' +
          (session?.mode === 'read-write' ? ' · 可在下方执行停权或查看封禁列表' :
                                            ' · 分级只作复核建议，不自动停权');
      evidence(dataRows, 100);
      renderLiveGmPanel(key, request);
    } else {
      table(dataRows, key === 'inventory');
      await laboratory(key, request);
      renderLiveGmPanel(key, request);
    }
    if (request !== epoch) {
      return;
    }

    $('#updated').textContent = '更新于 ' + new Date(d.at * 1000).toLocaleTimeString();
  } catch (ex) {
    if (request === epoch) {
      $('#note').textContent = ex.message;
    }
  }
}
function select(i) {
  which = i;
  const tab = tabs[i];
  $('#title').textContent = tab[1];
  $('#section').textContent = (i < 9 ? '0' : '') + (i + 1) + '　/　' + tab[2];
  $('#tip').textContent = tab[3];
  $('#filter').hidden = i !== 2;
  $('#filter input').value = '';
  for (const key of ['#cards', '#charts', '#grid', '#signals', '#lab']) {
    $(key).replaceChildren();
  }

  document.querySelectorAll('nav button')
      .forEach((n, j) => n.setAttribute('aria-current', j === i ? 'page' : 'false'));
  view();
}
function enter(info) {
  lastRevision = undefined;
  session = info;
  $('#login').hidden = true;
  $('#app').hidden = $('#leave').hidden = false;
  $('#identity').textContent = info.user + ' · ' + info.role;
  if (info.mode === 'isolated-fixture') {
    $('#mode').textContent = '仅限演练 · 临时样例库';
  } else {
    if (info.mode === 'read-write') {
      $('#mode').textContent = '自建服 · GM 读写模式';
    } else {
      $('#mode').textContent = '本机连接 · 只读';
    }
  }

  state('正在连接');
  for (const [i, b] of Array.from(document.querySelectorAll('nav button')).entries()) {
    b.hidden = info.role === 'VIEWER' && ![0, 4, 5, 8].includes(i);
  }

  select(0);
  source?.close();
  source = new EventSource('/api/events');
  source.onmessage = e => {
    state('实时连接', true);
    const d = JSON.parse(e.data);
    hud(d);
    if (d.signalRevision !== lastRevision) {
      const initialized = lastRevision !== undefined;
      lastRevision = d.signalRevision;
      if (initialized && which === 0) {
        signals(epoch).catch(() => state('记录刷新失败'));
      }

      if (initialized && which === 3) {
        view();
      }
    }
  };
  source.onerror = () => {
    state('尝试重连');
    if (Date.now() >= info.expires * 1000) {
      exit();
    }
  };
}
for (const [i, t] of tabs.entries()) {
  const b = el('button');
  b.append(el('small', (i < 9 ? '0' : '') + (i + 1)), el('span', t[1]));
  b.onclick = () => select(i);
  $('nav').append(b);
}
$('#login').onsubmit = async e => {
  e.preventDefault();
  $('#reason').textContent = '';
  $('#login button').disabled = true;
  try {
    enter(await api('login', new FormData(e.target)));
  } catch (ex) {
    $('#reason').textContent = ex.message;
  } finally {
    $('#login button').disabled = false;
    $('#login [name=password]').value = '';
  }
};
$('#filter').onsubmit = e => {
  e.preventDefault();
  view('characters', '&q=' + encodeURIComponent($('#filter input').value));
};
$('#refresh').onclick = () => view();
$('#leave').onclick = async () => {
  try {
    await api('logout', {});
  } finally {
    exit();
  }
};
api('session').then(enter).catch(() => exit());
if ('serviceWorker' in navigator) {
  navigator.serviceWorker.register('/sw.js').catch(
      () => {
      });
}


async function signals(id) {
  if (session?.role === 'VIEWER') {
    return;
  }

  const o = await api('view?view=fairplay');
  if (id !== epoch) {
    return;
  }

  evidence(o.rows, 3);
}
function evidence(rows, limit) {
  const wrap = $('#signals');
  wrap.replaceChildren(
      el('div', session.mode === 'isolated-fixture' ? '公平性 · 演练证据' : '公平性 · 最近记录', 'caps'));
  if (!rows.length) {
    wrap.append(el('p', '未收到异常记录。'));
    return;
  }
  const summary = r =>
      r.observed != null ? '实测 ' + r.observed + ' / 上限 ' + r.allowance : String(r.detail);
  for (const row of rows.slice(0, limit)) {
    const card = el('button', null, 'signal');
    const body = el('section', null, 'case');
    card.setAttribute('aria-expanded', 'false');
    body.hidden = true;
    const severity = ['QUARANTINE', 'AUTO_SUSPEND'].includes(row.verdict);
    if (severity) {
      card.classList.add('priority');
    }

    for (const v
             of ['ID ' + row.owner, row.category, summary(row), '积分 ' + Number(row.score).toFixed(1),
                 row.verdict, '展开']) {
      card.append(el('span', String(v)));
    }

    card.onclick = () => {
      body.hidden = !body.hidden;
      card.setAttribute('aria-expanded', String(!body.hidden));
      card.lastChild.textContent = body.hidden ? '展开' : '收起';
      if (body.childNodes.length || body.hidden) {
        return;
      }

      body.append(el('b', '角色 ' + row.owner + ' · 最近事件时间线'));
      const same = rows.filter(x => x.owner === row.owner);
      const list = el('ol');
      for (const item of same.slice().reverse()) {
        const delta = Number(item.at) - Number(row.at);
        let mark;
        if (delta === 0) {
          mark = '当前记录';
        } else {
          mark = (delta > 0 ? '+' : '') + delta + ' ms';
        }

        list.append(el('li', [mark, item.category, summary(item), item.verdict].join('　')));
      }
      body.append(list);
      for (const [label, value] of [['本条摘要', row.digest], ['前序摘要', row.previous]]) {
        if (value) {
          body.append(el('small', label + '  /  SHA-256'), el('code', value));
        }
      }
      body.append(el('small', '仅显示本次读取的窗口。分级是复核建议，不等于实际停权。'));
    };
    wrap.append(card, body);
  }
}
async function laboratory(key, id) {
  if (session?.mode !== 'isolated-fixture' || session.role !== 'SUPER_ADMIN' ||
      !['characters', 'backups', 'audit'].includes(key)) {
    return;
  }

  const d = await api('lab');
  if (epoch !== id) {
    return;
  }

  const host = $('#lab');
  host.replaceChildren();
  if (key === 'audit') {
    table(d.audit);
    host.append(el('small', '演练账本 · SHA-256 ' + d.chain));
    return;
  }
  if (key === 'characters') {
    table(d.players, true);
  }

  renderLaboratoryForm(key, id, d, host);
}

function appendLaboratoryField(fields, apply, name, text, values, lo, hi) {
  const label = el('label', text);
  const control = Array.isArray(values) ? el('select') : el('input');
  control.required = true;
  control.name = name;
  if (Array.isArray(values)) {
    for (const [n, v] of values) {
      control.add(new Option(n, v));
    }

    if (!values.length) {
      apply.disabled = true;
    }

  } else {
    control.type = 'number';
    control.min = lo;
    control.max = hi;
    control.value = values;
  }
  label.append(control);
  fields.append(label);
}

function bindLaboratoryFields(fields, apply, mode, owner, d) {
  const input = (...params) => appendLaboratoryField(fields, apply, ...params);
  fields.replaceChildren();
  apply.disabled = false;
  const p = d.players[owner.selectedIndex];
  switch (mode.value) {
    case 'edit':
      input('level', '等级', p.level, 1, 75);
      input('gold', '金币', p.gold, 0, 1000000000);
      input('points', '点券', p.cash_point, 0, 1000000);
      input('vip', 'VIP', p.vip_step, 1, 10);
      input('fatigue', '疲劳', p.fatigue, 0, 999);
      break;
    case 'mail':
      input('item', '样例道具', [['药水', 'Potion'], ['绑定强化石', 'Event_Bind_EnhanceStone']]);
      input('qty', '件数', 1, 1, 99);
      break;
    case 'recall':
      input(
          'mail', '未领邮件',
          d.mail.filter(m => m.owner === p.id && !m.claimed && !m.deleted)
              .map(m => ['#' + m.id + ' ' + m.item + ' × ' + m.quantity, m.id]));
      break;
    case 'mute':
      input('seconds', '禁言秒数，0 解禁', 90, 0, 3600);
      break;
    case 'restore':
      input('point', 'SHA-256', d.points.map(h => [h.slice(0, 20), h]));
      break;
    case 'save':
      fields.append(el('small', '仅保存角色数值、禁言及邮件。审计链独立保留。'));
      break;
  }
}

function renderLaboratoryForm(key, id, d, host) {
  const state =
      el('p',
         '隔离演练 · 仅操作临时样例库 | 版本 ' + d.revision + ' | 未撤回邮件 ' +
             d.mail.filter(v => !v.deleted).length);
  const form = el('form'), mode = el('select'), fields = el('div'),
        apply = el('button', '确认演练', 'primary');
  const choices = key === 'backups' ?
      [['save', '创建逻辑快照'], ['restore', '恢复逻辑快照']] :
      [['edit', '修改样例角色'], ['mail', '发放邮件'], ['recall', '撤回邮件'], ['mute', '禁言 / 解除']];
  for (const [v, t] of choices) {
    mode.add(new Option(t, v));
  }

  mode.setAttribute('aria-label', '演练操作');
  const owner = el('select');
  for (const v of d.players) {
    owner.add(new Option(v.name, v.id));
  }

  owner.setAttribute('aria-label', '演练对象');
  owner.name = 'owner';
  owner.hidden = key === 'backups';
  const bind = () => bindLaboratoryFields(fields, apply, mode, owner, d);
  form.append(mode, owner, fields, apply);
  host.append(state, form);
  mode.onchange = owner.onchange = bind;
  bind();
  form.onsubmit = async e => {
    e.preventDefault();
    if (apply.disabled || id !== epoch) {
      return;
    }
    apply.disabled = true;
    try {
      const args = new FormData(form);
      args.set('action', mode.value);
      args.set('revision', d.revision);
      await api('lab', args);
      if (id === epoch) {
        await view();
      }

    } catch (error) {
      state.textContent = '操作未确认，刷新后核对版本和审计记录。';
    }
  };
}

function appendLiveGmField(box, name, label, val, type = 'text', opts = null) {
  const l = el('label', label);
  const c = opts ? el('select') : el('input');
  c.name = name;
  if (opts) {
    for (const [k, v] of opts) {
      c.add(new Option(v, k));
    }
  } else {
    c.type = type;
    if (val != null) {
      c.value = String(val);
    }
  }
  l.append(c);
  box.append(l);
}

function bindLiveGmCharacterFields(action, r0, addField) {
  switch (action) {
    case 'edit_character':
      addField('id', '角色 ID', r0.id || 1, 'number');
      addField('level', '等级', r0.level || '', 'number');
      addField('gold', '金币', r0.gold || '', 'number');
      addField('cash_point', '点券', '', 'number');
      addField('vip_step', 'VIP', '', 'number');
      return true;
    case 'send_mail':
      addField('owner', '角色 ID (0=全服)', r0.id || 0, 'number');
      addField('title', '标题', 'GM 发放奖励');
      addField('message', '正文', '自建服管理员发放');
      addField('gold', '金币', 0, 'number');
      addField('item', '物品 ID', '');
      addField('qty', '数量', 1, 'number');
      return true;
    case 'recall_mail':
      addField('mail_id', '邮件 ID', '', 'number');
      return true;
    case 'kick':
      addField(
          'target_type', '类型', null, 'text',
          [['CHARACTER', '角色 ID'], ['ACCOUNT', '账号名'], ['IP', 'IP 地址']]);
      addField('target_value', '目标标识', r0.id || '');
      return true;
    case 'mute':
      addField('id', '角色 ID', r0.id || 1, 'number');
      addField('seconds', '秒数 (0=解禁)', 300, 'number');
      return true;
    default:
      return false;
  }
}

function bindLiveGmOtherFields(action, r0, addField, box) {
  switch (action) {
    case 'ban':
      addField(
          'target_type', '类型', null, 'text',
          [['ACCOUNT', '账号名'], ['CHARACTER', '角色 ID'], ['IP', 'IP 地址']]);
      addField('target_value', '目标标识', r0.owner || r0.id || '');
      addField('duration', '时长秒 (0=永久)', 3600, 'number');
      addField('reason', '原因', '公平性校验/GM 处置');
      break;
    case 'unban':
      addField('ban_id', '封禁编号 ID', r0.id || '', 'number');
      break;
    case 'rates':
      addField('key', '参数名', null, 'text', [
        ['experience', '经验倍率'], ['gold', '金币倍率'], ['drop', '掉落倍率'], ['enhance', '强化倍率'],
        ['raid', '团本系数'], ['water', '水域开关(0/1)'], ['fishing', '垂钓开关(0/1)'],
        ['fatigue', '无限疲劳(0/1)'], ['enforce', '公平性自动处置(0/1)'], ['observe', '观察阈值'],
        ['correct', '校正阈值'], ['quarantine', '隔离阈值'], ['suspend', '停权阈值']
      ]);
      addField('value', '新数值', r0.default || 1, 'text');
      break;
    case 'broadcast':
      addField('message', '全服公告内容', '服务器运行正常，祝游戏愉快！');
      break;
    case 'backup':
      box.append(el('small', '点击将通过 SaveGuardian 在线创建去重 WAL 校验快照。'));
      break;
    case 'rollback':
      addField('token', '回滚令牌 (rb_...)', '');
      break;
  }
}

function renderLiveGmPanel(key, id) {
  if (session?.mode !== 'read-write' || session.role === 'VIEWER') {
    return;
  }

  const host = $('#lab');
  host.replaceChildren();
  const isAdmin = session.role === 'SUPER_ADMIN';
  const specs = {
    players: [['kick', '踢出在线会话'], ['mute', '禁言 / 解禁'], ['ban', '封禁账号/角色/IP']],
    characters: [
      ['edit_character', '编辑角色属性'], ['send_mail', 'GM 发放邮件/道具'],
      ['recall_mail', '撤回未领邮件'], ['mute', '禁言 / 解禁'], ['ban', '封禁']
    ],
    fairplay: [['ban', '封禁异常目标'], ['unban', '解封停权记录']],
    bans: [['ban', '新增封禁'], ['unban', '按编号一键解封']],
    tuning: [['rates', '热更新倍率 / 阈值']],
    world: [['broadcast', '全服系统公告']],
    backups: isAdmin ? [['backup', '立即执行在线 WAL 备份']] : [],
    audit: isAdmin ? [['rollback', '按令牌一键回滚']] : []
  };
  const choices = specs[key];
  if (!choices || !choices.length) {
    return;
  }

  const status = el('p', 'GM 实时管理（所有变更记录至不可篡改 SHA-256 审计链）');
  const form = el('form'), act = el('select'), box = el('div'),
        btn = el('button', '执行 GM 操作', 'primary');
  for (const [v, t] of choices) {
    act.add(new Option(t, v));
  }

  function rebuild() {
    box.replaceChildren();
    const r0 = dataRows[0] || {};
    const addField = (...params) => appendLiveGmField(box, ...params);
    const action = act.value;
    if (!bindLiveGmCharacterFields(action, r0, addField)) {
      bindLiveGmOtherFields(action, r0, addField, box);
    }
  }
  form.append(act, box, btn);
  host.append(status, form);
  act.onchange = rebuild;
  rebuild();
  form.onsubmit = async e => {
    e.preventDefault();
    if (id !== epoch) {
      return;
    }
    btn.disabled = true;
    try {
      const fd = new FormData(form);
      fd.set('action', act.value);
      const res = await api('gm', fd);
      status.textContent = '执行成功：' + JSON.stringify(res);
      if (id === epoch) {
        setTimeout(() => view(), 300);
      }

    } catch (err) {
      status.textContent = '执行失败：' + err.message;
    } finally {
      btn.disabled = false;
    }
  };
}
