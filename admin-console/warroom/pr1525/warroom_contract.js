// 【职责】实现作战大屏只读 DTO 契约归一化层，统一适配 FairPlayBanStore、SessionObservations 与历史离线取证包。
// 【上下游】被 l121_live_adapter.js 与 warroom_mock.js 调用；输出标准化展示字段供 warroom.js 与 warroom_render.js 渲染。
// 【不变量】纯内存无副作用转换，不修改原始字段且不发起网络请求；所有输出均为纯文本，严禁拼接 HTML。
// 【验证入口】执行 node --test admin-console/warroom/pr1525/test_warroom.mjs 验证实盘与离线双形态归一化用例。

function nonEmptyText(value) {
  if (value === undefined || value === null) {
    return '';
  }
  return String(value).trim();
}

function formatMetric(value) {
  const num = Number(value);
  if (!Number.isFinite(num)) {
    return nonEmptyText(value) || '—';
  }
  if (Number.isInteger(num)) {
    return String(num);
  }
  return String(Number(num.toFixed(2)));
}

function formatBanTarget(row) {
  const targetType = nonEmptyText(row.target_type);
  const targetValue = nonEmptyText(row.target_value);
  if (targetType && targetValue) {
    return targetType + ':' + targetValue;
  }
  if (targetValue) {
    return targetValue;
  }
  const legacyOwner = nonEmptyText(row.owner);
  return legacyOwner || '—';
}

function formatBanActive(active) {
  if (active === 1 || active === true || active === '1' || active === 'true') {
    return '生效中';
  }
  if (active === 0 || active === false || active === '0' || active === 'false') {
    return '已解除';
  }
  return '—';
}

function parseDetailTriplet(rawDetail) {
  const trimmed = nonEmptyText(rawDetail);
  if (!trimmed) {
    return '';
  }
  if (!trimmed.startsWith('[') || !trimmed.endsWith(']')) {
    return trimmed;
  }
  let parsed;
  try {
    parsed = JSON.parse(trimmed);
  } catch (_err) {
    return trimmed;
  }
  if (!Array.isArray(parsed) || parsed.length < 2) {
    return trimmed;
  }
  const obs = Number(parsed[0]);
  const allow = Number(parsed[1]);
  if (!Number.isFinite(obs) || !Number.isFinite(allow)) {
    return trimmed;
  }
  let summary = '观测 ' + formatMetric(obs) + ' / 阈值 ' + formatMetric(allow);
  if (parsed.length >= 3 && typeof parsed[2] === 'boolean') {
    summary += parsed[2] ? '（硬阈值）' : '（软阈值）';
  }
  return summary;
}

function formatFairPlayDetail(row) {
  const hasObserved = row.observed !== undefined && row.observed !== null;
  const hasAllowance = row.allowance !== undefined && row.allowance !== null;
  if (hasObserved && hasAllowance) {
    return '观测 ' + formatMetric(row.observed) + ' / 阈值 ' + formatMetric(row.allowance);
  }
  if (hasObserved) {
    return '观测 ' + formatMetric(row.observed);
  }
  if (hasAllowance) {
    return '阈值 ' + formatMetric(row.allowance);
  }
  const parsedDetail = parseDetailTriplet(row.detail);
  return parsedDetail || '—';
}

export function normalizeBanRow(row) {
  if (!row || typeof row !== 'object') {
    return { targetDisplay: '—', activeDisplay: '—' };
  }
  return {
    ...row,
    targetDisplay: formatBanTarget(row),
    activeDisplay: formatBanActive(row.active),
  };
}

export function normalizeBansRows(rows) {
  if (!Array.isArray(rows)) {
    return [];
  }
  return rows.map((row) => normalizeBanRow(row));
}

export function normalizeFairPlayRow(row) {
  if (!row || typeof row !== 'object') {
    return { detailDisplay: '—' };
  }
  return {
    ...row,
    detailDisplay: formatFairPlayDetail(row),
  };
}

export function normalizeFairPlayRows(rows) {
  if (!Array.isArray(rows)) {
    return [];
  }
  return rows.map((row) => normalizeFairPlayRow(row));
}

export function normalizeViewRows(viewKey, rows) {
  if (!Array.isArray(rows)) {
    return [];
  }
  if (viewKey === 'bans') {
    return normalizeBansRows(rows);
  }
  if (viewKey === 'fairplay') {
    return normalizeFairPlayRows(rows);
  }
  return rows;
}
