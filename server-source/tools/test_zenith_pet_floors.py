# 【模块职责】用原版静态表和隔离反例验证天使宠物地面领域命令的真实诊断输出。
# 【上游入口与下游输出】启动编译后的 ServerEntry 检查只读 SDB，逐行比对两条动作链，错误版本必须拒绝。
# 【线程模型与不变量】用独立临时目录生成否定证物；不修改原表、游戏存档或运行中的房间。
# 【安全修改指南】保留混合入口、缺表、未关闭旁文件和缺失领域绑定的反例；不证明客户端已能触发或治疗。
"""Check the native pet floor CLI against the original SDB and isolated refusals."""

import argparse
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import tempfile


def run(args, folder, *extra):
    libs = Path(__file__).resolve().parents[2] / "app" / "lib" / "*"
    classpath = os.pathsep.join((str(args.jar), str(libs)))
    completed = subprocess.run(
        [args.java, "-cp", classpath, "org.jfzr.ServerEntry", "--inspect-pet-floors", str(folder), *extra],
        capture_output=True,
        encoding="utf-8",
        timeout=30,
        check=False,
    )
    return completed


def valid_lines():
    expected = ["pet_floor_chains=2"]
    for pet in ("BabyAngel", "GuardianAngel"):
        action = f"Pet_Skill_{pet}_01"
        expected.append(
            f"action={action} projectile={action} actor=Projectile_Pet cast_seconds=1.5 "
            "launch_seconds=0.2 projectile_action_seconds=10.0"
        )
        for suffix in ("Buff", "Heal"):
            floor = f"{action}_{suffix}"
            expected.append(
                f"floor={floor} radius_native=7.0 duration_seconds=10.0 start_raw=-1.0 end_raw=-1.0 "
                f"on_terrain=true relative=false buff={floor} level=1"
            )
    return expected


def require(condition, explanation):
    if not condition:
        raise RuntimeError(explanation)


def check_refusal(args, folder, name, *extra):
    result = run(args, folder, *extra)
    require(result.returncode != 0 and not result.stdout, f"Expected refusal without partial output: {name}")
    print(f"{name}: refused without partial output")


def write_fixture(original, target):
    # Copy only static floor definitions. No writable handle to the source or to a game save.
    with sqlite3.connect(original.as_uri() + "?mode=ro&immutable=1", uri=True) as source:
        rows = source.execute("SELECT Hash,SerializedBinary FROM BuffFloorInfo").fetchall()
    with sqlite3.connect(target) as copy:
        copy.execute("CREATE TABLE BuffFloorInfo(Hash INTEGER PRIMARY KEY, SerializedBinary BLOB)")
        copy.executemany("INSERT INTO BuffFloorInfo VALUES(?,?)", rows)


def controls(args):
    with tempfile.TemporaryDirectory(prefix="pet-floor-", dir=args.work) as temporary:
        folder = Path(temporary)
        check_refusal(args, folder, "missing-static-archive")
        check_refusal(args, args.folder, "mixed-import-mode", "--import-sdb")
        for name in ("ActionList.db", "ProjectileList.db"):
            shutil.copyfile(args.folder / name, folder / name)
        floor = folder / "BuffFloorInfo.db"
        write_fixture(args.folder / floor.name, floor)
        require(run(args, folder).stdout.splitlines() == valid_lines(), "Isolated unchanged fixture mismatch")
        marker = folder / "BuffFloorInfo.db-wal"
        marker.touch()
        check_refusal(args, folder, "unclosed-sidecar")
        marker.unlink()
        with sqlite3.connect(floor) as fixture:
            fixture.execute("DELETE FROM BuffFloorInfo")
        check_refusal(args, folder, "missing-floor-binding")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--folder", type=Path, required=True)
    parser.add_argument("--work", type=Path, required=True)
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    result = run(args, args.folder)
    require(result.returncode == 0, result.stderr)
    require(result.stdout.splitlines() == valid_lines(), "Unexpected typed timeline")
    print("original-static-sdb: 2 chains, 4 floors")
    controls(args)


if __name__ == "__main__":
    main()
