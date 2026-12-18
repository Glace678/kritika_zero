# 【模块职责】用独立合成 XML 核对掉落来源的业务键与诊断摘要；不生产配置。
# 【上游入口与下游输出】从内存文本调用审阅器；保留字段变动和重复例，不接触静态原版输入。
# 【线程模型与不变量】每项独立、无数据文件写入，诊断不能提升来源等级。
# 【安全修改指南（供人类与轻量 AI 阅读）】保持未知格式、缺字段和重复字段为拒绝。
import hashlib
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

import zenith_settlement_source_audit as audit
from zenith_sdb_gate import sdbm


ROW = """<item type="Apple::Sdb::ItemDropRule">
  <DropRuleName value="fixture_key" /><Difficulty value="NORMAL" /><Rank value="NONE" />
  <RandomDropInfo><item><Weight value="4" /></item></RandomDropInfo>
</item>"""


def data(*rows):
    return ("<allm>" + "".join(rows) + "</allm>").encode("utf-8")


class SettlementAuditTests(unittest.TestCase):
    def test_streaming_limit_and_semantic_parity(self):
        with TemporaryDirectory() as directory:
            path = Path(directory) / "fixture.xml"
            body = data(ROW)
            length = audit.MAX_XML_BYTES - len(body) - 7
            block_size = 1 << 17
            with path.open("wb") as out:
                out.write(body[:-7])
                while length >= block_size:
                    out.write(b"<!--" + b"x" * (block_size - 7) + b"-->")
                    length -= block_size
                out.write(b" " * (length + 7))
                out.write(body[-7:])
            checksum = hashlib.sha256()
            got = audit.rule_summary(audit.streamed_elements(path, checksum))
            self.assertEqual(got, audit.typed_rules(body))
            with path.open("rb") as source:
                self.assertEqual(checksum.hexdigest(), hashlib.file_digest(source, "sha256").hexdigest())
            self.assertEqual(path.stat().st_size, 96 << 20)
            with path.open("ab") as out:
                out.write(b" ")
            with self.assertRaisesRegex(ValueError, "wrong static file size"):
                list(audit.streamed_elements(path, hashlib.sha256()))


    def test_typed_field_changes_are_not_hidden_by_identity(self):
        one, names, fields = audit.typed_rules(data(ROW))
        two, same, _ = audit.typed_rules(data(ROW.replace('value="4"', 'value="5"')))
        self.assertEqual(names, same)
        self.assertEqual(one[0][0], two[0][0])
        self.assertNotEqual(one[0][1], two[0][1])
        self.assertEqual(fields["RandomDropInfo"], 1)

    def test_repeated_keys_remain_visible_in_raw_cases(self):
        rows, _, _ = audit.typed_rules(data(ROW, ROW.replace('value="4"', 'value="5"')))
        self.assertEqual(len(rows), 2)
        self.assertEqual(len({key for key, value in rows}), 1)
        self.assertNotEqual(rows[0][1], rows[1][1])

    def test_unknown_and_ambiguous_field_paths_are_refused(self):
        unknown = ROW.replace("DropRuleName", "OtherName")
        duplicated = ROW.replace('<Rank value="NONE" />', '<Rank value="NONE" /><Rank />')
        for target in (unknown, duplicated):
            with self.assertRaisesRegex(ValueError, "ambiguous XML rule"):
                audit.typed_rules(data(target))

    def test_track_incomplete_and_conflicting_rows_without_passing_strict(self):
        changed = ROW.replace('value="4"', 'value="5"')
        missing = ROW.replace('<Rank value="NONE" />', '')
        text = data(ROW, changed, missing)
        with TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "fixture.xml").write_bytes(text)
            report, names, rules = audit.source(root, "fixture.xml", (), "cn_manifest", {"different-stage"})
            self.assertEqual((report["typed_rules"], report["unkeyed_rows"], report["conflicting_keys"]),
                             (3, 1, 1))
            self.assertEqual(names, {"fixture_key"})
            stage = {"different-stage"}
            self.assertEqual(audit.rule_duplicates(rules, stage)["conflicting_keys"], 0)
            full = {"listed_xml_keys": audit.rule_duplicates(rules, None), "listed_unkeyed_rows": 1,
                    "missing_cn_includes": [], "uncovered_stage_clear_ids": 0}
            self.assertEqual(audit.strict_findings(full), ["duplicate_xml_keys=1", "unkeyed_xml_rows=1"])

    def test_probes_track_identity_cues_without_region_assertion(self):
        identity = "fixture_key"
        blobs = [(sdbm(identity), identity.encode("utf-16-le") + b"\0\0")]
        self.assertEqual(audit.comparisons(blobs, {identity}, "fixture.xml"),
                         {"bare_name_sdbm_hits": 1, "terminated_utf16_name_hits": 1,
                          "include_path_substring_rows": 0})


if __name__ == "__main__":
    unittest.main()
