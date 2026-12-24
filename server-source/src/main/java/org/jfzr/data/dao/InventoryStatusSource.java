// 【模块职责】从角色道具与原版定义中读取库存展示元数据和基础属性。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.xml.stream.XMLStreamReader;
import org.jfzr.protocol.ItemHash;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

final class InventoryStatusSource {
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
      WHERE v.character_id=? AND v.id=? AND v.tab=? AND v.equipped=0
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
      EquipmentDao owner, long characterId, long instanceId, int tab, int expectedItemHash) {
    try (Connection connection = owner.db.open()) {
      return inventoryMetadata(owner, connection, characterId, instanceId, tab, expectedItemHash);
    } catch (Exception failure) {
      throw new IllegalStateException("Read inventory metadata failed: " + instanceId, failure);
    }
  }

  static EquipmentDao.InventoryMetadata inventoryMetadata(EquipmentDao owner, Connection connection,
      long characterId, long instanceId, int tab, int expectedItemHash) {
    try (PreparedStatement find = connection.prepareStatement(UNEQUIPPED_METADATA)) {
      find.setLong(1, characterId);
      find.setLong(2, instanceId);
      find.setInt(3, tab);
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
      if (minimum != maximum) {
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

  static void readBaseStatusEntries(XMLStreamReader reader, String baseStatusKey,
      Map<String, Float> orderedLookup) throws javax.xml.stream.XMLStreamException {
    ArrayDeque<String> arrayDeque = new ArrayDeque<>();
    int number = -1;
    boolean enabled = false;
    String currentText = null;

    while (reader.hasNext()) {
      int currentNumber = reader.next();
      if (currentNumber == 1) {
        String localName = reader.getLocalName();
        arrayDeque.addLast(localName);
        if ("item".equals(localName)
            && "Apple::Sdb::BaseStatusOptionDetail".equals(
                reader.getAttributeValue(null, "type"))) {
          number = arrayDeque.size();
          enabled = false;
        }

        String attributeValue = reader.getAttributeValue(null, "value");
        if ("Id".equals(localName) && arrayDeque.size() == number + 1) {
          enabled = baseStatusKey.equals(attributeValue);
        }

        if (enabled && "Id".equals(localName) && arrayDeque.size() > number + 1) {
          currentText = attributeValue;
        }

        if (enabled && "ValueRange".equals(localName) && currentText != null
            && attributeValue != null) {
          String[] parts = attributeValue.replace("(", "").replace(")", "").split(",");
          if (parts.length == 2 && parts[0].trim().equals(parts[1].trim())) {
            orderedLookup.put(currentText, Float.parseFloat(parts[0].trim()));
          }
        }
      } else if (currentNumber == 2) {
        if (arrayDeque.size() == number) {
          if (enabled) {
            break;
          }

          number = -1;
        }

        if (!arrayDeque.isEmpty()) {
          arrayDeque.removeLast();
        }
      }
    }
  }

  static void readEquipmentStatusEntries(XMLStreamReader reader, String inputXmlStatusKey,
      Map<String, Float> orderedLookup) throws javax.xml.stream.XMLStreamException {
    ArrayDeque<String> arrayDeque = new ArrayDeque<>();
    int number = -1;
    boolean enabled = false;
    String currentText = null;

    while (reader.hasNext()) {
      int currentNumber = reader.next();
      if (currentNumber == 1) {
        String localName = reader.getLocalName();
        arrayDeque.addLast(localName);
        if ("item".equals(localName)
            && "Apple::ItemInfo".equals(reader.getAttributeValue(null, "type"))) {
          number = arrayDeque.size();
          enabled = false;
        }

        String attributeValue = reader.getAttributeValue(null, "value");
        if ("Id".equals(localName) && arrayDeque.size() == number + 1) {
          enabled = inputXmlStatusKey.equals(attributeValue);
        }

        if (enabled && arrayDeque.contains("EquipInfo") && arrayDeque.contains("Status")) {
          if ("key".equals(localName)) {
            currentText = attributeValue;
          }

          if ("value".equals(localName) && attributeValue != null && currentText != null) {
            orderedLookup.put(currentText, Float.parseFloat(attributeValue));
          }
        }
      } else if (currentNumber == 2) {
        if (arrayDeque.size() == number) {
          if (enabled) {
            break;
          }

          number = -1;
        }

        if (!arrayDeque.isEmpty()) {
          arrayDeque.removeLast();
        }
      }
    }
  }
}
