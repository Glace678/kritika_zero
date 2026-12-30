// 【模块职责】从角色道具与原版定义中读取库存展示元数据和基础属性。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import javax.xml.stream.XMLStreamReader;
import org.jfzr.protocol.ItemHash;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

final class InventoryStatusSource {
  private static final Logger LOG = LoggerFactory.getLogger(InventoryStatusSource.class);
  private static final int MAX_WARNED_KEYS = 256;
  private static final Set<String> WARNED_NON_FINITE_KEYS = ConcurrentHashMap.newKeySet();
  private static final String BASE_STATUS_ID = """
      SELECT i.EquipInfo_BaseStatusId FROM character_inventory v
      JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
      WHERE v.character_id=? AND v.id=? AND v.tab=?
      """;
  private static final String UNEQUIPPED_METADATA = """
      SELECT v.grade,v.durability,v.item_id,i.ItemLevel,i.EquipInfo_EquipPart,i.src_file,
             i.EquipInfo_Status_key,i.EquipInfo_Status_value,d.attack_power,v.enhance_level
      FROM character_inventory v
      LEFT JOIN ItemInfo i ON i.row_id=(SELECT MIN(j.row_id) FROM ItemInfo j WHERE j.Id=v.item_id)
      LEFT JOIN item_detail d ON d.equip_id=i.row_id
      WHERE v.character_id=? AND v.id=? AND v.equipped=0
      """;

  static Map<String, Float> inventoryBaseStatus(
      EquipmentDao owner, long characterId, long instanceId, int tab) {
    try (Connection connection = owner.db.open()) {
      String statusId = baseStatusId(connection, characterId, instanceId, tab);
      return Map.copyOf(EquipmentDefinitionStatus.readBaseStatus(owner, statusId).values());
    } catch (Exception failure) {
      throw new IllegalStateException("Read package item BaseStatus failed", failure);
    }
  }

  static List<EquipmentDao.IncreaseStatus> inventoryBaseStatusEntries(
      EquipmentDao owner, long characterId, long instanceId, int tab) {
    try (Connection connection = owner.db.open()) {
      String statusId = baseStatusId(connection, characterId, instanceId, tab);
      if (statusId == null || statusId.isBlank()) {
        return List.of();
      }
      NodeList items =
          QuestRulesDao.document(owner.resourceDatabase.resolve("Item/BaseStatusOptionInfo.xml"))
              .getElementsByTagName("item");
      for (int index = 0; index < items.getLength(); index++) {
        Element element = (Element) items.item(index);
        if (!"Apple::Sdb::BaseStatusOptionDetail".equals(element.getAttribute("type"))) {
          continue;
        }
        QuestRulesDao.Value definition = QuestRulesDao.read(element);
        if (statusId.equals(definition.value("Id"))) {
          return parsePackageBaseStatuses(definition);
        }
      }
      return List.of();
    } catch (Exception failure) {
      throw new IllegalStateException("Read package IncreaseStatus entries failed", failure);
    }
  }

  private static String baseStatusId(Connection connection, long characterId, long instanceId, int tab)
      throws SQLException {
    try (PreparedStatement find = connection.prepareStatement(BASE_STATUS_ID)) {
      find.setLong(1, characterId);
      find.setLong(2, instanceId);
      find.setInt(3, tab);
      try (ResultSet rows = find.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  static EquipmentDao.InventoryMetadata inventoryMetadata(
      EquipmentDao owner, long characterId, long instanceId, Integer tab, int expectedItemHash) {
    try (Connection connection = owner.db.open()) {
      return inventoryMetadata(owner, connection, characterId, instanceId, tab, expectedItemHash);
    } catch (Exception failure) {
      throw new IllegalStateException("Read inventory metadata failed: " + instanceId, failure);
    }
  }

  static EquipmentDao.InventoryMetadata inventoryMetadata(EquipmentDao owner, Connection connection,
      long characterId, long instanceId, Integer tab, int expectedItemHash) {
    String query = tab == null ? UNEQUIPPED_METADATA : UNEQUIPPED_METADATA + " AND v.tab=?";
    try (PreparedStatement find = connection.prepareStatement(query)) {
      find.setLong(1, characterId);
      find.setLong(2, instanceId);
      if (tab != null) {
        find.setInt(3, tab);
      }
      try (ResultSet rows = find.executeQuery()) {
        if (!rows.next() || ItemHash.of(rows.getString("item_id")) != expectedItemHash) {
          return null;
        }
        return mapInventoryMetadata(owner, connection, instanceId, rows);
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Read inventory metadata failed: " + instanceId, failure);
    }
  }

  static List<EquipmentDao.IncreaseStatus> parsePackageBaseStatuses(
      QuestRulesDao.Value currentValue) {
    List<EquipmentDao.IncreaseStatus> result = new ArrayList<>();
    for (QuestRulesDao.Value status : currentValue.child("Statuses").children()) {
      String[] bounds = status.value("ValueRange").replace("(", "").replace(")", "").split(",");
      if (bounds.length != 2) {
        throw new IllegalArgumentException("Invalid package BaseStatus range");
      }
      float minimum = Float.parseFloat(bounds[0].trim());
      float maximum = Float.parseFloat(bounds[1].trim());
      if (!Float.isFinite(minimum) || !Float.isFinite(maximum) || minimum != maximum) {
        continue;
      }
      String increase = status.value("IncreaseType");
      if (increase.isBlank()) {
        throw new IllegalArgumentException("Missing package IncreaseType");
      }
      String rate = status.value("RelativeRate");
      result.add(new EquipmentDao.IncreaseStatus(status.value("Id"), increase, minimum,
          rate.isBlank() ? 1.0F : Float.parseFloat(rate)));
    }
    return List.copyOf(result);
  }

  static EquipmentDao.InventoryMetadata mapInventoryMetadata(
      EquipmentDao owner, Connection connection, long instanceId, ResultSet rows) throws Exception {
    String grade = rows.getString("grade");
    if (grade == null || grade.isBlank()) {
      return null;
    }
    String part = rows.getString("EquipInfo_EquipPart");
    if (part == null || part.isBlank() || part.equals("NONE")) {
      return new EquipmentDao.InventoryMetadata(grade, null, null);
    }
    var stats = new TreeMap<>(EquipmentDefinitionStatus
        .readXmlStatus(owner, rows.getString("src_file"), rows.getString("item_id")).values());
    EquipmentDefinitionStatus.mergePairs(
        stats, rows.getString("EquipInfo_Status_key"), rows.getString("EquipInfo_Status_value"));
    if (stats.containsKey("AttackPower") && rows.getObject("attack_power") instanceof Number power) {
      stats.put("AttackPower", power.floatValue());
    }
    EquipmentDefinitionStatus.scaleStatus(connection, Math.max(1, rows.getInt("ItemLevel")), stats);
    EquipmentDefinitionStatus.readInstanceStatus(
        connection, instanceId, stats, new TreeMap<>(), new TreeMap<>());
    return new EquipmentDao.InventoryMetadata(grade, rows.getFloat("durability"),
        java.util.Collections.unmodifiableMap(stats), rows.getInt("enhance_level"));
  }

  static void readBaseStatusEntries(XMLStreamReader reader, String id, Map<String, Float> into)
      throws javax.xml.stream.XMLStreamException {
    readSelectedRecord(reader, id, true, into);
  }

  static void readEquipmentStatusEntries(XMLStreamReader reader, String id, Map<String, Float> into)
      throws javax.xml.stream.XMLStreamException {
    readSelectedRecord(reader, id, false, into);
  }

  private static void readSelectedRecord(XMLStreamReader xml, String id, boolean base,
      Map<String, Float> into)
      throws javax.xml.stream.XMLStreamException {
    String type = base ? "Apple::Sdb::BaseStatusOptionDetail" : "Apple::ItemInfo";
    while (xml.hasNext()) {
      if (xml.next() != XMLStreamReader.START_ELEMENT || !"item".equals(xml.getLocalName())) {
        continue;
      }
      if (type.equals(xml.getAttributeValue(null, "type")) && readRecord(xml, id, base, into)) {
        return;
      }
    }
  }

  private static boolean readRecord(XMLStreamReader xml, String id, boolean base,
      Map<String, Float> into)
      throws javax.xml.stream.XMLStreamException {
    boolean selected = false;
    while (nextChild(xml)) {
      String tag = xml.getLocalName();
      if ("Id".equals(tag)) {
        selected = id.equals(xml.getAttributeValue(null, "value"));
      } else if (selected && base && "Statuses".equals(tag)) {
        readPairs(xml, true, into);
        continue;
      } else if (selected && !base && "EquipInfo".equals(tag)) {
        readEquipmentBlock(xml, into);
        continue;
      }
      skipElement(xml);
    }
    return selected;
  }

  private static void readEquipmentBlock(XMLStreamReader xml, Map<String, Float> into)
      throws javax.xml.stream.XMLStreamException {
    while (nextChild(xml)) {
      if ("Status".equals(xml.getLocalName())) {
        readPairs(xml, false, into);
      } else {
        skipElement(xml);
      }
    }
  }

  private static void readPairs(XMLStreamReader xml, boolean base, Map<String, Float> into)
      throws javax.xml.stream.XMLStreamException {
    while (nextChild(xml)) {
      if ("item".equals(xml.getLocalName())) {
        readPair(xml, base, into);
      } else {
        skipElement(xml);
      }
    }
  }

  private static void readPair(XMLStreamReader xml, boolean base, Map<String, Float> into)
      throws javax.xml.stream.XMLStreamException {
    String key = null;
    String value = null;
    while (nextChild(xml)) {
      String tag = xml.getLocalName();
      if ((base ? "Id" : "key").equals(tag)) {
        key = xml.getAttributeValue(null, "value");
      } else if ((base ? "ValueRange" : "value").equals(tag)) {
        value = xml.getAttributeValue(null, "value");
      }
      skipElement(xml);
    }
    if (key == null || value == null) {
      return;
    }
    if (base) {
      String[] bounds = value.replace("(", "").replace(")", "").split(",");
      if (bounds.length != 2 || !bounds[0].trim().equals(bounds[1].trim())) {
        return;
      }
      value = bounds[0].trim();
    }
    float parsed = Float.parseFloat(value);
    if (!Float.isFinite(parsed)) {
      if (WARNED_NON_FINITE_KEYS.size() < MAX_WARNED_KEYS && WARNED_NON_FINITE_KEYS.add(key)) {
        LOG.warn("Ignoring non-finite XML status value '{}' for key '{}'", value, key);
      }
      return;
    }
    into.put(key, parsed);
  }

  // A handler consumes its entire child. Text and comments are never mistaken for field names.
  private static boolean nextChild(XMLStreamReader xml) throws javax.xml.stream.XMLStreamException {
    while (xml.hasNext()) {
      int event = xml.next();
      if (event == XMLStreamReader.START_ELEMENT || event == XMLStreamReader.END_ELEMENT) {
        return event == XMLStreamReader.START_ELEMENT;
      }
    }
    return false;
  }

  private static void skipElement(XMLStreamReader xml) throws javax.xml.stream.XMLStreamException {
    int depth = 1;
    while (depth > 0) {
      int event = xml.next();
      if (event == XMLStreamReader.START_ELEMENT) {
        depth++;
      } else if (event == XMLStreamReader.END_ELEMENT) {
        depth--;
      }
    }
  }
}
