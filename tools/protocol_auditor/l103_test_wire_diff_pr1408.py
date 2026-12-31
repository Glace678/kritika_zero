# 【模块职责】验证 l103_c2s_wire_diff_pr1408.py 的实仓召回、零误报与合成缺陷集指标（召回率 100%、误报率 <= 2%）。
# 【上游入口与下游输出】通过 python3 -m unittest discover -s tools/protocol_auditor -p "l103_test_*.py" -v 执行并断言全部契约。
# 【线程模型与不变量】只读实仓 server-source/src/main/java，合成样本写入临时目录并在用例结束自动清理。
# 【安全修改指南】新增规则或调整阈值时同步补充正反合成样本，禁止放宽实仓基线断言。

from __future__ import annotations

import json
from pathlib import Path
import sys
import tempfile
import unittest

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parent.parent
JAVA_ROOT = REPO_ROOT / "server-source" / "src" / "main" / "java"

if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l103_c2s_wire_diff_pr1408 as auditor
from l103_wire_rules import (
    RULE_P0_BOUNDS,
    RULE_P0_OOM,
    RULE_P2_TRAILING,
    scan_trailing_bytes,
    scan_unbounded_containers,
    scan_unchecked_bounds,
)


def _wrap_java_class(class_name: str, method_sig: str, body_lines: list[str]) -> str:
    indented = "\n".join(f"    {line}" for line in body_lines)
    return f"class {class_name} {{\n  {method_sig} {{\n{indented}\n  }}\n}}\n"


def _positive_oom_samples() -> list[tuple[str, str]]:
    return [
        (
            "org/jfzr/feature/BadListU32.java",
            _wrap_java_class(
                "BadListU32",
                "static void f(PacketReader r)",
                ["int n = (int) r.u32();", "var a = new ArrayList<>(n);"],
            ),
        ),
        (
            "org/jfzr/feature/BadLinkedMapU32.java",
            _wrap_java_class(
                "BadLinkedMapU32",
                "static void f(PacketReader r)",
                ["int n = (int) r.u32();", "var m = new LinkedHashMap<>(n);"],
            ),
        ),
        (
            "org/jfzr/feature/BadHashMapU16.java",
            _wrap_java_class(
                "BadHashMapU16",
                "static void f(PacketReader r)",
                ["int n = r.u16();", "var m = new HashMap<>(n);"],
            ),
        ),
        (
            "org/jfzr/feature/BadBytesI32.java",
            _wrap_java_class(
                "BadBytesI32",
                "static byte[] f(PacketReader r)",
                ["int n = r.i32();", "return new byte[n];"],
            ),
        ),
        (
            "org/jfzr/feature/BadInline.java",
            _wrap_java_class(
                "BadInline",
                "static void f(PacketReader r)",
                ["var a = new ArrayList<>((int) r.u32());"],
            ),
        ),
    ]


def _positive_bounds_samples() -> list[tuple[str, str]]:
    return [
        (
            "org/jfzr/feature/BadIntAt.java",
            _wrap_java_class(
                "BadIntAt",
                "static int readIntAt(byte[] body, int off)",
                [
                    "return (body[off] & 0xFF)",
                    "    | ((body[off + 1] & 0xFF) << 8)",
                    "    | ((body[off + 2] & 0xFF) << 16)",
                    "    | ((body[off + 3] & 0xFF) << 24);",
                ],
            ),
        ),
        (
            "org/jfzr/feature/BadLongAt.java",
            _wrap_java_class(
                "BadLongAt",
                "static long readLongAt(byte[] body, int off)",
                [
                    "long lo = readIntAt(body, off);",
                    "long hi = readIntAt(body, off + 4);",
                    "return lo | (hi << 32);",
                ],
            ),
        ),
        (
            "org/jfzr/feature/BadU16.java",
            _wrap_java_class(
                "BadU16",
                "static int readU16(byte[] body, int off)",
                ["return (body[off] & 0xFF) | ((body[off + 1] & 0xFF) << 8);"],
            ),
        ),
        (
            "org/jfzr/feature/BadMissingNeg.java",
            _wrap_java_class(
                "BadMissingNeg",
                "static int readIntAt(byte[] b, int off)",
                [
                    "if (b == null || off + 4 > b.length) return 0;",
                    "return (b[off] & 0xFF) | ((b[off + 3] & 0xFF) << 24);",
                ],
            ),
        ),
    ]


def _positive_trailing_samples() -> list[tuple[str, str]]:
    return [
        (
            f"org/jfzr/feature/BadTrailing{idx}.java",
            _wrap_java_class(
                f"BadTrailing{idx}",
                "static int parse(byte[] body)",
                ["PacketReader r = new PacketReader(body);", "return (int) r.u32();"],
            ),
        )
        for idx in range(4)
    ]


def _negative_safe_samples() -> list[tuple[str, str]]:
    samples: list[tuple[str, str]] = []
    oom_guards = [
        ["int n = validateElementCount(r.u32(), r.remaining(), 4);", "var a = new ArrayList<>(n);"],
        ["int n = P12ItemWireHelper.readContainerSize(r, \"X\", 1);", "var a = new ArrayList<>(n);"],
        ["int n = (int) r.u32();", "if (n < 0 || n > MAX_ITEMS) throw new IllegalArgumentException();", "var a = new ArrayList<>(n);"],
        ["int n = (int) r.u32();", "if (n < 0 || n * 4 > r.remaining()) throw new IllegalArgumentException();", "var m = new LinkedHashMap<>(n);"],
        ["int n = r.u16();", "if (n > 1024) return;", "var m = new HashMap<>(n);"],
        ["int n = r.i32();", "if (n < 0 || n > r.remaining()) return;", "byte[] b = new byte[n];"],
        ["int n = (int) r.u32();", "var a = new ArrayList<>(Math.min(n, 64));"],
    ]
    for idx, stmts in enumerate(oom_guards):
        lines = ["PacketReader r = new PacketReader(raw);"] + stmts + ["if (r.remaining() != 0) throw new IllegalArgumentException();"]
        samples.append(
            (
                f"org/jfzr/feature/SafeOom{idx}.java",
                _wrap_java_class(f"SafeOom{idx}", "static void f(byte[] raw)", lines),
            )
        )
    bounds_guards = [
        ["if (b == null || off < 0 || off + 4 > b.length) return 0;", "return (b[off] & 0xFF) | ((b[off + 3] & 0xFF) << 24);"],
        ["return b != null && off >= 0 && off + 4 <= b.length ? (b[off] & 0xFF) | ((b[off + 3] & 0xFF) << 24) : -1;"],
        ["Objects.checkFromIndexSize(off, 4, b.length);", "return (b[off] & 0xFF) | ((b[off + 3] & 0xFF) << 24);"],
        ["if (b == null || off < 0 || off + 2 > b.length) return 0;", "return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);"],
        ["if (b == null || off < 0 || off + 8 > b.length) return 0L;", "return readIntAt(b, off) | ((long) readIntAt(b, off + 4) << 32);"],
    ]
    for idx, stmts in enumerate(bounds_guards):
        samples.append(
            (
                f"org/jfzr/feature/SafeBounds{idx}.java",
                _wrap_java_class(f"SafeBounds{idx}", "static long readVal(byte[] b, int off)", stmts),
            )
        )
    for idx in range(40):
        check = "if (r.remaining() != 0) throw new IllegalArgumentException();"
        if idx % 3 == 1:
            check = "if (r.remaining() == 0) return;"
        elif idx % 3 == 2:
            check = "expectZeroRemaining(r, 1);"
        samples.append(
            (
                f"org/jfzr/game/SafeTrail{idx}.java",
                _wrap_java_class(
                    f"SafeTrail{idx}",
                    "static void parse(byte[] body)",
                    ["PacketReader r = new PacketReader(body);", "r.u32();", check],
                ),
            )
        )
    return samples


class LiveRepoAuditTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.files_scanned, cls.findings = auditor.audit_directory(JAVA_ROOT)

    def test_p0_oom_exact_four_targets(self) -> None:
        oom = [f for f in self.findings if f.rule_id == RULE_P0_OOM]
        hits = sorted((f.file, f.line) for f in oom)
        expected = sorted(
            [
                ("org/jfzr/pvp/arena/PvpWirePayloads.java", 86),
                ("org/jfzr/pvp/arena/PvpWirePayloads.java", 174),
                ("org/jfzr/pvp/arena/PvpWirePayloads.java", 197),
                ("org/jfzr/pvp/PvpMatchViews.java", 1381),
            ]
        )
        self.assertEqual(hits, expected)
        for item in oom:
            self.assertIn("FF FF FF 7F", item.repro_hex)

    def test_p0_bounds_targets(self) -> None:
        bounds = [f for f in self.findings if f.rule_id == RULE_P0_BOUNDS]
        by_key = {(f.file, f.symbol): f for f in bounds}
        p12 = by_key.get(("org/jfzr/feature/P12WireDecoders.java", "readIntAt"))
        self.assertIsNotNone(p12)
        self.assertEqual((p12.line, p12.end_line), (13, 18))
        self.assertEqual(p12.repro_hex, "01 02")
        self.assertIn(("org/jfzr/feature/P12FriendMentorService.java", "readLongAt"), by_key)
        self.assertIn(("org/jfzr/feature/StagePracticeHandlers.java", "readLongAt"), by_key)
        self.assertNotIn(("org/jfzr/protocol/PlayerManagement.java", "u32At"), by_key)
        self.assertNotIn(("org/jfzr/handler/StageSectorRouter.java", "readGateName"), by_key)

    def test_p2_trailing_exact_39_business_files(self) -> None:
        trailing = [f for f in self.findings if f.rule_id == RULE_P2_TRAILING]
        self.assertEqual(len(trailing), 39)

    def test_zero_false_positives_on_safe_reference_files(self) -> None:
        flagged_files = {f.file for f in self.findings}
        self.assertNotIn("org/jfzr/protocol/P12ValueFields.java", flagged_files)
        self.assertNotIn("org/jfzr/protocol/ConditionalEffectMessages.java", flagged_files)
        oom_files = {f.file for f in self.findings if f.rule_id == RULE_P0_OOM}
        self.assertNotIn("org/jfzr/pvp/GuildCompetitionWire.java", oom_files)


class SyntheticBenchmarkTest(unittest.TestCase):
    def test_recall_100_and_false_positive_rate_le_2_percent(self) -> None:
        pos_oom = _positive_oom_samples()
        pos_bounds = _positive_bounds_samples()
        pos_trailing = _positive_trailing_samples()
        tp = 0
        total_pos = len(pos_oom) + len(pos_bounds) + len(pos_trailing)
        for path, code in pos_oom:
            if any(f.rule_id == RULE_P0_OOM for f in scan_unbounded_containers(path, code)):
                tp += 1
        for path, code in pos_bounds:
            if any(f.rule_id == RULE_P0_BOUNDS for f in scan_unchecked_bounds(path, code)):
                tp += 1
        for path, code in pos_trailing:
            if any(f.rule_id == RULE_P2_TRAILING for f in scan_trailing_bytes(path, code)):
                tp += 1
        recall = tp / total_pos
        self.assertEqual(recall, 1.0)

        negatives = _negative_safe_samples()
        fp = 0
        for path, code in negatives:
            hits = (
                scan_unbounded_containers(path, code)
                + scan_unchecked_bounds(path, code)
                + scan_trailing_bytes(path, code)
            )
            if hits:
                fp += 1
        fp_rate = fp / len(negatives)
        self.assertLessEqual(fp_rate, 0.02)
        self.assertEqual(fp, 0)


class CliReportTest(unittest.TestCase):
    def test_cli_fail_on_p0_and_report_outputs(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "src"
            bad_file = root / "org" / "jfzr" / "feature" / "SampleDecoder.java"
            bad_file.parent.mkdir(parents=True, exist_ok=True)
            bad_file.write_text(
                "class SampleDecoder {\n"
                "  static void decode(byte[] body) {\n"
                "    PacketReader r = new PacketReader(body);\n"
                "    int count = (int) r.u32();\n"
                "    var items = new ArrayList<>(count);\n"
                "  }\n"
                "  static int readIntAt(byte[] body, int offset) {\n"
                "    return (body[offset] & 0xFF) | ((body[offset + 3] & 0xFF) << 24);\n"
                "  }\n"
                "}\n",
                encoding="utf-8",
            )
            json_out = Path(tmp) / "report.json"
            md_out = Path(tmp) / "report.md"
            rc = auditor.main(
                [
                    "--source-root",
                    str(root),
                    "--json-out",
                    str(json_out),
                    "--md-out",
                    str(md_out),
                    "--fail-on-p0",
                ]
            )
            self.assertEqual(rc, 1)
            data = json.loads(json_out.read_text(encoding="utf-8"))
            self.assertEqual(data["gate_status"], "FAIL")
            self.assertEqual(data["summary"]["p0_unbounded_container_oom"], 1)
            self.assertEqual(data["summary"]["p0_unchecked_bounds"], 1)
            self.assertEqual(data["summary"]["p2_unconsumed_trailing_bytes"], 1)
            md_text = md_out.read_text(encoding="utf-8")
            self.assertIn("P0 截断崩溃/OOM", md_text)
            self.assertIn("P2 未消费尾字节", md_text)
            self.assertIn("00 00 00 00 FF FF FF 7F", md_text)
            self.assertIn("01 02", md_text)

    def test_cli_pass_on_clean_file(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "src"
            clean_file = root / "org" / "jfzr" / "feature" / "CleanDecoder.java"
            clean_file.parent.mkdir(parents=True, exist_ok=True)
            clean_file.write_text(
                "class CleanDecoder {\n"
                "  static void decode(byte[] body) {\n"
                "    PacketReader r = new PacketReader(body);\n"
                "    int count = validateElementCount(r.u32(), r.remaining(), 4);\n"
                "    var items = new ArrayList<>(count);\n"
                "    if (r.remaining() != 0) throw new IllegalArgumentException();\n"
                "  }\n"
                "}\n",
                encoding="utf-8",
            )
            rc = auditor.main(["--source-root", str(root), "--fail-on-p0"])
            self.assertEqual(rc, 0)


if __name__ == "__main__":
    unittest.main()
