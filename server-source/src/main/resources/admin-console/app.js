// 【职责】协调现有控制台页面、选项卡与用户操作。
// 【上下游】展示与隔离演练字段由独立视图加载；保持原有业务请求和响应。
// 【不变量】每个会话独占图表窗口；异步回执仍按所在页面序号归属。
// 【修改指南】改视图后从普通 Viewer 登录核对，不能放开原有用户权限。
import {$, el, tabs, renderTable, renderEvidence} from "./app-views.js";
import {RecentSamples, updateDashboard} from "./app-dashboard.js";
import {bindLaboratoryFields} from "./app-fixture-fields.js";

const history = new RecentSamples();
let lastRevision, which = 0, epoch = 0, session, source, dataRows = [];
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
  history.reset();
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
function table(rows, inventory = false) {
  renderTable(rows, inventory, which, session?.role, view);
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
      updateDashboard(history, dataRows[0], which === 0);
      await signals(request);
    } else if (key === 'fairplay') {
      $('#note').textContent = '本次读取 ' + dataRows.length + ' 条记录' +
          (session?.mode === 'read-write' ? ' · 可在下方执行停权或查看封禁列表' :
                                            ' · 分级只作复核建议，不自动停权');
      renderEvidence(dataRows, 100, session.mode);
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
    updateDashboard(history, d, which === 0);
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

  renderEvidence(o.rows, 3, session.mode);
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

function isBroadcastOwner(raw) {
  const text = String(raw ?? '').trim();
  return text !== '' && Number(text) === 0;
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
    if (type === 'checkbox') {
      c.value = 'true';
      c.checked = Boolean(val);
      l.className = 'check';
    } else if (val != null) {
      c.value = String(val);
    }
  }
  l.append(c);
  box.append(l);
  return c;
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
    case 'send_mail': {
      const ownerInput = addField('owner', '角色 ID (0=全服)', r0.id || '', 'number');
      ownerInput.required = true;
      ownerInput.min = '0';
      addField('title', '标题', 'GM 发放奖励');
      addField('message', '正文', '自建服管理员发放');
      addField('gold', '金币', 0, 'number');
      addField('item', '物品 ID', '');
      addField('qty', '数量', 1, 'number');
      const confirmBox =
          addField('confirm_broadcast', '确认发送全服广播邮件（owner=0）', false, 'checkbox');
      const syncBroadcastConfirm = () => {
        if (!isBroadcastOwner(ownerInput.value)) {
          confirmBox.checked = false;
        }
      };
      ownerInput.addEventListener('input', syncBroadcastConfirm);
      ownerInput.addEventListener('change', syncBroadcastConfirm);
      return true;
    }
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

function liveChoices(key, isAdmin) {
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
  return specs[key];
}

function prepareGmPayload(form, action) {
  const fd = new FormData(form);
  fd.set('action', action);
  if (action !== 'send_mail') {
    return {fd};
  }
  fd.delete('confirm_broadcast');
  const ownerRaw = String(fd.get('owner') ?? '').trim();
  if (ownerRaw === '') {
    return {error: '请填写目标角色 ID（全服广播请显式输入 0）'};
  }
  if (isBroadcastOwner(ownerRaw)) {
    const confirmBox = form.elements.namedItem('confirm_broadcast');
    if (!confirmBox?.checked) {
      return {error: '发送全服广播邮件（owner=0）前必须勾选“确认发送全服广播邮件（owner=0）”'};
    }
    fd.set('confirm_broadcast', 'true');
  }
  return {fd};
}

function renderLiveGmPanel(key, id) {
  if (session?.mode !== 'read-write' || session.role === 'VIEWER') {
    return;
  }

  const host = $('#lab');
  host.replaceChildren();
  const choices = liveChoices(key, session.role === 'SUPER_ADMIN');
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
    const payload = prepareGmPayload(form, act.value);
    if (payload.error) {
      status.textContent = '执行失败：' + payload.error;
      return;
    }
    btn.disabled = true;
    try {
      const res = await api('gm', payload.fd);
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
