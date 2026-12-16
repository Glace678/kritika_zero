# 【模块职责】核对三次独立静态 SDB 扫描的完整证据。
# 【上游入口与下游输出】读取三份 JSON 和退出码，输出一致性摘要。
# 【线程模型与不变量】只比较稳定字段，计时及内存分开保留。
# 【安全修改指南（供人类与轻量 AI 阅读）】错键、缺库和语义覆盖不足不能通过正式门禁。
from hashlib import file_digest
from pathlib import Path
import json
import sys


def sha(path):
    with path.open("rb") as src:
        return file_digest(src, "sha256").hexdigest()


def read_run(directory, index):
    prefix = directory / f"run-{index:02}"
    path = prefix.with_suffix(".json")
    row = json.loads(path.read_bytes())
    assert prefix.with_suffix(".exit").read_text().strip() == "2"
    performance = {key: row.pop(key) for key in ("elapsed_ns", "peak_rss_kib", "process_id")}
    return row, dict(performance, sha256=sha(path))


def verified_runs(directory):
    if not __debug__:
        raise ValueError("Verification requires enabled assertions")
    runs = [read_run(directory, index) for index in (1, 2, 3)]
    row = runs[0][0]
    assert all(item == row for item, _ in runs)
    assert len({perf["process_id"] for _, perf in runs}) == 3
    assert not row["formal_acceptance"] and not row["archive_membership_proven"]
    assert row["files_expected"] == row["files_read"] == 138
    assert row["tables_read"] == 140 and not row["failures"]
    assert row["roundtrip_rows"] == row["rows"] == 212601
    assert row["key_contract_errors"] == 0
    assert sum(row["key_counts"].values()) == row["rows"]
    assert len(row["empty_tables"]) == 6
    assert row["tool_sha256"] == sha(Path(__file__).with_name("zenith_sdb_gate.py"))
    assert row["command_codec_sha256"] == sha(Path(__file__).with_name("zenith_sdb_command.py"))
    commands = row["files"]["Sdb/ActionCommandList.db"]["tables"]["ActionCommandList"]
    assert row["command_roundtrip"] == commands["command_roundtrip"]
    assert row["command_roundtrip"]["rows"] == commands["rows"] > 0
    assert row["inventory_sha256"] == sha(directory / "inventory.json")
    return row, runs


def main(directory):
    row, runs = verified_runs(directory)
    print(json.dumps({"repeats": [perf for _, perf in runs],
                      **{k: v for k, v in row.items() if k != "files"}}, sort_keys=True, indent=2))


if __name__ == "__main__":
    if not __debug__:
        sys.exit("Verification requires enabled assertions")
    main(Path(sys.argv[1]))
