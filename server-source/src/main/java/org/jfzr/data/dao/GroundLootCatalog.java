// 【模块职责】读取已知的 NPC、关卡与所有者在当前区域的地面掉落。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jfzr.data.StaticSdbTables;

final class GroundLootCatalog {
  static List<MonsterLootDao.Ground> ground(MonsterLootDao owner,
      long character, String run, String sector) {
    if (run == null || sector == null) {
      return List.of();
    }
    try (Connection connection = owner.db.open()) {
      return currentGround(connection, character, run, sector);
    } catch (Exception failure) {
      throw new IllegalStateException("Restore current-sector ground loot failed", failure);
    }
  }

  private static List<MonsterLootDao.Ground> currentGround(
      Connection connection, long character, String run, String sector) throws Exception {
    String lookup = "SELECT id FROM monster_ground_loot WHERE character_id=? AND run_id=? "
        + "AND sector_id=? AND state='GROUND' ORDER BY id";
    try (var query = connection.prepareStatement(lookup)) {
      query.setLong(1, character);
      query.setString(2, run);
      query.setString(3, sector);
      var selected = new ArrayList<MonsterLootDao.Ground>();
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          selected.add(load(connection, rows.getLong(1)));
        }
      }
      return List.copyOf(selected);
    }
  }

  static QuestRulesDao.Value npcDefinition(Connection connection, String npcDefinitionKey)
      throws Exception {
    return npcDefinition(connection, npcDefinitionKey, new LinkedHashSet<>());
  }

  static QuestRulesDao.Value npcDefinition(
      Connection connection, String npcDefinitionKey, Set<String> members) throws Exception {
    if (!(members.add(npcDefinitionKey) && members.size() <= 32)) {
      throw new IllegalArgumentException(
          "Cyclic or excessive named NPC inheritance: " + npcDefinitionKey);
    }

    QuestRulesDao.Value currentValue =
        MonsterLootEquipment.definition(connection, "monster_loot_npc_definition", "npc_id", npcDefinitionKey);
    if (!currentValue.empty() || !StaticSdbTables.contains(connection, "NamedNpc")) {
      return currentValue;
    }

    try (PreparedStatement findNamedNpc =
        connection.prepareStatement(
            "SELECT BaseNpcId,Rank,Ignorable FROM NamedNpc WHERE Id=? ORDER BY row_id LIMIT 1")) {
      findNamedNpc.setString(1, npcDefinitionKey);

      try (ResultSet rows = findNamedNpc.executeQuery()) {
        if (!rows.next()) {
          return QuestRulesDao.EMPTY;
        }
        return mapNamedNpcDefinition(connection, npcDefinitionKey, members, rows);
      }
    }
  }

  static MonsterLootDao.Ground load(Connection connection, long loadId) throws Exception {
    MonsterLootDao.Ground currentGround;
    try (PreparedStatement findMonsterGroundLoot =
        connection.prepareStatement("SELECT * FROM monster_ground_loot WHERE id=?")) {
      findMonsterGroundLoot.setLong(1, loadId);

      try (ResultSet rows = findMonsterGroundLoot.executeQuery()) {
        if (!rows.next()) {
          return null;
        }

        TreeMap sortedLookup = readGroundLootStatus(connection, loadId);

        currentGround =
            new MonsterLootDao.Ground(
                loadId,
                rows.getLong("character_id"),
                rows.getString("run_id"),
                rows.getString("sector_id"),
                rows.getInt("npc_serial"),
                new MonsterLootDao.Item(
                    rows.getString("item_id"),
                    rows.getInt("quantity"),
                    rows.getLong("gold"),
                    rows.getString("grade"),
                    Map.copyOf(sortedLookup),
                    rows.getInt("enhance_level")),
                rows.getFloat("x"),
                rows.getFloat("y"),
                rows.getFloat("z"),
                rows.getInt("npc_rank"),
                rows.getString("state"));
      }
    }

    return currentGround;
  }

  static TreeMap readGroundLootStatus(Connection connection, long loadId) throws Exception {
    TreeMap sortedLookup = new TreeMap();

    try (PreparedStatement findMonsterGroundStatus =
        connection.prepareStatement(
            "SELECT status_key,value FROM monster_ground_status WHERE loot_id=?")) {
      findMonsterGroundStatus.setLong(1, loadId);

      try (ResultSet currentRows = findMonsterGroundStatus.executeQuery()) {
        while (currentRows.next()) {
          sortedLookup.put(currentRows.getString(1), currentRows.getDouble(2));
        }
      }
    }
    return sortedLookup;
  }

  static void identity(
      PreparedStatement statement,
      long identityId,
      String identityKey,
      String inputIdentityKey,
      int identityIndex)
      throws Exception {
    statement.setLong(1, identityId);
    statement.setString(2, identityKey);
    statement.setString(3, inputIdentityKey);
    statement.setInt(4, identityIndex);
  }

  static MonsterLootDao.LootStageContext readLootStage(
      Connection connection, QuestRulesDao.Value currentValue, String inputDeathKey)
      throws Exception {
    int currentNumber = (int) currentValue.number("Level", 0L);

    String text;
    String currentText;
    try (PreparedStatement findStageInfo =
        connection.prepareStatement(
            "SELECT Level,ItemDropRule_Id,ItemDropRule_EquipableItemLevelRange FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      findStageInfo.setString(1, inputDeathKey);

      try (ResultSet currentRows = findStageInfo.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalArgumentException("Missing drop stage");
        }

        if (currentNumber <= 0) {
          currentNumber =
              Math.max(1, currentRows.getInt(1) + (int) currentValue.number("DeltaLevel", 0L));
        }

        text = currentRows.getString(2);
        currentText = currentRows.getString(3);
      }
    }

    return new MonsterLootDao.LootStageContext(currentNumber, text, currentText);
  }

  static int readNativeLootRank(Connection connection, String localValue) throws Exception {
    int localNumber;
    try (PreparedStatement findMonsterLootRank =
        connection.prepareStatement("SELECT wire_rank FROM monster_loot_rank WHERE rank=?")) {
      findMonsterLootRank.setString(1, localValue);

      try (ResultSet localRows = findMonsterLootRank.executeQuery()) {
        if (!localRows.next()) {
          throw new IllegalArgumentException("Missing native NPC rank");
        }

        localNumber = localRows.getInt(1);
      }
    }

    return localNumber;
  }

  static QuestRulesDao.Value mapNamedNpcDefinition(
      Connection connection, String npcDefinitionKey, Set<String> members, ResultSet rows)
      throws Exception {
    String baseKey = rows.getString(1);
    if (baseKey == null || baseKey.isBlank()) {
      throw new IllegalArgumentException("Missing named NPC base reference: " + npcDefinitionKey);
    }
    var base = npcDefinition(connection, baseKey, members);
    if (base.empty()) {
      throw new IllegalArgumentException("Missing named NPC base definition: " + baseKey);
    }
    var fields = new LinkedHashMap<String, QuestRulesDao.Value>();
    base.children().forEach(field -> fields.put(field.name(), field));
    fields.put("Id", new QuestRulesDao.Value("Id", "wstring", npcDefinitionKey, List.of()));
    override(fields, "Rank", "Rank", rows.getString(2));
    override(fields, "Ignorable", "bool", rows.getString(3));
    return new QuestRulesDao.Value(base.name(), base.type(), base.text(), List.copyOf(fields.values()));
  }

  private static void override(Map<String, QuestRulesDao.Value> fields, String label, String type, String value) {
    if (value != null && !value.isBlank()) {
      fields.put(label, new QuestRulesDao.Value(label, type, value, List.of()));
    }
  }
}
