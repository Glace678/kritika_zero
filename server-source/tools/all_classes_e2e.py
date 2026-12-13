"""Test native IsCreateableClass definitions on synthetic accounts.

Check first entry and persistent starter kits.
"""

import argparse, json, struct
from pathlib import Path
from gameplay_e2e import build_create_player
from local_qa import LocalServer, fixture_name, new_role, select_role, village


def main():
    a = argparse.ArgumentParser()
    for name in ("jar", "db", "resource-root", "work-dir"):
        a.add_argument("--" + name, required=True)
    args = a.parse_args()
    out = {}
    with LocalServer(args.jar, args.db, args.resource_root, args.work_dir) as s:
        classes = s.query(
            "SELECT DISTINCT CAST(i.ClassType AS INTEGER),COALESCE(t.gender,(SELECT gender FROM class_template WHERE class_type=18),2),i.DefaultQuest FROM ClassInfo i LEFT JOIN class_template t ON t.class_type=CAST(i.ClassType AS INTEGER) WHERE lower(i.IsCreateableClass)='true' ORDER BY 1"
        )
        for cls, gender, quest in classes:
            account = "qa_class_" + str(cls)
            name = fixture_name(100 + cls)
            peer = None
            try:
                # Native gender wire integer is zero-based; the archive stores one-based gender.
                cid = new_role(s, account, name, cls, int(gender) - 1)
                peer, _ = s.login(account)
                frames = select_role(peer, name)
                first, stage = village(peer)
                assert first
                eq = s.query(
                    "SELECT COUNT(*) FROM character_equipment WHERE character_id=? AND instance_id IS NOT NULL",
                    (cid,),
                )[0][0]
                sk = s.query(
                    "SELECT COUNT(*) FROM character_skill WHERE character_id=? AND level>0", (cid,)
                )[0][0]
                if not eq or not sk:
                    raise AssertionError("starter loadout missing")
                out[str(cls)] = {
                    "created": True,
                    "selected": True,
                    "tutorial": stage,
                    "equipment_count": eq,
                    "skill_count": sk,
                    "configured_quest": bool(quest),
                }
            except Exception as e:
                out[str(cls)] = {"passed": False, "failure": type(e).__name__}
            finally:
                if peer:
                    peer.close()
        s.verify_log()
    result = {"expected_classes": len(classes), "results": out, "zero_server_errors": True}
    print(json.dumps(result))
    (Path(args.work_dir) / "all-classes.json").write_text(json.dumps(result, indent=2) + "\n")
    if len(classes) != 15 or any("failure" in x for x in out.values()):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
