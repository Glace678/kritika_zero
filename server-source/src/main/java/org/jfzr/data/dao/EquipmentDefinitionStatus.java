// 【模块职责】读取原版装备及其 XML 修正项，按既有规则计算状态。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Map.Entry;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamReader;

final class EquipmentDefinitionStatus {
  static void scaleStatus(
      Connection connection, int scaleStatusIndex, Map<String, Float> lookup) throws Exception {
    HashMap currentLookup = new HashMap();

    try (PreparedStatement findEquipmentLevelStatus =
        connection.prepareStatement(
            "SELECT status_key,factor FROM equipment_level_status WHERE level=?")) {
      findEquipmentLevelStatus.setInt(1, scaleStatusIndex);

      try (ResultSet rows = findEquipmentLevelStatus.executeQuery()) {
        while (rows.next()) {
          currentLookup.put(rows.getString(1), rows.getFloat(2));
        }
      }
    }

    if (!currentLookup.containsKey("AttackPower")) {
      try (PreparedStatement findItemStatusByLevel =
          connection.prepareStatement(
              "SELECT attack_power FROM item_status_by_level WHERE level=?")) {
        findItemStatusByLevel.setInt(1, scaleStatusIndex);

        try (ResultSet currentRows = findItemStatusByLevel.executeQuery()) {
          if (currentRows.next()) {
            currentLookup.put("AttackPower", currentRows.getFloat(1));
          }
        }
      }
    }

    for (Entry entry : lookup.entrySet()) {
      Float floatValue = (Float) currentLookup.get(entry.getKey());
      if (floatValue != null) {
        entry.setValue((Float) entry.getValue() * floatValue);
      } else {
        EquipmentDao.log.debug(
            "No level factor for {}; keeping definition value {}",
            entry.getKey(),
            entry.getValue());
      }
    }
  }

  static void readInstanceStatus(
      Connection connection,
      long instanceStatusId,
      Map<String, Float> lookup,
      Map<String, Float> inputLookup,
      Map<String, Float> localLookup)
      throws Exception {
    try (PreparedStatement findEquipmentInstanceStatus =
        connection.prepareStatement(
            "SELECT kind,status_key,value FROM equipment_instance_status WHERE instance_id=? ORDER"
                + " BY kind,status_key")) {
      findEquipmentInstanceStatus.setLong(1, instanceStatusId);

      try (ResultSet rows = findEquipmentInstanceStatus.executeQuery()) {
        while (rows.next()) {
          String text = rows.getString(1);

          Map currentLookup =
              switch (text) {
                case "BASE" ->
                    throw new IllegalStateException(
                        "BASE deltas are not a full Apple::Item field; persist the resolved final"
                            + " value as STATUS for instance "
                            + instanceStatusId);
                case "ENHANCE" -> localLookup;
                default -> lookup;
              };
          currentLookup.put(rows.getString(2), rows.getFloat(3));
        }
      }
    }
  }

  static void mergePairs(
      Map<String, Float> lookup, String mergePairsKey, String inputMergePairsKey) {
    if (mergePairsKey != null && inputMergePairsKey != null) {
      String[] split = mergePairsKey.split("\\|");
      String[] currentSplit = inputMergePairsKey.split("\\|");
      if (split.length != currentSplit.length) {
        throw new IllegalStateException("Mismatched item status keys/values");
      } else {
        for (int index = 0; index < split.length; index++) {
          lookup.put(split[index].trim(), Float.parseFloat(currentSplit[index].trim()));
        }
      }
    }
  }

  static EquipmentDao.DefinitionStatus readBaseStatus(EquipmentDao owner, String baseStatusKey) throws Exception {
    if (!(baseStatusKey != null && !baseStatusKey.isBlank())) {
      return new EquipmentDao.DefinitionStatus("no-base", Map.of());
    }

    Path path = owner.resourceDatabase.resolve("Item/BaseStatusOptionInfo.xml").normalize();
    if (!Files.isRegularFile(path)) {
      return new EquipmentDao.DefinitionStatus("missing-base", Map.of());
    }

    String toMillis = Files.getLastModifiedTime(path).toMillis() + ":" + Files.size(path);
    String text = path + "|base|" + baseStatusKey;
    EquipmentDao.DefinitionStatus definitionStatus = owner.xmlCache.get(text);
    if (definitionStatus != null && definitionStatus.stamp().equals(toMillis)) {
      return definitionStatus;
    } else {
      LinkedHashMap orderedLookup = new LinkedHashMap();
      XMLInputFactory xmlInputFactory = XMLInputFactory.newFactory();
      xmlInputFactory.setProperty("javax.xml.stream.supportDTD", false);
      xmlInputFactory.setProperty("javax.xml.stream.isSupportingExternalEntities", false);

      try (InputStream input = Files.newInputStream(path)) {
        XMLStreamReader reader = xmlInputFactory.createXMLStreamReader(input);
        InventoryStatusSource.readBaseStatusEntries(reader, baseStatusKey, orderedLookup);
        reader.close();
      }

      EquipmentDao.DefinitionStatus currentDefinitionStatus =
          new EquipmentDao.DefinitionStatus(toMillis, Map.copyOf(orderedLookup));
      owner.xmlCache.put(text, currentDefinitionStatus);
      return currentDefinitionStatus;
    }
  }

  static EquipmentDao.DefinitionStatus readXmlStatus(EquipmentDao owner, String xmlStatusKey, String inputXmlStatusKey)
      throws Exception {
    if (!(xmlStatusKey != null && !xmlStatusKey.isBlank())) {
      return new EquipmentDao.DefinitionStatus("no-xml", Map.of());
    }

    Path path = owner.resourceDatabase.resolve(xmlStatusKey).normalize();
    if (!(path.startsWith(owner.resourceDatabase) && Files.isRegularFile(path))) {
      return new EquipmentDao.DefinitionStatus("missing:" + path, Map.of());
    }

    String toMillis = Files.getLastModifiedTime(path).toMillis() + ":" + Files.size(path);
    String text = path + "|" + inputXmlStatusKey;
    EquipmentDao.DefinitionStatus definitionStatus = owner.xmlCache.get(text);
    if (definitionStatus != null && definitionStatus.stamp().equals(toMillis)) {
      return definitionStatus;
    } else {
      LinkedHashMap orderedLookup = new LinkedHashMap();
      XMLInputFactory xmlInputFactory = XMLInputFactory.newFactory();
      xmlInputFactory.setProperty("javax.xml.stream.supportDTD", false);
      xmlInputFactory.setProperty("javax.xml.stream.isSupportingExternalEntities", false);

      try (InputStream input = Files.newInputStream(path)) {
        XMLStreamReader reader = xmlInputFactory.createXMLStreamReader(input);
        InventoryStatusSource.readEquipmentStatusEntries(reader, inputXmlStatusKey, orderedLookup);
        reader.close();
      }

      EquipmentDao.DefinitionStatus currentDefinitionStatus =
          new EquipmentDao.DefinitionStatus(toMillis, Map.copyOf(orderedLookup));
      owner.xmlCache.put(text, currentDefinitionStatus);
      return currentDefinitionStatus;
    }
  }

  static float parseFloat(String text, float amount) {
    return text != null && !text.isBlank() ? Float.parseFloat(text) : amount;
  }

  static boolean hasTable(Connection connection, String hasTableKey) throws Exception {
    boolean enabled;
    try (PreparedStatement findSqliteMaster =
        connection.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      findSqliteMaster.setString(1, hasTableKey);

      try (ResultSet rows = findSqliteMaster.executeQuery()) {
        enabled = rows.next();
      }
    }

    return enabled;
  }
}
