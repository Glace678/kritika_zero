"""【职责】在新工作区运行隔离业务回归；不连接已有服务器或打开玩家库。
【输入输出】真实服务端 JAR、JDK 与新目录 → 各项退出码和隔离 SQLite。
【不变量】只有测试自己创建的数据可以变更；不把本地夹具写成 TCP 联调。
【复核】使用相邻仓库中的 Windows 一键入口，检查 W03 的范围说明。
"""

import argparse
import json
import os
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CASES = {
    "org.jfzr.data.dao.Phase18GuildEquipmentParity": ["guild-equip"],
    "org.jfzr.data.dao.Phase18RewardTransfersParity": ["reward-transfers"],
    "org.jfzr.game.ZenithGuildStageRegression": [],
    "org.jfzr.handler.GuildExpeditionQueryRegression": ["expedition-fixture.sqlite"],
    "org.jfzr.feature.InventoryCreditRegression": ["inventory-credit"],
    "org.jfzr.protocol.LobbyEventViewsRegression": ["lobby-views.sqlite"],
    "org.jfzr.feature.StorageListQueryRegression": ["storage-list.sqlite"],
    "org.jfzr.feature.DailyVipGrantRegression": ["daily-vip.sqlite"],
    "PhaseCMultiplayerRegression": ["--party-only"],
    "org.jfzr.feature.SkillGrowthGrantRegression": ["skill-growth.sqlite"],
    "org.jfzr.feature.SkillRefundLedgerRegression": ["skill-refund.sqlite"],
    "org.jfzr.data.dao.QuestListMembershipRegression": ["quest-membership.sqlite"],
}


def invoke(args, work, log):
    with (work / log).open("xb") as out:
        result = subprocess.run(args, cwd=work, stdout=out, stderr=subprocess.STDOUT, timeout=90)
    return result.returncode


def verify(jar, work):
    jar = jar.resolve(strict=True)
    work = work.resolve()
    work.mkdir(parents=True, exist_ok=False)
    classes = work / "classes"
    classes.mkdir()
    libs = ROOT / "app/lib/*"
    cp = os.pathsep.join(map(str, (jar, libs)))
    source = ROOT / "server-source/src/test/java"
    files = [source / (name.replace(".", "/") + ".java") for name in CASES]
    # The reward transfer fixture uses this support class; it is not a thirteenth runnable case.
    files.append(source / "org/jfzr/data/dao/StageSettlementHistoryRegression.java")
    files.append(source / "org/jfzr/data/dao/StageLicenseRefreshRegression.java")
    files.append(source / "org/jfzr/data/dao/GuildInvitationStorageRegression.java")
    files.append(source / "org/jfzr/data/dao/GuildMigrationStorageCases.java")
    files.append(source / "org/jfzr/data/dao/DirectPurchaseSeedStorageCases.java")
    files.append(source / "org/jfzr/data/dao/StageDepartureRegression.java")
    files.append(source / "org/jfzr/feature/InventorySlotTypeCases.java")
    # Scene and governance fixtures share one runnable entry; compile the ordinary support class.
    files.append(source / "org/jfzr/game/GuildGovernanceRegression.java")
    cmd = ["javac", "--release", "21", "-encoding", "UTF-8", "-cp", cp, "-d", classes, *files]
    if invoke(cmd, work, "compile.log"):
        raise RuntimeError("Fixture compilation failed; inspect the private compile log")
    run_cp = os.pathsep.join([str(classes), cp])
    cases = {}
    for name, arguments in CASES.items():
        cmd = ["java", "-cp", run_cp, name, *arguments]
        cases[name] = invoke(cmd, work, name.rsplit(".", 1)[-1] + ".log")
    report = {"scope": "Isolated synthetic business fixtures; no TCP or player accounts.", "cases": cases}
    (work / "receipt.json").write_text(json.dumps(report, indent=2), encoding="utf8")
    return int(any(cases.values()))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    raise SystemExit(verify(args.jar, args.output))
