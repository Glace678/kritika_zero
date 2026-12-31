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

final class GroundLootCatalog {
  static List<MonsterLootDao.Ground> ground(MonsterLootDao owner,
      long groundId, String groundKey, String inputGroundKey) {
    if (!(groundKey != null && inputGroundKey != null)) {
      return List.of();
    }

    List entries;
    try (Connection connection = owner.db.open();
        PreparedStatement findMonsterGroundLoot =
            connection.prepareStatement(
                "SELECT id FROM monster_ground_loot WHERE character_id=? AND run_id=? AND sector_id=? AND state='GROUND' ORDER BY id"); ) {
      findMonsterGroundLoot.setLong(1, groundId);
      findMonsterGroundLoot.setString(2, groundKey);
      findMonsterGroundLoot.setString(3, inputGroundKey);
      ArrayList currentEntries = new ArrayList();

      try (ResultSet rows = findMonsterGroundLoot.executeQuery()) {
        while (rows.next()) {
          currentEntries.add(load(connection, rows.getLong(1)));
        }
      }

      entries = List.copyOf(currentEntries);
    } catch (Exception failure) {
      throw new IllegalStateException("Restore current-sector ground loot failed", failure);
    }
    return entries;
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
    if (!currentValue.empty()) {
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
    try (PreparedStatement findMonsterGroundLoot =
        connection.prepareStatement("SELECT * FROM monster_ground_loot WHERE id=?")) {
      findMonsterGroundLoot.setLong(1, loadId);
      try (ResultSet rows = findMonsterGroundLoot.executeQuery()) {
        return rows.next() ? readGroundRow(connection, rows) : null;
      }
    }
  }

  static MonsterLootDao.Ground loadByRunSerial(
      Connection connection, long characterId, String runId, int runSerial) throws Exception {
    String sql =
        "SELECT * FROM monster_ground_loot WHERE character_id=? AND run_id=? AND run_serial=?";
    try (PreparedStatement findMonsterGroundLoot = connection.prepareStatement(sql)) {
      findMonsterGroundLoot.setLong(1, characterId);
      findMonsterGroundLoot.setString(2, runId);
      findMonsterGroundLoot.setInt(3, runSerial);
      try (ResultSet rows = findMonsterGroundLoot.executeQuery()) {
        return rows.next() ? readGroundRow(connection, rows) : null;
      }
    }
  }

  private static MonsterLootDao.Ground readGroundRow(Connection connection, ResultSet rows)
      throws Exception {
    long loadId = rows.getLong("id");
    var sortedLookup = new TreeMap<String, Double>();
    var statusSources = new TreeMap<String, String>();
    readGroundLootStatusWithSources(connection, loadId, sortedLookup, statusSources);
    int runSerial = readRunSerial(rows, loadId);
    return new MonsterLootDao.Ground(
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
            rows.getInt("enhance_level"),
            Map.copyOf(statusSources)),
        rows.getFloat("x"),
        rows.getFloat("y"),
        rows.getFloat("z"),
        rows.getInt("npc_rank"),
        rows.getString("state"),
        runSerial);
  }

  private static int readRunSerial(ResultSet rows, long fallbackId) throws java.sql.SQLException {
    var meta = rows.getMetaData();
    int count = meta.getColumnCount();
    for (int i = 1; i <= count; i++) {
      if ("run_serial".equalsIgnoreCase(meta.getColumnLabel(i))) {
        int value = rows.getInt(i);
        if (!rows.wasNull() && value > 0) {
          return value;
        }
        break;
      }
    }
    return fallbackId > 0L && fallbackId <= MonsterLootDao.MAX_RUN_SERIAL ? (int) fallbackId : 0;
  }

  static TreeMap readGroundLootStatus(Connection connection, long loadId) throws Exception {
    TreeMap sortedLookup = new TreeMap();
    readGroundLootStatusWithSources(connection, loadId, sortedLookup, new TreeMap<>());
    return sortedLookup;
  }

  static void readGroundLootStatusWithSources(
      Connection connection,
      long loadId,
      Map<String, Double> valuesOut,
      Map<String, String> sourcesOut)
      throws Exception {
    boolean withSource = GroundLootPersistence.hasStatusSourceColumn(connection);
    String sql = withSource
        ? "SELECT status_key,value,source FROM monster_ground_status WHERE loot_id=?"
        : "SELECT status_key,value FROM monster_ground_status WHERE loot_id=?";
    try (PreparedStatement findMonsterGroundStatus = connection.prepareStatement(sql)) {
      findMonsterGroundStatus.setLong(1, loadId);

      try (ResultSet currentRows = findMonsterGroundStatus.executeQuery()) {
        while (currentRows.next()) {
          String key = currentRows.getString(1);
          valuesOut.put(key, currentRows.getDouble(2));
          String rawSource = withSource ? currentRows.getString(3) : null;
          String source = rawSource == null || rawSource.isBlank()
              ? MonsterLootDao.Item.DEFAULT_STATUS_SOURCE
              : rawSource;
          sourcesOut.put(key, source);
        }
      }
    }
  }

  static void identity(PreparedStatement row, long character, String run, String sector, int serial)
      throws java.sql.SQLException {
    row.setLong(1, character);
    row.setString(2, run);
    row.setString(3, sector);
    row.setInt(4, serial);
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
      Connection connection, String npcId, Set<String> ancestors, ResultSet row) throws Exception {
    String baseId = row.getString(1);
    if (baseId == null || baseId.isBlank()) {
      throw new IllegalArgumentException("Missing named NPC base reference: " + npcId);
    }
    var base = npcDefinition(connection, baseId, ancestors);
    if (base.empty()) {
      throw new IllegalArgumentException("Missing named NPC base definition: " + baseId);
    }
    var fields = new LinkedHashMap<String, QuestRulesDao.Value>();
    for (var field : base.children()) {
      fields.put(field.name(), field);
    }
    fields.put("Id", new QuestRulesDao.Value("Id", "wstring", npcId, List.of()));
    overrideField(fields, "Rank", "Rank", row.getString(2));
    overrideField(fields, "Ignorable", "bool", row.getString(3));
    return new QuestRulesDao.Value(base.name(), base.type(), base.text(), List.copyOf(fields.values()));
  }

  private static void overrideField(
      Map<String, QuestRulesDao.Value> fields, String name, String type, String value) {
    if (value != null && !value.isBlank()) {
      fields.put(name, new QuestRulesDao.Value(name, type, value, List.of()));
    }
  }
}
