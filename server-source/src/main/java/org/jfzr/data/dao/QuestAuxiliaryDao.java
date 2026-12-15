/*
 * 【模块职责】读取和授予任务附属称号、永久状态与装备部位解锁。
 * 【上游入口与下游输出】QuestRuntimeDao 发放，QuestAuxiliarySync 和 QuestEquipUnlockSnapshot 读当前权益。
 * 【线程模型与不变量】grant 沿用外层事务；未核实装备部位、坏 TierAttackPower 和未知称号不发。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用缺称号表和未知枚举作反例，避免只验证 XML 解析。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.TreeMap;
import org.jfzr.data.Database;

public final class QuestAuxiliaryDao {
  private final Database db;

  public QuestAuxiliaryDao(Database inputDb) {
    this.db = inputDb;
  }

  public static void grant(
      Connection connection, long grantId, String grantKey, QuestRulesDao.Value inputValue)
      throws Exception {
    String currentValue = inputValue.value("Title");
    if (!currentValue.isBlank()) {
      definition(connection, currentValue);

      try (PreparedStatement insertCharacterQuestTitle =
          connection.prepareStatement(
              "INSERT OR IGNORE INTO character_quest_title(character_id,title_id,source_quest) VALUES(?,?,?)")) {
        insertCharacterQuestTitle.setLong(1, grantId);
        insertCharacterQuestTitle.setString(2, currentValue);
        insertCharacterQuestTitle.setString(3, grantKey);
        insertCharacterQuestTitle.executeUpdate();
      }
    }

    long number = inputValue.number("TierAttackPower", 0L);
    if (!(number >= 0L && number <= 2147483647L)) {
      throw new IllegalArgumentException("Invalid quest TierAttackPower");
    }

    if (number > 0L) {
      try (PreparedStatement insertCharacterQuestPermanentStat =
          connection.prepareStatement(
              "INSERT INTO character_quest_permanent_stat VALUES(?,'TierAttackPower',?) ON CONFLICT(character_id,status_key) DO UPDATE SET value=value+excluded.value")) {
        insertCharacterQuestPermanentStat.setLong(1, grantId);
        insertCharacterQuestPermanentStat.setLong(2, number);
        insertCharacterQuestPermanentStat.executeUpdate();
      }
    }

    for (String text : inputValue.child("UnlockBasicEquipSlots").strings()) {
      try (PreparedStatement findQuestEquipPartEnum =
          connection.prepareStatement("SELECT 1 FROM quest_equip_part_enum WHERE name=?")) {
        findQuestEquipPartEnum.setString(1, text);

        try (ResultSet rows = findQuestEquipPartEnum.executeQuery()) {
          if (!rows.next()) {
            throw new UnsupportedOperationException("Unverified quest equipment part: " + text);
          }
        }
      }

      try (PreparedStatement insertCharacterQuestEquipUnlock =
          connection.prepareStatement(
              "INSERT OR IGNORE INTO character_quest_equip_unlock VALUES(?,?,?)")) {
        insertCharacterQuestEquipUnlock.setLong(1, grantId);
        insertCharacterQuestEquipUnlock.setString(2, text);
        insertCharacterQuestEquipUnlock.setString(3, grantKey);
        insertCharacterQuestEquipUnlock.executeUpdate();
      }
    }
  }

  private static QuestRulesDao.Value definition(Connection connection, String definitionKey)
      throws Exception {
    QuestRulesDao.Value currentValue;
    try (PreparedStatement findQuestTitleDefinition =
        connection.prepareStatement(
            "SELECT definition_xml FROM quest_title_definition WHERE title_id=?")) {
      findQuestTitleDefinition.setString(1, definitionKey);

      try (ResultSet rows = findQuestTitleDefinition.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Missing title definition: " + definitionKey);
        }

        QuestRulesDao.Value localValue = QuestRulesDao.parse(rows.getString(1));
        if (!localValue.child("EventOptionList").empty()
            || !localValue.child("PeriodOption").empty()) {
          throw new UnsupportedOperationException(
              "Unverified optional title reward: " + definitionKey);
        }

        currentValue = localValue;
      }
    }

    return currentValue;
  }

  public List<QuestAuxiliaryDao.Title> titles(long titlesId, String titlesKey) {
    try (Connection connection = this.db.open();
        PreparedStatement findCharacterQuestTitle =
            connection.prepareStatement(
                "SELECT oid,title_id FROM character_quest_title WHERE character_id=? AND (?='' OR source_quest=?) ORDER BY oid"); ) {
      List entries;

      findCharacterQuestTitle.setLong(1, titlesId);
      findCharacterQuestTitle.setString(2, titlesKey);
      findCharacterQuestTitle.setString(3, titlesKey);
      ArrayList currentEntries = new ArrayList();

      try (ResultSet rows = findCharacterQuestTitle.executeQuery()) {
        appendUnlockedTitleDetails(rows, connection, currentEntries);
      }

      entries = List.copyOf(currentEntries);

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException("Read character quest titles failed", failure);
    }
  }

  private void appendUnlockedTitleDetails(
      ResultSet rows, Connection connection, ArrayList currentEntries) throws Exception {
    while (rows.next()) {
      String text = rows.getString(2);
      String currentText = "";
      String localText = "";
      TreeMap sortedLookup = new TreeMap();

      for (Entry entry : definition(connection, text).child("Status").pairs().entrySet()) {
        sortedLookup.put((String) entry.getKey(), Float.parseFloat((String) entry.getValue()));
      }

      try (PreparedStatement findTitleSubGroupInfo =
          connection.prepareStatement(
              "SELECT Id FROM TitleSubGroupInfo WHERE instr('|'||TitleList||'|','|'||?||'|')>0 ORDER BY CASE WHEN src_file='Title/TitleSubGroupInfo_CN.xml' THEN 0 ELSE 1 END,row_id LIMIT 1")) {
        findTitleSubGroupInfo.setString(1, text);

        try (ResultSet currentRows = findTitleSubGroupInfo.executeQuery()) {
          if (currentRows.next()) {
            currentText = currentRows.getString(1);
          }
        }
      }

      try (PreparedStatement findTitleGroupInfo =
          connection.prepareStatement(
              "SELECT Id FROM TitleGroupInfo WHERE instr('|'||TitleSubGroupList||'|','|'||?||'|')>0 ORDER BY CASE WHEN src_file='Title/TitleGroupInfo_CN.xml' THEN 0 ELSE 1 END,row_id LIMIT 1")) {
        findTitleGroupInfo.setString(1, currentText);

        try (ResultSet localRows = findTitleGroupInfo.executeQuery()) {
          if (localRows.next()) {
            localText = localRows.getString(1);
          }
        }
      }

      if (localText.isBlank() || currentText.isBlank()) {
        throw new IllegalStateException("Missing title group membership: " + text);
      }

      currentEntries.add(
          new QuestAuxiliaryDao.Title(
              rows.getLong(1), text, localText, currentText, Map.copyOf(sortedLookup)));
    }
  }

  public Map<String, Long> statuses(long statusesId) {
    try {
      Map lookup;
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterQuestPermanentStat =
              connection.prepareStatement(
                  "SELECT status_key,value FROM character_quest_permanent_stat WHERE character_id=?"); ) {
        findCharacterQuestPermanentStat.setLong(1, statusesId);
        TreeMap sortedLookup = new TreeMap();

        try (ResultSet rows = findCharacterQuestPermanentStat.executeQuery()) {
          while (rows.next()) {
            sortedLookup.put(rows.getString(1), rows.getLong(2));
          }
        }

        lookup = Map.copyOf(sortedLookup);
      }

      return lookup;
    } catch (Exception failure) {
      throw new IllegalStateException("Read permanent quest stats failed", failure);
    }
  }

  public Map<String, Integer> unlocked(long unlockedId) {
    try {
      LinkedHashMap orderedLookup;
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterQuestEquipUnlock =
              connection.prepareStatement(
                  "SELECT e.equip_part,m.wire_value FROM character_quest_equip_unlock e JOIN quest_equip_part_enum m ON m.name=e.equip_part WHERE e.character_id=? ORDER BY m.wire_value"); ) {
        findCharacterQuestEquipUnlock.setLong(1, unlockedId);
        LinkedHashMap currentOrderedLookup = new LinkedHashMap();

        try (ResultSet rows = findCharacterQuestEquipUnlock.executeQuery()) {
          while (rows.next()) {
            currentOrderedLookup.put(rows.getString(1), rows.getInt(2));
          }
        }

        orderedLookup = currentOrderedLookup;
      }

      return orderedLookup;
    } catch (Exception failure) {
      throw new IllegalStateException("Read quest equipment unlocks failed", failure);
    }
  }

  public static record Title(
      long oid, String id, String group, String subgroup, Map<String, Float> status) {}
}
