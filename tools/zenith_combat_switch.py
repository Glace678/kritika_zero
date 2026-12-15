# 【模块职责】两名全新同账户角色按正常回村、选角与重登流程比对本人资源显示与实扣。
# 【上游入口与下游输出】仅由 zenith_combat_clear 的本地引导器调用，保存脱敏的角色、标量和 MP 回包。
# 【线程模型与不变量】一次只用一条游戏连接；每次选择须收到原生成功回执且角色与所属合成账号一致。
# 【安全修改指南（供人类与轻量 AI 阅读）】不得写入角色库、伪造进度或补蓝；发现不符只保留反例。

from contextlib import closing
from hashlib import sha256
import struct
import time

from gameplay_e2e import build_create_player, wstr
from local_qa import fixture_name, select_role, village
from track4_promotion_and_perf_e2e import first_sector
from zenith_combat_catalog import require
from zenith_combat_clear import monitor
from zenith_combat_journey import Signed, candidates, observe_cast, orderly_close


def sibling(role, roster, evidence):
    path, base, gender, case = roster[2]
    require(path == "create" and base == 2 and case is None and role.g is None, "expected direct sibling")
    name = fixture_name(9302)
    raw, _ = role.s.login(role.acct)
    with closing(raw):
        peer = Signed(raw)
        peer.send(0xCC17, build_create_player(name, gender, base))
        reply, _ = peer.until(0x04CE)
        evidence["sibling_create"] = dict(request=peer.trace[0], reply_sha256=sha256(reply).hexdigest())
        rows = role.s.query("""SELECT b.id,b.class_id,b.level FROM game_character a JOIN game_character b
            ON a.account_id=b.account_id WHERE a.id=? AND a.name=? AND b.name=? AND b.id<>a.id""",
            (role.cid, role.name, name))
        require(len(rows) == 1 and rows[0][1:] == (base, 1), "no unique sibling")
        evidence["sibling_create"].update(cid=rows[0][0], number=base, same_synthetic_account=True)
        orderly_close(raw)
    return name, rows[0][0]


def request_selection(role, step):
    peer = Signed(role.g)
    peer.send(53506, b"")
    data, _ = peer.until(9558, timeout=6)
    require(data == bytes(4), "deselect acknowledgement differs")
    step["deselect"] = dict(request=peer.trace[0], reply=data.hex(), at_ns=time.monotonic_ns())
    role.serial = None
    role.received_stats.clear()


def sample(role, catalog, step, reconnect, number=2):
    require(number in (1, 2), "unknown test class")
    info = catalog["classes"][number]
    step.update(actors=[], starts=[], licenses=[], settlement=[], casts=[], panel_raw=[], select=[])
    role.record = step
    role.capture = monitor(role, step, info["code"])
    if reconnect:
        first, stage = role.login()
    else:
        selection = Signed(role.g)
        step["select"].append(selection.trace)
        select_role(selection, role.name)
        first, stage = village(selection)
    step.update(first=first, stage=stage, cid=role.cid, number=number)
    peer = Signed(role.g)
    step["requests"] = peer.trace
    if number == 2:
        require(first and stage == "Ep01Stage01", "unexpected first stage")
    else:
        require(not first and stage == "Ep01Village01", "returning player did not enter town")
        peer.send(0xFE97, struct.pack("<I", 92))
        peer.until(0xDD48)
        peer.drain()
        peer.send(0x8D5C, bytes(16))
        peer.drain()
        stage = step["stage"] = "Ep01Stage02"
        require(role.s.query("""SELECT 1 FROM character_stage_license WHERE character_id=?
                                AND stage_id=? AND difficulty='NORMAL'""", (role.cid, stage)) == [(1,)],
                "missing earned license")
    first_sector(peer, stage, first)
    actor = step["actors"][-1]
    maximum = struct.unpack_from("<i", bytes.fromhex(actor["scalar"]), 32)[0]
    require(actor["serial"] == role.serial and actor["level"] == (3 if number == 1 else 1) and maximum > 0,
            "unexpected actor")
    step["serial"] = role.serial
    step["maximum"] = maximum
    learned = candidates(role.s, role, info, catalog)
    ability = "ShadowAttack" if number == 2 else "DoubleSlash"
    [selected] = [row for row in learned if row[0] == ability]
    skill = catalog["skills"][selected[0]]
    [(target,)] = role.s.query("SELECT NeedTarget FROM Skill WHERE Id=? AND src_file LIKE 'Skill/%'",
                              (selected[0],))
    require(target == "false", "target is required")
    step["learned"] = learned
    step["cast_after"] = observe_cast(role, peer, actor["mp"], maximum, selected, skill, None, step)
    step["casts"][0]["baseline"] = "actor_0x1dd9"
    step["phase"] = "measured"


def compare(role, evidence, catalog, identity):
    original = role.name, role.cid
    first = evidence["reselected"] = {}
    request_selection(role, first)
    role.name, role.cid = identity
    sample(role, catalog, first, False)
    again = evidence["original_again"] = {}
    request_selection(role, again)
    role.name, role.cid = original
    sample(role, catalog, again, False, 1)
    repeated = evidence["sibling_again"] = {}
    request_selection(role, repeated)
    role.name, role.cid = identity
    sample(role, catalog, repeated, False)
    orderly_close(role.g)
    role.close()
    role.g = None
    role.serial = None
    role.received_stats.clear()
    second = evidence["relogin"] = {}
    sample(role, catalog, second, True)
    roles = (first, again, repeated, second)
    previous = evidence["tutorial"]["casts"][-1]["after"]
    expected = [first["maximum"], previous, first["cast_after"], second["maximum"]]
    observed = [x["actors"][-1]["mp"] for x in roles]
    matches = all(x["casts"][0]["cost_matches"] for x in roles)
    matched_ids = (first["cid"] == repeated["cid"] == second["cid"] != again["cid"]
                   and again["cid"] == evidence["tutorial"]["cid"])
    evidence["final"] = dict(both_match=matches and observed == expected and matched_ids,
                             same_cid=matched_ids, expected=expected, observed=observed,
                             first_cid=evidence["tutorial"]["cid"], second_cid=role.cid)
