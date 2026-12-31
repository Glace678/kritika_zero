# 【模块职责】加载与校验 l109_baseline.json 基线豁免清单并执行到期日与理由强制门禁。
# 【上游入口与下游输出】由 l109_java_anticheat_lint 调用；对 Finding 标记豁免并输出 BaselineError。
# 【线程模型与不变量】无全局可变状态；缺失理由或 expires_at < as_of 的条目绝不静默放行。
# 【安全修改指南】保持指纹匹配键为 (rule_id, 规范化相对路径, fingerprint)，不依赖易漂移行号。
"""Baseline exemption loader, reason/expiry validator, and finding suppressor."""

from __future__ import annotations

from datetime import date
import json
from pathlib import Path

from l109_ir import BaselineEntry, BaselineError, Finding


class BaselineConfigError(ValueError):
    """Raised when the baseline file cannot be read or is not valid JSON."""


def parse_iso_date(value: str, label: str) -> date:
    try:
        return date.fromisoformat(value.strip())
    except ValueError as exc:
        raise ValueError(f"{label} 必须为合法 YYYY-MM-DD 日期，收到: {value!r}") from exc


def load_baseline(
    baseline_path: Path,
    as_of: date,
) -> tuple[list[BaselineEntry], list[BaselineError]]:
    if not baseline_path.is_file():
        raise BaselineConfigError(f"基线豁免文件不存在: {baseline_path}")
    try:
        raw = json.loads(baseline_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise BaselineConfigError(f"基线豁免文件 JSON 解析失败: {exc}") from exc
    items = raw.get("entries")
    if not isinstance(items, list):
        raise BaselineConfigError("基线豁免文件缺少 entries 数组")
    valid_entries: list[BaselineEntry] = []
    errors: list[BaselineError] = []
    for idx, item in enumerate(items):
        entry, err = _validate_entry(item, idx, as_of)
        if err is not None:
            errors.append(err)
        elif entry is not None:
            valid_entries.append(entry)
    return valid_entries, errors


def _validate_entry(
    item: object,
    idx: int,
    as_of: date,
) -> tuple[BaselineEntry | None, BaselineError | None]:
    if not isinstance(item, dict):
        return None, BaselineError("BASELINE_INVALID", f"基线条目 #{idx} 不是合法对象", idx)
    rule_id = str(item.get("rule_id", "")).strip()
    path = str(item.get("path", "")).strip().replace("\\", "/")
    fingerprint = str(item.get("fingerprint", "")).strip()
    owner = str(item.get("owner", "")).strip()
    reason = str(item.get("reason", "")).strip()
    expires_raw = str(item.get("expires_at", "")).strip()
    missing = [
        name
        for name, val in (
            ("rule_id", rule_id),
            ("path", path),
            ("fingerprint", fingerprint),
            ("owner", owner),
            ("reason", reason),
            ("expires_at", expires_raw),
        )
        if not val
    ]
    if missing:
        msg = f"基线条目 #{idx} 缺少必填非空字段: {', '.join(missing)}"
        return None, BaselineError("BASELINE_INVALID", msg, idx, rule_id, path, expires_raw)
    try:
        expires_date = parse_iso_date(expires_raw, "expires_at")
    except ValueError as exc:
        return None, BaselineError("BASELINE_INVALID", str(exc), idx, rule_id, path, expires_raw)
    if expires_date < as_of:
        msg = (
            f"基线条目 #{idx} ({rule_id} @ {path}) 已于 {expires_raw} 过期 "
            f"(校验基准日 {as_of.isoformat()})，豁免失效"
        )
        return None, BaselineError("BASELINE_EXPIRED", msg, idx, rule_id, path, expires_raw)
    entry = BaselineEntry(rule_id, path, fingerprint, owner, reason, expires_raw, idx)
    return entry, None


def apply_baseline(
    findings: list[Finding],
    entries: list[BaselineEntry],
) -> None:
    index: dict[tuple[str, str, str], BaselineEntry] = {
        (e.rule_id, e.path, e.fingerprint): e for e in entries
    }
    for finding in findings:
        key = (finding.rule_id, finding.path, finding.fingerprint)
        matched = index.get(key)
        if matched is not None:
            finding.suppressed = True
            finding.suppression_reason = matched.reason
            finding.suppression_owner = matched.owner
            finding.suppression_expires_at = matched.expires_at
