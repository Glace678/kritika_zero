// 【职责】常规运维视图的文案、表格和只读事件列表。
// 【上下游】接收已获取的行、显示模式与用户选择的只读查看回调；不发起请求。
// 【不变量】无持久状态；数值和名字只写入 DOM 文本，不生成 HTML。
// 【修改指南】新增表格列不应改变登录、授权或服务器命令。
export const $ = s => document.querySelector(s), el = (tag, text, css) => {
  const n = document.createElement(tag);
  if (text != null) {
    n.textContent = text;
  }
  if (css) {
    n.className = css;
  }
  return n;
};
export const tabs = [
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
export function renderTable(rows, inventory, which, role, openView) {
  const grid = $('#grid');
  grid.replaceChildren();
  $('#note').textContent = rows.length ? '显示 ' + rows.length + ' 条记录' : '暂无匹配的记录';
  if (!rows.length) {
    return;
  }

  const keys = Object.keys(rows[0]), t = el('table'), tr = el('tr');
  const audit = which === 6 && role === 'SUPER_ADMIN' && keys.includes('manifest');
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
      b.onclick = audit ? () => openView('inspect', '&manifest=' + encodeURIComponent(row.manifest)) :
                          () => openView('inventory', '&id=' + encodeURIComponent(row.id));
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
export function renderEvidence(rows, limit, mode) {
  const wrap = $('#signals');
  wrap.replaceChildren(
      el('div', mode === 'isolated-fixture' ? '公平性 · 演练证据' : '公平性 · 最近记录', 'caps'));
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
