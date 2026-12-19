"""【模块职责】Phase 14 冷编与交付核验入口；独立区分规范清单、编译演练、复核和正式审计。
【上游入口与下游输出】显式提供两棵已核准本地工程树；不下载、不部署、不执行证据中的命令。
【线程模型与不变量】串行。在演练模式只允许新建本地工作区；正式模式缺一项就非零退出。
【安全修改指南（供人类与轻量 AI 阅读）】只有 audit 是交付核验；演练结果不是正式替换包或验收。
"""
import argparse
import json
from pathlib import Path
import sys
from zipfile import BadZipFile

from zenith_cold_audit import review
from zenith_cold_book import ALL, read_catalog
from zenith_cold_inputs import require
from zenith_cold_run import rehearsal, write
import zenith_cold_preliminary as preliminary


def parser():
    cli = argparse.ArgumentParser(description=__doc__)
    modes = cli.add_subparsers(dest="mode", required=True)
    index = modes.add_parser("index", help="只读指定总纲，输出行号及摘要，不复制正文")
    index.add_argument("--spec", type=Path, required=True)
    for mode in ("rehearse", "review", "audit", "preflight", "preflight-review"):
        action = modes.add_parser(mode)
        action.add_argument("--server", type=Path, required=True)
        action.add_argument("--client", type=Path, required=True)
        action.add_argument("--work", type=Path, required=True)
    return cli


def audit(roots, evidence):
    from zenith_anti_shortcut_gatekeeper import audit as locks
    require(evidence.is_dir(), "missing evidence directory")
    result = locks(roots["server"], roots["client"], evidence)
    ninth = result["locks"]["09"]
    return {
        "mode": "audit", "source": result["source"], "passing_locks": result["passing"],
        "stable": result["stable"], "cold": ninth, "formal_acceptance": result["exit"] == 0,
        "required_observations": len(ALL), "exit": result["exit"],
    }


def execute(args):
    if args.mode == "index":
        return {
            "mode": "index", "formal_acceptance": False, **read_catalog(args.spec), "exit": 0,
        }
    roots = {"server": args.server.resolve(strict=True), "client": args.client.resolve(strict=True)}
    work = args.work.absolute()
    require(work == work.resolve(), "workspace alias")
    if args.mode == "preflight":
        return {"mode": args.mode, **preliminary.run(roots, work), "exit": 0}
    if args.mode == "preflight-review":
        return {"mode": args.mode, **preliminary.review(roots, work), "exit": 0}
    if args.mode == "audit":
        return audit(roots, work)
    if args.mode == "rehearse":
        details = rehearsal(roots, work)
        write(work / "rehearsal.json", details)
        blocked = details["failed_or_blocked"]
        if blocked:
            return {"mode": args.mode, "formal_acceptance": False, "failed_or_blocked": blocked, "exit": 1}
    return {"mode": args.mode, **review(work, roots), "exit": 0}


def main():
    args = parser().parse_args()
    try:
        result = execute(args)
    except (ValueError, KeyError, IndexError, OSError, TypeError, BadZipFile) as error:
        print(type(error).__name__ + ": " + str(error), file=sys.stderr)
        return 1
    print(json.dumps(result, sort_keys=True, ensure_ascii=False, allow_nan=False))
    return result["exit"]


if __name__ == "__main__":
    raise SystemExit(main())
