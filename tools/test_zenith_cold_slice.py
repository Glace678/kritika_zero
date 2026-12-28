"""【模块职责】检验 EO-13 半边、方向和有向体积的独立实现不接受缺口。
【上游入口与下游输出】unittest 使用原创四面体、删面和反向，不运行任何二进制证物。
【线程模型与不变量】拓扑使用严格索引，有向体积使用二进有理数，不按容差合点。
【安全修改指南】不得放宽边计数或从原生自报体积构造独立期望。
"""
from fractions import Fraction
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from zenith_camera_witness_verify import normalized
import zenith_cold_book as book
import zenith_cold_decision_clip as decision_clip
import zenith_cold_duel_gv56 as duel_gv56
import zenith_cold_duel_gv57 as duel_gv57
import zenith_cold_slice as cold_slice
from zenith_cold_slice import edges, serial, volume
from zenith_stock_rollback import seal


class SliceProof(unittest.TestCase):
    def setUp(self):
        self.positions = [[0., 0., 0.], [1., 0., 0.], [0., 1., 0.], [0., 0., 1.]]
        self.faces = [[0, 2, 1], [0, 1, 3], [0, 3, 2], [1, 2, 3]]

    def test_exact_oriented_tetrahedra(self):
        self.assertEqual(edges(self.faces), 12)
        self.assertEqual(volume(self.positions, self.faces), Fraction(1, 6))
        backwards = [f[::-1] for f in self.faces]
        self.assertEqual(edges(backwards), 12)
        self.assertEqual(volume(self.positions, backwards), Fraction(-1, 6))

    def test_missing_and_reversed_single_face(self):
        for broken in (self.faces[:-1], self.faces[:-1] + [self.faces[-1][::-1]]):
            with self.assertRaisesRegex(ValueError, "halfedge"):
                edges(broken)

    def test_serial_forks(self):
        challenge = "01" * 32
        signatures = {serial(challenge, i, j) for i in range(3) for j in range(40)}
        self.assertEqual(len(signatures), 120)


class ChallengePayloadProof(unittest.TestCase):
    def setUp(self):
        self.records = {key: {"sha256": f"sha-{key}"} for key in book.ALL}
        self.context = SimpleNamespace(
            source={"server": "srv-1", "client": "cli-1"},
            proof={
                decision_clip.COLD_FILES[0]: "proof-cold",
                duel_gv56.NATIVE_FILES[0]: "proof-cold",
                duel_gv57.NATIVE_FILES[0]: "proof-cold",
                cold_slice.BUILD: "proof-cold",
            },
            read=lambda idx: self.records if idx == "clean/requirements.json" else {},
        )

    def test_four_modules_match_inline_digest(self):
        cases = (
            (decision_clip.challenge_for, decision_clip.CODE, decision_clip.COLD_FILES[0],
             "zenith-gv120-decision-clip-v1"),
            (duel_gv56.challenge_for, duel_gv56.CODE, duel_gv56.NATIVE_FILES[0],
             "zenith-gv56-local-window-v1"),
            (duel_gv57.challenge_for, duel_gv57.CODE, duel_gv57.NATIVE_FILES[0],
             "zenith-gv57-local-correction-v1"),
            (cold_slice.challenge, cold_slice.CODE, cold_slice.BUILD, "zenith-slice-v1"),
        )
        with patch.dict(book.EDITIONS, {"synthetic": seal(self.records)}):
            for fn, code, cold_key, purpose in cases:
                expected = normalized({
                    "purpose": purpose,
                    "source": self.context.source,
                    "cold": self.context.proof[cold_key],
                    "contract": self.records[code]["sha256"],
                })
                self.assertEqual(fn(self.context), expected)

    def test_challenge_payload_enforces_authentic(self):
        with self.assertRaisesRegex(ValueError, "approved contract"):
            book.challenge_payload(
                self.context, cold_slice.INDEX, cold_slice.CODE, cold_slice.BUILD, "zenith-slice-v1",
            )


if __name__ == "__main__":
    unittest.main()
