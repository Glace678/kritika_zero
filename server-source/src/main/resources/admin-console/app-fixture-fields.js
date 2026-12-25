// 【职责】把隔离演练的固定字段建成普通表单控件，不发送或执行管理命令。
// 【上下游】控制台转入已有演练页时接收表单和已读取的样例列表。
// 【不变量】保留原字段、默认值、范围、禁用状态；不读写玩家库。
// 【修改指南】表单构建与提交验证分开，空样例列表继续禁用提交。
import {el} from "./app-views.js";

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

export function bindLaboratoryFields(fields, apply, mode, owner, d) {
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
