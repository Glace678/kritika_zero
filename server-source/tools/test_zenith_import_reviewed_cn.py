# 【模块职责】覆盖经审阅 XML 视图的局部变换和错误输入拒绝，不读取任何商业资源。
# 【上游入口与下游输出】纯内存合成文本进入离线导入工具；真正的整库导入由独立 JVM 另行验证。
# 【线程模型与不变量】每项测试独立，无源目录写入，不创建服务实例，不接触玩家数据库。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增兼容路径应同步补正例和错误位置、变更字节反证。
import unittest

import zenith_import_reviewed_cn as reviewed


class ReviewedViewTests(unittest.TestCase):
    def test_only_reviewed_value(self):
        original = '<allm><Caution value="a<br />b" /></allm>'
        expected = '<allm><Caution value="a&lt;br />b" /></allm>'
        self.assertEqual(reviewed.escape_break_values(original, ("Caution", "<br />", 1)), expected)

    def test_wrong_value_or_role_is_rejected(self):
        rule = ("Caution", "<br />", 1)
        for text in (
            '<Warning value="a<br />b" />',
            '<Caution href="a<br />b" />',
            '<Caution value="a<br />b<br />c" />',
            '<Caution value="a<br />b<x>c" />',
            '<Caution value="a<br />b" /><Warning value="x<br />y" />',
        ):
            with self.subTest(text=text), self.assertRaises(ValueError):
                reviewed.escape_break_values(text, rule)

    def test_declaration_preserves_comment_order(self):
        header = '<?xml version="1.0" encoding="utf-8"?>'
        prefix = '<!-- first -->\n<!-- second -->\n'
        body = '\n<allm />'
        self.assertEqual(reviewed.move_declaration(prefix + header + body), header + prefix + body)

    def test_declaration_refuses_non_comment_prefix(self):
        with self.assertRaises(ValueError):
            reviewed.move_declaration('<x /><?xml version="1.0"?><allm />')

    def test_different_source_fails_before_quarantine(self):
        with self.assertRaisesRegex(ValueError, "different bytes"):
            reviewed.reviewed_view(reviewed.ENCHANT, b"<allm />", None)

    def test_guide_declaration_follows_actual_encoding(self):
        raw = '<?xml version="1.0" encoding="utf-16"?><allm />'
        self.assertEqual(reviewed.correct_guide_declaration(raw, "utf-8"), raw.replace("utf-16", "utf-8"))
        with self.assertRaisesRegex(ValueError, "declaration"):
            reviewed.correct_guide_declaration(raw, "utf-16-le")

    def test_strict_font_input_bom(self):
        raw = b"\xff\xfe" + "test".encode("utf-16-le")
        self.assertEqual(reviewed.encoding(raw), ("utf-16-le", b"\xff\xfe", "test"))
        with self.assertRaisesRegex(ValueError, "BOM"):
            reviewed.encoding(b"test")


if __name__ == "__main__":
    unittest.main()
