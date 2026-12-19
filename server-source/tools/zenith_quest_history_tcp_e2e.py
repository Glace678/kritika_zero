# 【模块职责】将真实正常任务收据留存，重开之前仅破坏自建试验库的历史记录。
# 【上游入口与下游输出】复用已验证 H99 本机 TCP 驱动，保存断链、回滚和恢复的独立证据。
# 【线程模型与不变量】关闭并验证 JVM 与 SQLite 后才准备隔离损坏；不改变生产认证或资产。
# 【安全修改指南】只使用新注册自有账号与小型安全种子；不得接受旧玩家库或向外建立连接。
"""Baseline and candidate real TCP historical projection recovery, one distinct mechanism."""

import argparse
from contextlib import closing
import json
import os
from pathlib import Path
import secrets
import sqlite3

import zenith_jem_transport_e2e as qa_transport


QUEST = "Jem_Guide_001"
NEXT = "Jem_Guide_002"
LAST = "Jem_Guide_003"

require = qa_transport.require


def journal_query(db, role):
    sql = """SELECT event, cycle, selected_item, created_at
             FROM character_quest_reward_event WHERE character_id=? AND quest_id=? ORDER BY event,cycle"""
    return db.execute(sql, (role, QUEST)).fetchall()


def only_fixture_loss(server, role, mode):
    database = server.db
    require(database.resolve() == server.output / "test-only.db" and not database.is_symlink(),
            "not the freshly created synthetic player DB")
    require(not any(Path(str(database) + e).exists() for e in ("-wal", "-shm", "-journal")),
            "requires fully closed first process")
    with closing(sqlite3.connect(database)) as db, db:
        assert_owned_role(server, db, role)
        before = journal_query(db, role)
        require(len(before) == 2 and [(r[0], r[1], r[2]) for r in before] ==
                [("ACCEPT", "once", ""), ("COMPLETE", "once", "")], "genuine paired events are required")
        changed = db.execute(
            "DELETE FROM character_quest_history WHERE character_id=? AND quest_id=? AND state='COMPLETED'",
            (role, QUEST)
        ).rowcount
        require(changed == 1, "must remove exactly the real owner's committed archive row")
        edited = damage_control(db, role, mode)
        after = journal_query(db, role)
        expected = [line for line in before if line[0] != edited]
        require(after == expected, "unexpected receipt change while preparing separate fixture")
    return tuple(after)


def assert_owned_role(server, db, role):
    sql = """SELECT ch.id FROM game_character ch JOIN account a ON ch.account_id=a.id
             WHERE ch.id=? AND a.login=? AND a.banned=0 AND ch.level=13"""
    require(db.execute(sql, (role, server.account)).fetchall() == [(role,)], "not the own fixture role")


def damage_control(db, owner, mode):
    if mode in ("missing-accept", "missing-complete"):
        event = "ACCEPT" if mode == "missing-accept" else "COMPLETE"
        altered = db.execute(
            "DELETE FROM character_quest_reward_event WHERE character_id=? AND quest_id=? AND event=? AND cycle='once'",
            (owner, QUEST, event)
        ).rowcount
        require(altered == 1, "negative isolated fixture did not remove one known event")
        return event
    return ""


def play_one(peer, server, role, quest, qa):
    peer.send(0x04B2, qa.wstr(quest))
    frames = peer.drain()
    require(all(op != 0x0E6F for op, _ in frames), "normal authored acceptance failed")
    require(qa_transport.state(server, role, quest) == [("COMPLETABLE",)], "authored quest not ready")
    peer.send(0x0138, qa.wstr(quest) + qa.wstr("") + bytes([0]))
    _, frames = peer.until(0x150D)
    require(all(op != 0xB55B for op, _ in frames), "normal authored turn-in failed")
    require(any(op == 0xED8C for op, _ in frames) == (quest == NEXT), "unexpected reward output")


def origin(server, qa, fixtures):
    server.register()
    role = fixtures.fixture_name(9902)
    owner = fixtures.new_role(server, server.account, role, class_code=28, gender=0)
    server.seed_saved_level(owner, role)
    peer = qa_transport.arrived(server, role, qa, fixtures)
    try:
        wallet = server.query("SELECT level,exp,gold FROM game_character WHERE id=?", (owner,))
        peer.send(0x04B2, qa.wstr(NEXT))
        peer.until(0x0E6F)
        play_one(peer, server, owner, QUEST, qa)
        qa_transport.prove_storage(server, owner, 1, wallet)
        return owner, role, wallet
    finally:
        peer.close()


def verify_reopen(server, qa, fixtures, first, proofs, repair):
    owner, role, wallet = first
    peer = qa_transport.arrived(server, role, qa, fixtures)
    try:
        with closing(sqlite3.connect(server.db.as_uri() + "?mode=ro", uri=True)) as db:
            exact = tuple(journal_query(db, owner))
            require(proofs == exact, "login modified receipt authority")
        resumed = server.query(
            "SELECT state,accepted_at,completed_at,source FROM character_quest_history "
            "WHERE character_id=? AND quest_id=?", (owner, QUEST)
        )
        if repair:
            expect = [("COMPLETED", proofs[0][3], proofs[1][3], "verified-quest-receipt")]
            require(resumed == expect, "exact already-proven history did not return")
            qa_transport.prove_storage(server, owner, 1, wallet)
            play_one(peer, server, owner, NEXT, qa)
            play_one(peer, server, owner, LAST, qa)
            qa_transport.prove_storage(server, owner, 3, wallet)
        else:
            require(not resumed, "ambiguous/unpatched state produced unverified archive")
            peer.send(0x04B2, qa.wstr(NEXT))
            peer.until(0x0E6F)
            qa_transport.prove_storage(server, owner, 0, wallet)
    finally:
        peer.close()


def host_args(work, bound, configuration, classpath, java, seed, assets, path):
    return [
        java, "-Xms256m", "-Xmx768m", "-XX:ActiveProcessorCount=2", "--enable-native-access=ALL-UNNAMED",
        f"-Djava.io.tmpdir={work / 'tmp'}", f"-Djfzr.log.dir={work}",
        f"-Djfzr.config={configuration}", "-Djfzr.launcher.enabled=true", "-Djfzr.diagnostics.frames=false",
        f"-Djfzr.launcher.port={bound[3]}", f"-Djfzr.launcher.key={path}", "-cp", classpath,
        "org.jfzr.data.JemTransportHost", seed, work, assets,
    ]


def capture_receipt(mode, work, operator, password, first_pid, second_pid, proofs):
    logs = {}
    for label in ("normal-origin.log", "normal-recovery.log", "server.log"):
        path = work / label
        if not path.is_file():
            continue
        raw = path.read_bytes()
        require(operator.encode() not in raw and password.encode() not in raw,
                "synthetic secret appeared in logger; keep private and do not disclose")
        logs[label] = qa_transport.digest(path)
    output = {
        "mode": mode, "sourceJvm": first_pid, "reopenJvm": second_pid,
        "onlyOwnArchiveRowDeleted": 1, "receiptTypesPreservedDuringLogin": [row[0] for row in proofs],
        "restoredHistoryFromCommittedReceipts": int(mode == "repair"),
        "newInventoryDuringRepair": 0, "newGoldDuringRepair": 0, "newExperienceDuringRepair": 0,
        "followOnOriginalRewardsAfterNormalTurnIn": int(mode == "repair"), "hashes": logs,
        "formalGv86Signed": False,
    }
    (work / "recovery-observation.json").write_text(json.dumps(output, indent=2) + "\n", encoding="utf-8")


def run(config):
    work, bound, configuration, classpath, java, seed = qa_transport.prepare_host(config)
    import gameplay_e2e as qa
    import local_qa as fixtures
    if config.candidate_classes is not None:
        require(config.mode != "baseline" and config.candidate_classes.is_dir(), "invalid candidate classes")
        classpath = os.pathsep.join((str(config.candidate_classes), classpath))
    key = work / "local-launcher.key"
    operator = secrets.token_urlsafe(48)
    with os.fdopen(os.open(key, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as output:
        output.write(operator)
    try:
        server = qa_transport.RealQa(config, work, bound, operator, qa)
        cmd = host_args(work, bound, configuration, classpath, java, seed, config.asset_root, key)
        with qa_transport.host([*cmd, "initialize"], work, work / "normal-origin.log") as first_pid:
            completed = origin(server, qa, fixtures)
        proofs = only_fixture_loss(server, completed[0], config.mode)
        closed = qa_transport.sealed_fixture(work, server.db)
        with qa_transport.host([*cmd, closed], work, work / "normal-recovery.log") as second_pid:
            require(first_pid != second_pid, "not truly cold reopened")
            verify_reopen(server, qa, fixtures, completed, proofs, config.mode == "repair")
        capture_receipt(config.mode, work, operator, server.password, first_pid, second_pid, proofs)
        qa_transport.purge_closed_generated_copy(server.db, work)
    finally:
        key.unlink(missing_ok=True)
    print(f"PASS mode={config.mode} sameOwner=true freshJvm=true rawReceiptsPreserved=true "
          "newRewardDuringRepair=false gv86Signed=false")


def main():
    command = argparse.ArgumentParser(description=__doc__)
    for path in ("server-jar", "frozen", "java", "asset-root", "catalog", "output"):
        command.add_argument("--" + path, type=Path, required=True)
    command.add_argument("--server-sha256", required=True)
    command.add_argument("--candidate-classes", type=Path)
    command.add_argument("--mode", choices=("baseline", "repair", "missing-accept", "missing-complete"),
                         required=True)
    run(command.parse_args())


if __name__ == "__main__":
    main()
