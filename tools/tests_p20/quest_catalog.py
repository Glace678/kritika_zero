# 【职责】用虚构数据检验 Phase 20 任务/物品只读核对器，不使用商业资料。
# 【输入输出】构造最小注册表、明文和静态库，通过正式 CLI 核实汇总与逐项证据。
# 【不变量】未注册/嵌套物品不能计入；原库与明文不改；OR 分支与 AND 缺失分开。
# 【修改指南】输入合同变化时同步更新每个反例，不得用真实玩家数据替代夹具。
import hashlib
import json
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile

TOOL = Path(__file__).resolve().parents[1] / "p20_quest_catalog.py"


def make_xml(root):
    (root / "Item").mkdir()
    (root / "DBList.xml").write_text('<allm><DatabaseList><ItemInfoPath value="/Database/ItemList.xml"/>'
                                     '<QuestInfoPath value="/Database/QuestList.xml"/></DatabaseList></allm>')
    for name in ("ItemList", "QuestList"):
        value = "Item/Good.xml" if name == "ItemList" else "Quest/Active.xml"
        (root / (name + ".xml")).write_text(f'<allm><{name}><item type="resource" value="/Database/{value}"/>'
                                          f'</{name}></allm>')
    (root / "Item/Good.xml").write_text('<allm><Items><item type="Apple::ItemInfo"><Id type="wstring" value="A"/>'
                                       '</item></Items></allm>')


def quest(key, required="", or_gates=""):
    needs = ''.join(f'<item><key value="{v}"/><value value="2"/></item>' for v in "ABC")
    return (f'<item type="Apple::StaticDatabase::Quest"><Id value="{key}"/><AcceptCondition>'
            f'<PrecedingQuests>{required}</PrecedingQuests>'
            f'<PrecedingQuestsTypeOr>{or_gates}</PrecedingQuestsTypeOr>'
            f'</AcceptCondition><CompleteCondition><Items>{needs}</Items></CompleteCondition></item>')


def make_db(path):
    with sqlite3.connect(path) as db:
        db.executescript("""CREATE TABLE ItemInfo(src_file,Id,_parent_type,_parent_row_id);
        CREATE TABLE Quest(src_file,Id,_parent_type,_parent_row_id);
        CREATE TABLE quest_rule_definition(quest_id,source,definition_xml);
        INSERT INTO ItemInfo VALUES ('Item/Good.xml','A','','0'), ('Item/Good.xml','B','','0'),
          ('Item/Off.xml','C','','0'), ('Item/Good.xml','C','nested','9');""")
        rules = [
            ("Reachable", quest("Reachable")),
            ("Blocked", quest("Blocked", '<item value="Missing"/>')),
            ("Optional", quest("Optional", or_gates='<item value="Reachable"/><item value="AlsoAbsent"/>')),
        ]
        db.executemany("INSERT INTO quest_rule_definition VALUES (?,'Quest/Active.xml',?)", rules)


def check(root):
    make_xml(root)
    db, output = root / "static.db", root / "private.json"
    make_db(db)
    before = hashlib.sha256(db.read_bytes()).digest()
    command = [sys.executable, str(TOOL), "--db", str(db), "--xml-root", str(root),
               "--private-report", str(output)]
    result = subprocess.run(command, check=True, capture_output=True, text=True)
    summary = json.loads(result.stdout)
    rows = json.loads(output.read_text())["item_ids"]
    assert summary["structurally_reachable_ignoring_other_requirements"] == 2
    assert (summary["missing_mandatory_edges"], summary["missing_alternative_edges"]) == (1, 1)
    assert [rows[k]["tier"] for k in "ABC"] == ["exact_xml_and_static_db", "exact_static_db", "not_proven"]
    assert summary["quest_requirement_rows"] == 9
    assert hashlib.sha256(db.read_bytes()).digest() == before
    assert subprocess.run(command, capture_output=True).returncode != 0


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as directory:
        check(Path(directory))
    print("quest_catalog: exact IDs, registration, nested rows, AND/OR edges, read-only inputs verified")
