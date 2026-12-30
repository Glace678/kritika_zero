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
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamReader;

final class EquipmentDefinitionStatus {
  static void scaleStatus(Connection connection, int scaleStatusIndex, Map<String, Float> lookup)
      throws Exception {
    var currentLookup = new HashMap<String, Float>();

    try (PreparedStatement findEquipmentLevelStatus = connection.prepareStatement(
             "SELECT status_key,factor FROM equipment_level_status WHERE level=?")) {
      findEquipmentLevelStatus.setInt(1, scaleStatusIndex);

      try (ResultSet rows = findEquipmentLevelStatus.executeQuery()) {
        while (rows.next()) {
          currentLookup.put(rows.getString(1), rows.getFloat(2));
        }
      }
    }

    if (!currentLookup.containsKey("AttackPower")) {
      addAttackPower(connection, scaleStatusIndex, currentLookup);
    }

    for (var entry : lookup.entrySet()) {
      Float floatValue = currentLookup.get(entry.getKey());
      if (floatValue != null) {
        entry.setValue(entry.getValue() * floatValue);
      } else {
        EquipmentDao.log.debug(
            "No level factor for {}; keeping definition value {}", entry.getKey(), entry.getValue());
      }
    }
  }

  private static void addAttackPower(Connection connection, int level, Map<String, Float> factors)
      throws Exception {
    try (var query = connection.prepareStatement("SELECT attack_power FROM item_status_by_level WHERE level=?")) {
      query.setInt(1, level);
      try (var rows = query.executeQuery()) {
        if (rows.next()) {
          factors.put("AttackPower", rows.getFloat(1));
        }
      }
    }
  }

  private static final String P12_BASE_STATUS_SOURCE = "P12_BASE_STATUS";

  static void readInstanceStatus(Connection connection, long instanceStatusId,
      Map<String, Float> lookup, Map<String, Float> inputLookup, Map<String, Float> localLookup)
      throws Exception {
    boolean hasSource = hasInstanceStatusSourceColumn(connection);
    String sql = hasSource
        ? "SELECT kind,status_key,value,source FROM equipment_instance_status WHERE instance_id=? ORDER BY kind,status_key"
        : "SELECT kind,status_key,value,'' FROM equipment_instance_status WHERE instance_id=? ORDER BY kind,status_key";
    boolean hasResolvedBaseStatus = false;
    try (PreparedStatement findEquipmentInstanceStatus = connection.prepareStatement(sql)) {
      findEquipmentInstanceStatus.setLong(1, instanceStatusId);

      try (ResultSet rows = findEquipmentInstanceStatus.executeQuery()) {
        while (rows.next()) {
          hasResolvedBaseStatus |= applyInstanceStatusRow(rows, instanceStatusId, lookup, localLookup);
        }
      }
    }
    if (hasResolvedBaseStatus && inputLookup != null) {
      inputLookup.clear();
    }
  }

  private static boolean applyInstanceStatusRow(
      ResultSet rows,
      long instanceStatusId,
      Map<String, Float> lookup,
      Map<String, Float> localLookup)
      throws Exception {
    String kind = rows.getString(1);
    String statusKey = rows.getString(2);
    float value = rows.getFloat(3);
    String source = rows.getString(4);
    Map<String, Float> target = statusTarget(kind, instanceStatusId, lookup, localLookup);
    if ("STATUS".equals(kind) && P12_BASE_STATUS_SOURCE.equals(source)) {
      target.merge(statusKey, value, Float::sum);
      return true;
    }
    target.put(statusKey, value);
    return false;
  }

  private static boolean hasInstanceStatusSourceColumn(Connection connection) throws Exception {
    try (PreparedStatement pragma =
        connection.prepareStatement("PRAGMA table_info(equipment_instance_status)");
        ResultSet rows = pragma.executeQuery()) {
      while (rows.next()) {
        if ("source".equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static Map<String, Float> statusTarget(String kind, long instance,
      Map<String, Float> status, Map<String, Float> enhance) {
    return switch (kind) {
      case "BASE" -> throw new IllegalStateException(
          "BASE deltas are not a full Apple::Item field; persist the resolved final"
          + " value as STATUS for instance " + instance);
      case "ENHANCE" -> enhance;
      default -> status;
    };
  }

  static void mergePairs(Map<String, Float> lookup, String mergePairsKey, String inputMergePairsKey) {
    if (mergePairsKey != null && inputMergePairsKey != null) {
      String[] split = mergePairsKey.split("\\|");
      String[] currentSplit = inputMergePairsKey.split("\\|");
      if (split.length != currentSplit.length) {
        throw new IllegalStateException("Mismatched item status keys/values");
      }
      for (int index = 0; index < split.length; index++) {
        lookup.put(split[index].trim(), Float.parseFloat(currentSplit[index].trim()));
      }
    }
  }

  static EquipmentDao.DefinitionStatus readBaseStatus(EquipmentDao owner, String baseStatusKey)
      throws Exception {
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
    }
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

  static EquipmentDao.DefinitionStatus readXmlStatus(
      EquipmentDao owner, String xmlStatusKey, String inputXmlStatusKey) throws Exception {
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
    }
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

  static float parseFloat(String text, float amount) {
    return text != null && !text.isBlank() ? Float.parseFloat(text) : amount;
  }

  static boolean hasTable(Connection connection, String hasTableKey) throws Exception {
    boolean enabled;
    try (PreparedStatement findSqliteMaster = connection.prepareStatement(
             "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      findSqliteMaster.setString(1, hasTableKey);

      try (ResultSet rows = findSqliteMaster.executeQuery()) {
        enabled = rows.next();
      }
    }

    return enabled;
  }
}
