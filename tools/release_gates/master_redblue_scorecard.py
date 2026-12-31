#!/usr/bin/env python3
# 【模块职责】汇总双仓发布门禁证据，产出字节级确定性双格式战报、全局 SHA-256 冻结凭证与基线防回退差分。
# 【上游入口与下游输出】读取 --evidence-dir 与可选 --baseline-scorecard，输出 scorecard.json 与 SCORECARD.md，阻断时退出码非零。
# 【线程模型与不变量】纯单线程确定性计算，严禁调用运行期墙钟或泄露临时绝对路径；不提供任何绕过防回退检查的参数。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 -m unittest discover -s tools/release_gates -p "test_l200_*.py" -v 验收。
"""L200 字节级确定性双格式战报器、全局 SHA-256 冻结凭证与基线防回退差分。"""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import hmac
import json
import math
from pathlib import Path
import sys
from typing import Any

SCHEMA_VERSION = "l200.master_redblue_scorecard.v1"
VERDICT_GO = "GO"
VERDICT_BLOCKED = "NO-GO (BLOCKED)"

PILLARS: tuple[dict[str, Any], ...] = (
    {"id": "correctness", "label": "功能与数值正确性", "weight": 0.30, "redline": 95.0},
    {"id": "security", "label": "安全与反作弊防线", "weight": 0.30, "redline": 95.0},
    {"id": "performance", "label": "性能与帧率稳定性", "weight": 0.20, "redline": 90.0},
    {"id": "operability", "label": "运维灾备与工程可复验性", "weight": 0.20, "redline": 90.0},
)
PILLAR_BY_ID: dict[str, dict[str, Any]] = {item["id"]: item for item in PILLARS}
PILLAR_ORDER: dict[str, int] = {item["id"]: idx for idx, item in enumerate(PILLARS)}
STATUS_ALIASES: dict[str, str] = {
    "pass": "pass", "passed": "pass", "fail": "fail", "failed": "fail",
    "partial": "partial", "blocked": "blocked", "not_run": "not_run",
}


def canonical_json_text(payload: dict[str, Any]) -> str:
    """将字典序列化为键排序、固定缩进、LF 换行的规范化 JSON 文本。"""
    return json.dumps(payload, sort_keys=True, indent=2, ensure_ascii=False) + "\n"


def compute_global_sha256(payload: dict[str, Any]) -> str:
    """对不含 global_sha256 字段的规范化 JSON 负载计算 SHA-256 十六进制摘要。"""
    body = {k: v for k, v in payload.items() if k != "global_sha256"}
    return hashlib.sha256(canonical_json_text(body).encode("utf-8")).hexdigest()


def verify_scorecard_integrity(payload: dict[str, Any]) -> bool:
    """独立复算并常量时间比对 scorecard.json 中的 global_sha256 冻结指纹。"""
    recorded = payload.get("global_sha256")
    if not isinstance(recorded, str) or len(recorded) != 64:
        return False
    return hmac.compare_digest(recorded, compute_global_sha256(payload))


def parse_utc_timestamp(raw: Any, context: str) -> datetime:
    """解析带时区的 ISO-8601 UTC 时间戳，拒绝缺省墙钟或无时区时间。"""
    if not isinstance(raw, str) or not raw.strip():
        raise ValueError(f"{context}: missing timestamp_utc")
    text = raw.strip()
    if text.endswith("Z"):
        text = text[:-1] + "+00:00"
    parsed = datetime.fromisoformat(text)
    if parsed.tzinfo is None:
        raise ValueError(f"{context}: timestamp_utc must include timezone")
    return parsed.astimezone(timezone.utc)


def format_utc(value: datetime) -> str:
    """将 UTC 时间格式化为确定性 ISO-8601 字符串。"""
    return value.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _finding(gate_id: str, kind: str, pillar: str, reason: str, repo: str = "dual-repo") -> dict[str, Any]:
    return {"gate_id": gate_id, "kind": kind, "pillar": pillar, "reason": reason, "repo": repo}


def _gate_sort_key(item: dict[str, Any]) -> tuple[int, str, str]:
    pillar = str(item.get("pillar", ""))
    return (PILLAR_ORDER.get(pillar, 99), pillar, str(item.get("gate_id", "")))


def _finding_sort_key(item: dict[str, Any]) -> tuple[int, str, str, str]:
    pillar = str(item.get("pillar", ""))
    return (PILLAR_ORDER.get(pillar, 99), pillar, str(item.get("gate_id", "")), str(item.get("kind", "")))


def _normalize_gate(
    raw: dict[str, Any], source_rel: str, default_ts: str | None, default_repo: str | None,
) -> tuple[dict[str, Any] | None, dict[str, Any] | None, datetime | None]:
    gate_id = str(raw.get("gate_id", "")).strip()
    pillar = str(raw.get("pillar", "")).strip()
    repo = str(raw.get("repo") or default_repo or "dual-repo").strip()
    status = STATUS_ALIASES.get(str(raw.get("status", "")).strip().lower())
    if not gate_id or pillar not in PILLAR_BY_ID or status is None:
        safe_pillar = pillar if pillar in PILLAR_BY_ID else "operability"
        return None, _finding(gate_id or f"INVALID:{source_rel}", "invalid_gate_record", safe_pillar, f"invalid gate schema in {source_rel}", repo), None

    score_raw = raw.get("score")
    if isinstance(score_raw, bool) or not isinstance(score_raw, (int, float)):
        return None, _finding(gate_id, "invalid_score", pillar, f"non-numeric score in {source_rel}", repo), None
    score = float(score_raw)
    if not math.isfinite(score) or score < 0.0 or score > 100.0:
        return None, _finding(gate_id, "invalid_score", pillar, f"out-of-range score {score_raw} in {source_rel}", repo), None

    ts_raw = raw.get("timestamp_utc") or default_ts
    parsed_ts = parse_utc_timestamp(ts_raw, f"{source_rel}:{gate_id}") if ts_raw else None
    gate = {
        "gate_id": gate_id, "pillar": pillar, "reason": str(raw.get("reason", "")).strip(),
        "repo": repo, "score": round(score, 4), "source": source_rel,
        "status": status, "timestamp_utc": format_utc(parsed_ts) if parsed_ts else "",
    }
    return gate, None, parsed_ts


def _extract_raw_entries(doc: Any, source_rel: str) -> tuple[list[dict[str, Any]], str | None, str | None]:
    if not isinstance(doc, dict):
        raise ValueError(f"{source_rel}: evidence JSON root must be an object")
    if "gates" in doc:
        if not isinstance(doc["gates"], list):
            raise ValueError(f"{source_rel}: 'gates' must be a list")
        return doc["gates"], doc.get("timestamp_utc"), doc.get("repo")
    return [doc], doc.get("timestamp_utc"), doc.get("repo")


def load_evidence_dir(evidence_dir: Path) -> tuple[list[dict[str, Any]], list[dict[str, Any]], datetime | None]:
    """按相对 POSIX 路径排序读取证据目录中的全部 JSON 门禁记录。"""
    root = evidence_dir.resolve()
    if not root.is_dir():
        raise ValueError(f"evidence directory does not exist: {evidence_dir}")
    files = sorted((p for p in root.rglob("*.json") if p.is_file()), key=lambda p: p.relative_to(root).as_posix())
    gates: list[dict[str, Any]] = []
    findings: list[dict[str, Any]] = []
    seen_ids: set[str] = set()
    max_ts: datetime | None = None

    for path in files:
        rel = path.relative_to(root).as_posix()
        if path.is_symlink() or not path.resolve().is_relative_to(root):
            raise ValueError(f"unsafe evidence path: {rel}")
        entries, default_ts, default_repo = _extract_raw_entries(json.loads(path.read_text(encoding="utf-8")), rel)
        for entry in entries:
            if not isinstance(entry, dict):
                raise ValueError(f"{rel}: gate entry must be an object")
            gate, err, parsed_ts = _normalize_gate(entry, rel, default_ts, default_repo)
            if err is not None:
                findings.append(err)
                continue
            assert gate is not None
            if gate["gate_id"] in seen_ids:
                findings.append(_finding(gate["gate_id"], "duplicate_gate_id", gate["pillar"], f"duplicate gate_id in {rel}", gate["repo"]))
                continue
            seen_ids.add(gate["gate_id"])
            gates.append(gate)
            if parsed_ts is not None and (max_ts is None or parsed_ts > max_ts):
                max_ts = parsed_ts

    gates.sort(key=_gate_sort_key)
    return gates, findings, max_ts


def _score_single_pillar(spec: dict[str, Any], items: list[dict[str, Any]]) -> tuple[dict[str, Any], list[dict[str, Any]]]:
    pid = spec["id"]
    blocking: list[dict[str, Any]] = []
    if not items:
        score, failed_count, redline_status = 0.0, 0, "BREACHED"
        blocking.append(_finding(f"PILLAR-{pid.upper()}", "missing_pillar_evidence", pid, f"no evidence gates recorded for pillar '{pid}'"))
    else:
        score = round(sum(g["score"] for g in items) / len(items), 4)
        failed_count = sum(1 for g in items if g["status"] != "pass")
        redline_status = "PASS" if (score >= spec["redline"] and failed_count == 0) else "BREACHED"
        if score < spec["redline"]:
            blocking.append(_finding(f"PILLAR-{pid.upper()}", "pillar_redline_breach", pid, f"pillar score {score:.2f} below redline {spec['redline']:.2f}"))
    row = {
        "delta_vs_baseline": None, "failed_gates": failed_count, "gate_count": len(items),
        "label": spec["label"], "pillar": pid, "redline": spec["redline"],
        "redline_status": redline_status, "score": score, "weight": spec["weight"],
    }
    return row, blocking


def _evaluate_pillars(gates: list[dict[str, Any]]) -> tuple[list[dict[str, Any]], list[dict[str, Any]], float]:
    by_pillar: dict[str, list[dict[str, Any]]] = {p["id"]: [] for p in PILLARS}
    for gate in gates:
        by_pillar[gate["pillar"]].append(gate)
    pillar_rows: list[dict[str, Any]] = []
    blocking: list[dict[str, Any]] = []
    total_weighted = 0.0
    for spec in PILLARS:
        row, p_block = _score_single_pillar(spec, by_pillar[spec["id"]])
        pillar_rows.append(row)
        blocking.extend(p_block)
        total_weighted += row["score"] * spec["weight"]
    for gate in gates:
        if gate["status"] != "pass":
            reason = gate["reason"] or f"gate status is '{gate['status']}' (score={gate['score']:.2f})"
            blocking.append(_finding(gate["gate_id"], "gate_not_passed", gate["pillar"], reason, gate["repo"]))
    return pillar_rows, blocking, round(total_weighted, 4)


def _diff_baseline_gates(baseline_gates: list[dict[str, Any]], curr_gates: dict[str, dict[str, Any]]) -> list[dict[str, Any]]:
    regressions: list[dict[str, Any]] = []
    for base_gate in sorted(baseline_gates, key=_gate_sort_key):
        gid, pid, repo = base_gate["gate_id"], base_gate["pillar"], base_gate.get("repo", "dual-repo")
        curr = curr_gates.get(gid)
        if curr is None:
            regressions.append(_finding(gid, "gate_silently_deleted", pid, f"historical gate '{gid}' was silently removed", repo))
            continue
        if base_gate.get("status") == "pass" and curr["status"] != "pass":
            regressions.append(_finding(gid, "gate_status_regression", pid, f"gate '{gid}' degraded from 'pass' to '{curr['status']}'", curr["repo"]))
        elif curr["score"] < float(base_gate.get("score", 0.0)):
            base_score = float(base_gate["score"])
            g_delta = round(curr["score"] - base_score, 4)
            regressions.append(_finding(gid, "gate_score_regression", pid, f"gate '{gid}' score regressed {base_score:.2f} -> {curr['score']:.2f} (delta={g_delta:+.2f})", curr["repo"]))
    return regressions


def _compare_with_baseline(
    baseline_path: Path, total_score: float, pillar_rows: list[dict[str, Any]], gates: list[dict[str, Any]],
) -> tuple[dict[str, Any], list[dict[str, Any]]]:
    try:
        baseline = json.loads(baseline_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        return {"integrity_valid": False, "status": "INVALID"}, [_finding("BASELINE-INTEGRITY", "baseline_unreadable", "operability", f"failed to read baseline: {type(exc).__name__}")]
    if not isinstance(baseline, dict) or not verify_scorecard_integrity(baseline):
        return {"integrity_valid": False, "status": "TAMPERED"}, [_finding("BASELINE-INTEGRITY", "baseline_sha256_mismatch", "operability", "baseline scorecard global_sha256 verification failed")]

    regressions: list[dict[str, Any]] = []
    base_total = float(baseline.get("total_score", 0.0))
    total_delta = round(total_score - base_total, 4)
    if total_delta < 0.0:
        regressions.append(_finding("TOTAL-SCORE", "total_score_regression", "operability", f"total score regressed {base_total:.2f} -> {total_score:.2f} (delta={total_delta:+.2f})"))

    base_pillars = {p["pillar"]: float(p["score"]) for p in baseline.get("pillars", [])}
    pillar_deltas: dict[str, float] = {}
    for row in pillar_rows:
        pid = row["pillar"]
        if pid in base_pillars:
            delta = round(row["score"] - base_pillars[pid], 4)
            row["delta_vs_baseline"] = delta
            pillar_deltas[pid] = delta
            if delta < 0.0:
                regressions.append(_finding(f"PILLAR-{pid.upper()}", "pillar_score_regression", pid, f"pillar '{pid}' regressed {base_pillars[pid]:.2f} -> {row['score']:.2f} (delta={delta:+.2f})"))

    regressions.extend(_diff_baseline_gates(baseline.get("gates", []), {g["gate_id"]: g for g in gates}))
    summary = {
        "baseline_as_of_utc": baseline.get("as_of_utc", ""),
        "baseline_global_sha256": baseline.get("global_sha256", ""),
        "baseline_total_score": base_total,
        "integrity_valid": True,
        "pillar_deltas": dict(sorted(pillar_deltas.items())),
        "regression_count": len(regressions),
        "status": "REGRESSED" if regressions else "CLEAN",
        "total_score_delta": total_delta,
    }
    return summary, regressions


def build_reverify_command(as_of_utc: str, has_baseline: bool) -> str:
    """生成不含临时随机目录与绝对路径的标准化相对路径一键复验命令。"""
    parts = [
        "python3 tools/release_gates/master_redblue_scorecard.py",
        "--evidence-dir evidence",
        "--output-dir scorecard_out",
        f"--as-of-utc {as_of_utc}",
    ]
    if has_baseline:
        parts.append("--baseline-scorecard baseline/scorecard.json")
    return " ".join(parts)


def build_scorecard(
    evidence_dir: Path, baseline_scorecard: Path | None = None, as_of_utc: str | None = None,
) -> dict[str, Any]:
    """构建带全局 SHA-256 冻结凭证的确定性总计分板字典。"""
    gates, ingest_findings, max_ts = load_evidence_dir(evidence_dir)
    if as_of_utc is not None:
        resolved_ts = format_utc(parse_utc_timestamp(as_of_utc, "--as-of-utc"))
    elif max_ts is not None:
        resolved_ts = format_utc(max_ts)
    else:
        raise ValueError("unable to derive as_of_utc: no evidence timestamp_utc and no --as-of-utc")

    pillar_rows, eval_blocking, total_score = _evaluate_pillars(gates)
    blocking_findings = list(ingest_findings) + list(eval_blocking)
    regression_findings: list[dict[str, Any]] = []
    baseline_diff: dict[str, Any] | None = None
    if baseline_scorecard is not None:
        baseline_diff, regression_findings = _compare_with_baseline(baseline_scorecard, total_score, pillar_rows, gates)

    blocking_findings.sort(key=_finding_sort_key)
    regression_findings.sort(key=_finding_sort_key)
    red_list = [g for g in gates if g["status"] == "pass" and g["score"] >= 100.0]
    black_list = [g for g in gates if g["status"] != "pass" or g["score"] < 100.0]
    verdict = VERDICT_BLOCKED if (blocking_findings or regression_findings) else VERDICT_GO

    payload: dict[str, Any] = {
        "as_of_utc": resolved_ts, "baseline_diff": baseline_diff, "black_list": black_list,
        "blocking_findings": blocking_findings, "gates": gates, "pillars": pillar_rows,
        "red_list": red_list, "regression_findings": regression_findings,
        "reverify_command": build_reverify_command(resolved_ts, baseline_scorecard is not None),
        "schema_version": SCHEMA_VERSION, "total_score": total_score, "verdict": verdict,
    }
    payload["global_sha256"] = compute_global_sha256(payload)
    return payload


def _fmt_delta(delta: float | None) -> str:
    return "N/A" if delta is None else f"{delta:+.2f}"


def _render_red_black(scorecard: dict[str, Any]) -> list[str]:
    lines = ["", "## 3. 红黑榜", "", "### 红榜（满分组）", ""]
    if scorecard["red_list"]:
        for g in scorecard["red_list"]:
            lines.append(f"- `{g['gate_id']}` | `{g['pillar']}` | `{g['repo']}` | `{g['score']:.2f}` | `{g['status']}`")
    else:
        lines.append("- 无")
    lines.extend(["", "### 黑榜（失分 / 阻断组）", ""])
    if scorecard["black_list"]:
        for g in scorecard["black_list"]:
            detail = g["reason"] or g["status"]
            lines.append(f"- `{g['gate_id']}` | `{g['pillar']}` | `{g['repo']}` | `{g['score']:.2f}` | `{g['status']}` | {detail}")
    else:
        lines.append("- 无")
    return lines


def render_markdown(scorecard: dict[str, Any]) -> str:
    """按固定五章顺序渲染确定性高层可读 SCORECARD.md（LF 换行）。"""
    diff = scorecard.get("baseline_diff")
    total_delta = _fmt_delta(diff.get("total_score_delta") if isinstance(diff, dict) else None)
    lines: list[str] = [
        "# 双仓终极发布红蓝对抗总计分板 (L200 Master Scorecard)", "",
        "## 1. 终极发布裁决与全局 SHA-256 冻结凭证", "",
        f"- **终极裁决**: `{scorecard['verdict']}`",
        f"- **综合总分**: `{scorecard['total_score']:.2f}` (较基线变化: `{total_delta}`)",
        f"- **证据基准时间 (UTC)**: `{scorecard['as_of_utc']}`",
        f"- **全局冻结指纹 (global_sha256)**: `{scorecard['global_sha256']}`",
    ]
    if isinstance(diff, dict):
        lines.append(f"- **基线比对状态**: `{diff.get('status', 'UNKNOWN')}` (回归项: `{diff.get('regression_count', 0)}`)")
    lines.extend([
        "", "## 2. 四大作战维度短板雷达表", "",
        "| 作战维度 | 权重 | 得分 | 红线阈值 | 红线状态 | 较基线变化 |",
        "|---|---:|---:|---:|---|---:|",
    ])
    for r in scorecard["pillars"]:
        lines.append(f"| {r['label']} (`{r['pillar']}`) | {r['weight'] * 100:.0f}% | {r['score']:.2f} | {r['redline']:.2f} | {r['redline_status']} | {_fmt_delta(r['delta_vs_baseline'])} |")
    lines.extend(_render_red_black(scorecard))
    lines.extend(["", "## 4. 阻断根因逐条定位", ""])
    all_roots = sorted(list(scorecard["blocking_findings"]) + list(scorecard["regression_findings"]), key=_finding_sort_key)
    if all_roots:
        for item in all_roots:
            lines.append(f"- `[{item['kind']}]` gate=`{item['gate_id']}` | repo=`{item['repo']}` | pillar=`{item['pillar']}` | 失守原因: {item['reason']}")
    else:
        lines.append("- 无阻断根因，所有门禁与基线防回退检查全部通过。")
    lines.extend(["", "## 5. 一键复验命令", "", "```bash", scorecard["reverify_command"], "```", ""])
    return "\n".join(lines)


def write_scorecard_artifacts(scorecard: dict[str, Any], output_dir: Path) -> tuple[Path, Path]:
    """同步写出 LF 换行的 scorecard.json 与 SCORECARD.md。"""
    output_dir.mkdir(parents=True, exist_ok=True)
    json_path = output_dir / "scorecard.json"
    md_path = output_dir / "SCORECARD.md"
    json_path.write_bytes(canonical_json_text(scorecard).encode("utf-8"))
    md_path.write_bytes(render_markdown(scorecard).encode("utf-8"))
    return json_path, md_path


def build_arg_parser() -> argparse.ArgumentParser:
    """构造严格 CLI 参数解析器，禁止提供任何绕过防回退检查的开关。"""
    parser = argparse.ArgumentParser(description="L200 deterministic dual-format master scorecard & baseline anti-regression gate")
    parser.add_argument("--evidence-dir", type=Path, required=True, help="Directory of gate evidence JSON files")
    parser.add_argument("--output-dir", type=Path, required=True, help="Directory to write scorecard.json and SCORECARD.md")
    parser.add_argument("--baseline-scorecard", type=Path, default=None, help="Historical frozen scorecard.json for anti-regression diff")
    parser.add_argument("--as-of-utc", type=str, default=None, help="Explicit UTC ISO-8601 timestamp override")
    return parser


def main(argv: list[str] | None = None) -> int:
    """CLI 主入口：生成双格式战报并在裁决为 NO-GO (BLOCKED) 时返回非零退出码。"""
    args = build_arg_parser().parse_args(argv)
    scorecard = build_scorecard(args.evidence_dir, args.baseline_scorecard, args.as_of_utc)
    write_scorecard_artifacts(scorecard, args.output_dir)
    return 0 if scorecard["verdict"] == VERDICT_GO else 1


if __name__ == "__main__":
    sys.exit(main())
