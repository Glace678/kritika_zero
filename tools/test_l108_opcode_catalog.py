# 【模块职责】验证 L108 多源方向感知目录与流量画像仪的覆盖率、碰撞消歧、源码映射与降级行为。
# 【上游入口与下游输出】由 unittest 执行，只读校验 server-source/src/main/resources 真实数据与临时目录夹具。
# 【线程模型与不变量】所有测试只读访问仓库资源文件，零写盘修改存量 CSV/TSV 或 Java 源码。
# 【安全修改指南】运行 python3 -m unittest discover -s tools -p "test_l108_*.py" -v 验证。

from __future__ import annotations

import json
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

from l108_opcode_catalog import (
    BUILTIN_HOT_OPCODES,
    EVENT_CONFIG_SRC,
    FRAME_CODEC_SRC,
    MONSTER_OUTBOX_SRC,
    ROLE_PARTIAL_SRC,
    SOURCE_BUILTIN_HOT,
    SOURCE_FRAME_SCHEDULE,
    SOURCE_OPCODES_CSV,
    SOURCE_P12_S2C,
    SOURCE_P12_WIRE,
    VILLAGE_STREAM_SRC,
    OpcodeCatalog,
    default_resources_dir,
)
from l108_traffic_profiler import FrameRecord, load_frames, main, profile_frames, render_markdown_report


def _read_schedule_opcodes(resources_dir: Path) -> set[int]:
    opcodes: set[int] = set()
    with (resources_dir / SOURCE_FRAME_SCHEDULE).open(encoding="utf-8") as handle:
        for line in handle:
            text = line.strip()
            if not text or text.startswith("#"):
                continue
            opcodes.add(int(text.split("\t")[1]))
    return opcodes


class TestL108OpcodeCatalog(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.resources_dir = default_resources_dir()
        cls.catalog = OpcodeCatalog(resources_dir=cls.resources_dir)

    def test_all_five_sources_loaded(self) -> None:
        self.assertEqual(
            self.catalog.catalog_sources_loaded,
            [
                SOURCE_OPCODES_CSV,
                SOURCE_FRAME_SCHEDULE,
                SOURCE_P12_S2C,
                SOURCE_P12_WIRE,
                SOURCE_BUILTIN_HOT,
            ],
        )
        self.assertEqual(self.catalog.catalog_sources_missing, [])
        self.assertEqual(len(self.catalog.unique_opcodes), 1819)

    def test_active_hot_opcode_union_100_percent_coverage(self) -> None:
        schedule_ops = _read_schedule_opcodes(self.resources_dir)
        hardcoded_ops = {item[0] for item in BUILTIN_HOT_OPCODES}
        active_union = schedule_ops | hardcoded_ops

        self.assertEqual(len(schedule_ops), 140)
        self.assertEqual(len(hardcoded_ops), 5)
        self.assertEqual(len(active_union), 144)

        resolved = [op for op in active_union if self.catalog.lookup(op, "S2C") is not None]
        coverage = (len(resolved) / len(active_union)) * 100.0
        self.assertEqual(len(resolved), 144)
        self.assertEqual(coverage, 100.0)

    def test_cross_direction_collisions_disambiguated_by_direction(self) -> None:
        cases = (
            (0x021F, ("StageSystem", "LicenseSet"), ("GuildSystem", "ReceiveSiegeReward")),
            (0x4719, ("ActorSystem", "DpsStageInfosChange"), ("DailyTodoSystem", "RequestResetDailyTodo")),
            (0x584E, ("InventorySystem", "ItemLockStateChangeList"), ("StageSystem", "JoinTestVillage")),
            (0x5C9F, ("ActionSystem", "RollDice"), ("SessionSystem", "UpdatePlayerOption")),
            (0x729D, ("TradeSystem", "PutGold"), ("ActionSystem", "SetSkillInfiniteMode")),
            (0x82C2, ("StageSystem", "AdditionalNpcPopFailed"), ("StageSystem", "GetChaosTowerRandomBuff")),
            (0xB1CA, ("SubMissionSystem", "OnActiveSubMissionChange"), ("MarketSystem", "RequestBuyProductInfo")),
            (0xBA74, ("StageSystem", "StageReward"), ("GuildSystem", "GetSiegeOwners")),
        )
        for op, expected_s2c, expected_c2s in cases:
            s2c = self.catalog.lookup(op, "S2C")
            c2s = self.catalog.lookup(op, "C2S")
            self.assertIsNotNone(s2c)
            self.assertIsNotNone(c2s)
            assert s2c is not None and c2s is not None
            self.assertEqual((s2c.system, s2c.name), expected_s2c)
            self.assertEqual((c2s.system, c2s.name), expected_c2s)
            self.assertEqual(s2c.ambiguous_candidates, ())
            self.assertEqual(c2s.ambiguous_candidates, ())

            fallback = self.catalog.lookup(op, None)
            self.assertIsNotNone(fallback)
            assert fallback is not None
            self.assertEqual(fallback.resolved_via, "directionless_fallback")
            self.assertEqual(len(fallback.ambiguous_candidates), 2)

    def test_same_direction_collisions_preserve_all_candidates(self) -> None:
        cases = (
            (0x3DD6, "S2C", {"BreakMentorAgreeRequest", "SetLeader"}),
            (0x06D8, "C2S", {"RequestPlayingAttendRoulette", "BestFriendRequestCancel"}),
            (0x4498, "C2S", {"UseSoulStone", "RequestProductList"}),
            (0x498A, "S2C", {"RequestBillingFail", "SetSelectedSellItemsToFixedNpc"}),
            (0x6E21, "S2C", {"CreatePartyResult", "RequestStartRaid"}),
        )
        for op, direction, expected_names in cases:
            entry = self.catalog.lookup(op, direction)
            self.assertIsNotNone(entry)
            assert entry is not None
            self.assertTrue(len(entry.ambiguous_candidates) >= 2)
            cand_names = {c.name for c in entry.ambiguous_candidates}
            self.assertEqual(cand_names, expected_names)

    def test_hotspot_source_location_mappings(self) -> None:
        pos_batch = self.catalog.lookup(0x0F20, "S2C")
        pos_sync = self.catalog.lookup(0xA8B2, "S2C")
        dir_sync = self.catalog.lookup(0x1379, "S2C")
        act_sync = self.catalog.lookup(0x66DC, "S2C")
        heartbeat = self.catalog.lookup(0x0237, "C2S")
        partial_inv = self.catalog.lookup(0xF624, "S2C")
        event_infos = self.catalog.lookup(0x6C70, "S2C")

        assert pos_batch and pos_sync and dir_sync and act_sync and heartbeat and partial_inv and event_infos
        self.assertIn("OP_POSITION_BATCH", pos_batch.aliases)
        self.assertEqual(pos_batch.source_locations, (VILLAGE_STREAM_SRC,))
        self.assertEqual(pos_sync.source_locations, (VILLAGE_STREAM_SRC,))
        self.assertEqual(dir_sync.source_locations, (VILLAGE_STREAM_SRC,))
        self.assertEqual(act_sync.source_locations, (VILLAGE_STREAM_SRC, MONSTER_OUTBOX_SRC))
        self.assertEqual(heartbeat.source_locations, (FRAME_CODEC_SRC,))
        self.assertEqual(partial_inv.name, "PartialListPlayersInventories")
        self.assertEqual(partial_inv.source_locations, (ROLE_PARTIAL_SRC,))
        self.assertEqual(event_infos.system, "EventSystem")
        self.assertEqual(event_infos.name, "SetEventInfos")
        self.assertEqual(event_infos.source_locations, (EVENT_CONFIG_SRC,))

    def test_login_batch_json_full_attribution(self) -> None:
        login_batch_path = self.resources_dir / "login_batch.json"
        frames = load_frames(login_batch_path, default_direction="S2C")
        report = profile_frames(frames, catalog=self.catalog, top_n=20)

        self.assertEqual(report["summary"]["total_frames"], 17)
        self.assertEqual(report["summary"]["unknown_frames"], 0)
        self.assertEqual(report["summary"]["frame_coverage_pct"], 100.0)

        by_hex = {row["opcode_hex"]: row for row in report["top_opcodes"]}
        self.assertIn("0x6C70", by_hex)
        row_6c70 = by_hex["0x6C70"]
        self.assertEqual(row_6c70["system"], "EventSystem")
        self.assertEqual(row_6c70["name"], "SetEventInfos")
        self.assertIn(EVENT_CONFIG_SRC, row_6c70["source_locations"])

    def test_degraded_mode_with_missing_optional_files(self) -> None:
        with tempfile.TemporaryDirectory() as tmpdir:
            tmp_path = Path(tmpdir)
            empty_catalog = OpcodeCatalog(resources_dir=tmp_path)
            self.assertEqual(empty_catalog.catalog_sources_loaded, [SOURCE_BUILTIN_HOT])
            self.assertEqual(
                empty_catalog.catalog_sources_missing,
                [SOURCE_OPCODES_CSV, SOURCE_FRAME_SCHEDULE, SOURCE_P12_S2C, SOURCE_P12_WIRE],
            )
            entry_batch = empty_catalog.lookup(0x0F20, "S2C")
            self.assertIsNotNone(entry_batch)
            assert entry_batch is not None
            self.assertEqual(entry_batch.name, "OP_POSITION_BATCH")
            self.assertEqual(entry_batch.source_locations, (VILLAGE_STREAM_SRC,))

            shutil.copy(self.resources_dir / SOURCE_OPCODES_CSV, tmp_path / SOURCE_OPCODES_CSV)
            partial_catalog = OpcodeCatalog(resources_dir=tmp_path)
            self.assertEqual(
                partial_catalog.catalog_sources_loaded,
                [SOURCE_OPCODES_CSV, SOURCE_BUILTIN_HOT],
            )
            self.assertEqual(
                partial_catalog.catalog_sources_missing,
                [SOURCE_FRAME_SCHEDULE, SOURCE_P12_S2C, SOURCE_P12_WIRE],
            )

    def test_profiler_cli_and_mixed_collision_report(self) -> None:
        mixed_frames = [
            FrameRecord(opcode=0xF624, direction="S2C", byte_length=4096),
            FrameRecord(opcode=0x0F20, direction="S2C", byte_length=2048),
            FrameRecord(opcode=0x66DC, direction="S2C", byte_length=1536),
            FrameRecord(opcode=0x6C70, direction="S2C", byte_length=11620),
            FrameRecord(opcode=0x021F, direction="S2C", byte_length=256),
            FrameRecord(opcode=0x021F, direction="C2S", byte_length=128),
            FrameRecord(opcode=0x3DD6, direction="S2C", byte_length=512),
        ]
        report = profile_frames(mixed_frames, catalog=self.catalog, top_n=20)
        self.assertEqual(report["summary"]["unknown_frames"], 0)
        self.assertEqual(len(report["collision_hits"]), 1)
        self.assertEqual(report["collision_hits"][0]["opcode_hex"], "0x3DD6")

        md_text = render_markdown_report(report)
        self.assertIn("PartialListPlayersInventories", md_text)
        self.assertIn("OP_POSITION_BATCH", md_text)
        self.assertIn("OP_ACTION_SYNC", md_text)
        self.assertIn("EventSystem::SetEventInfos", md_text)
        self.assertIn("StageSystem::LicenseSet", md_text)
        self.assertIn("GuildSystem::ReceiveSiegeReward", md_text)
        self.assertIn("PartySystem::SetLeader", md_text)

        with tempfile.TemporaryDirectory() as tmpdir:
            json_out = Path(tmpdir) / "report.json"
            md_out = Path(tmpdir) / "report.md"
            rc = main(
                [
                    "--input",
                    str(self.resources_dir / "login_batch.json"),
                    "--resources-dir",
                    str(self.resources_dir),
                    "--json-out",
                    str(json_out),
                    "--md-out",
                    str(md_out),
                ]
            )
            self.assertEqual(rc, 0)
            parsed = json.loads(json_out.read_text(encoding="utf-8"))
            self.assertEqual(parsed["summary"]["frame_coverage_pct"], 100.0)
            self.assertIn("EventConfigurationCodec.java", md_out.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
