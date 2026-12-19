"""【模块职责】验证 GV-72 初步恢复严格拒绝已有目录、不匹配编译产品与陈旧日志。
【上游入口与下游输出】用显式独立临时目录生成第一方微小文本，调用与工具一致的入口约束。
【线程模型与不变量】单线程，失败前不改参考输入；这些小型反例不冒充真正整仓冷编。
【安全修改指南（供人类与轻量 AI 阅读）】实际通过应另用 preflight 和预备归档当前两仓。
"""
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

from zenith_cold_inputs import manifest, unpack, write_projection
from zenith_cold_preliminary import ARCHIVE, prep, review


class PreliminaryTrial(unittest.TestCase):
    def test_existing_output_is_not_deleted(self):
        with TemporaryDirectory() as temp:
            base = Path(temp).resolve()
            mark = base / "owner.txt"
            mark.write_bytes(b"stay")
            with self.assertRaises(FileExistsError):
                prep({}, base)
            self.assertEqual(mark.read_bytes(), b"stay")

    def test_experiment_cannot_be_under_either_source(self):
        with TemporaryDirectory() as temp:
            base = Path(temp).resolve()
            child = base / "trial"
            with self.assertRaisesRegex(ValueError, "under a source"):
                prep({"server": base}, child)
            self.assertFalse(child.exists())

    def test_exact_projection_and_independent_extraction(self):
        with TemporaryDirectory() as temp:
            base = Path(temp).resolve()
            src = base / "source.java"
            src.write_bytes(b"final class Owner {}\n")
            files = {"server/source.java": src}
            original = manifest(files)
            archive = base / ARCHIVE
            write_projection(files, archive)
            result = base / "restored"
            unpack(archive, original, result)
            restored = result / "server/source.java"
            self.assertEqual(restored.read_bytes(), src.read_bytes())
            self.assertFalse(restored.samefile(src))

    def test_other_receipt_cannot_convert_a_release_flag(self):
        with TemporaryDirectory() as temp:
            base = Path(temp).resolve()
            (base / "preflight.json").write_text(json.dumps(
                {"kind": "zenith-preliminary-empty-source-v1", "formal_release": True}))
            with self.assertRaisesRegex(ValueError, "not a preliminary"):
                review({}, base)

    def test_archive_copy_cannot_be_the_original_hardlink(self):
        with TemporaryDirectory() as temp:
            base = Path(temp).resolve()
            (base / "cold").mkdir()
            with ZipFile(base / ARCHIVE, "x"):
                pass
            (base / "cold" / ARCHIVE).hardlink_to(base / ARCHIVE)
            (base / "preflight.json").write_text(json.dumps(
                {"kind": "zenith-preliminary-empty-source-v1", "formal_release": False}))
            with self.assertRaisesRegex(ValueError, "reused inode"):
                review({}, base)


if __name__ == "__main__":
    unittest.main()
