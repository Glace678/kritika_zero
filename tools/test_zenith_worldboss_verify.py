# 【模块职责】用内存 SQLite 与最小合成 XML 校验 compare_tables 的正常路径与漂移报错顺序。
# 【上游入口与下游输出】直接调用 zenith_worldboss_verify.compare_tables，不读写磁盘或真实存档。
# 【线程模型与不变量】单测独立创建内存连接并关闭；RewardPerLevel/item 仅遍历查询一次。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 -m unittest tools/test_zenith_worldboss_verify.py 复核。

from contextlib import closing
import sqlite3
import unittest
import xml.etree.ElementTree as ET

import zenith_worldboss_verify as verify


SAMPLE_XML = """
<WorldBossInfo>
  <Schedules>
    <item>
      <key value="MONDAY"/>
      <value>
        <item>
          <StartHourMinute value="(12, 0)"/>
          <PlayTime value="30"/>
          <NeedMembers value="1"/>
        </item>
      </value>
    </item>
  </Schedules>
  <RewardPerLevel>
    <item>
      <Range value="(1, 60)"/>
      <FinishRewardId value="FINISH_1"/>
      <DamageRewards>
        <item>
          <key value="100"/>
          <value value="DMG_1"/>
        </item>
      </DamageRewards>
      <GuildRankRewards>
        <item>
          <key value="1"/>
          <value value="GUILD_1"/>
        </item>
      </GuildRankRewards>
      <PlayerRankRewards>
        <item>
          <ConditionRange value="(1, 1)"/>
          <RewardId value="RANK_1"/>
        </item>
      </PlayerRankRewards>
      <PlayerRankPercentRewards>
        <item>
          <ConditionRange value="(1, 10)"/>
          <RewardId value="PCT_1"/>
        </item>
      </PlayerRankPercentRewards>
    </item>
  </RewardPerLevel>
</WorldBossInfo>
"""


class CountingElement:
    def __init__(self, element):
        self.element = element
        self.calls = []

    def findall(self, path):
        self.calls.append(path)
        return self.element.findall(path)


def create_memory_db():
    sql = sqlite3.connect(":memory:")
    sql.execute(
        "CREATE TABLE ScheduleInfo("
        "row_id INTEGER, src_file TEXT, StartHourMinute TEXT, PlayTime TEXT, NeedMembers TEXT)"
    )
    sql.execute(
        "CREATE TABLE LevelRewardInfo("
        "row_id INTEGER, src_file TEXT, Range TEXT, FinishRewardId TEXT,"
        "DamageRewards_key TEXT, DamageRewards_value TEXT,"
        "GuildRankRewards_key TEXT, GuildRankRewards_value TEXT)"
    )
    sql.execute(
        "CREATE TABLE PlayerRankReward("
        "row_id INTEGER, src_file TEXT, _parent_table TEXT, ConditionRange TEXT, RewardId TEXT)"
    )
    sql.execute(
        "INSERT INTO ScheduleInfo VALUES(1, 'WorldBossInfo_CN.xml', '(12, 0)', '30', '1')"
    )
    sql.execute(
        "INSERT INTO LevelRewardInfo VALUES("
        "1, 'WorldBossInfo_CN.xml', '(1, 60)', 'FINISH_1', '100', 'DMG_1', '1', 'GUILD_1')"
    )
    sql.executemany(
        "INSERT INTO PlayerRankReward VALUES(?, 'WorldBossInfo_CN.xml', 'LevelRewardInfo', ?, ?)",
        [(1, "(1, 1)", "RANK_1"), (2, "(1, 10)", "PCT_1")],
    )
    sql.commit()
    return sql


class CompareTablesTest(unittest.TestCase):
    def test_matching_tables_pass_and_cache_reward_levels(self):
        document = CountingElement(ET.fromstring(SAMPLE_XML))
        with closing(create_memory_db()) as sql:
            result = verify.compare_tables(sql, document)
        self.assertEqual(
            result,
            {
                "schedule": 1,
                "tier_prefix_rows": 1,
                "rank_rows": 2,
                "full_reward_tables_from_xml": True,
                "sql_flattened_prefix_not_full_definition": True,
            },
        )
        self.assertEqual(document.calls.count("RewardPerLevel/item"), 1)

    def test_schedule_drift_raises_first(self):
        document = ET.fromstring(SAMPLE_XML)
        with closing(create_memory_db()) as sql:
            sql.execute("UPDATE ScheduleInfo SET PlayTime='45'")
            sql.execute("UPDATE LevelRewardInfo SET FinishRewardId='OTHER'")
            sql.execute("UPDATE PlayerRankReward SET RewardId='OTHER'")
            with self.assertRaisesRegex(ValueError, "^SQL schedule field drift$"):
                verify.compare_tables(sql, document)

    def test_reward_prefix_drift_raises_before_rank_drift(self):
        document = ET.fromstring(SAMPLE_XML)
        with closing(create_memory_db()) as sql:
            sql.execute("UPDATE LevelRewardInfo SET FinishRewardId='OTHER'")
            sql.execute("UPDATE PlayerRankReward SET RewardId='OTHER'")
            with self.assertRaisesRegex(ValueError, "^SQL reward prefix drift$"):
                verify.compare_tables(sql, document)

    def test_rank_percent_drift_raises(self):
        document = ET.fromstring(SAMPLE_XML)
        with closing(create_memory_db()) as sql:
            sql.execute("UPDATE PlayerRankReward SET RewardId='OTHER' WHERE row_id=2")
            with self.assertRaisesRegex(ValueError, "^SQL rank/percent rows drift$"):
                verify.compare_tables(sql, document)


if __name__ == "__main__":
    unittest.main()
