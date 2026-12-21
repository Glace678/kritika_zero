// 【模块职责】从角色道具与原版定义中读取库存展示元数据和基础属性。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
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
  static Map<String, Float> inventoryBaseStatus(EquipmentDao owner,
      long inventoryBaseStatusId, long inputInventoryBaseStatusId, int inventoryBaseStatusIndex) {
    try {
      Map lookup;
      try (Connection connection = owner.db.open();
          PreparedStatement findCharacterInventory =
              connection.prepareStatement(
                  "SELECT i.EquipInfo_BaseStatusId FROM character_inventory v JOIN ItemInfo i ON"
                      + " i.row_id=v.item_row_id AND i.Id=v.item_id WHERE v.character_id=? AND"
                      + " v.id=? AND v.tab=?"); ) {
        findCharacterInventory.setLong(1, inventoryBaseStatusId);
        findCharacterInventory.setLong(2, inputInventoryBaseStatusId);
        findCharacterInventory.setInt(3, inventoryBaseStatusIndex);

        try (ResultSet rows = findCharacterInventory.executeQuery()) {
          lookup =
              rows.next() ? Map.copyOf(EquipmentDefinitionStatus.readBaseStatus(owner, rows.getString(1)).values()) : Map.of();
        }
      }

      return lookup;
    } catch (Exception failure) {
      throw new IllegalStateException("Read package item BaseStatus failed", failure);
    }
  }

  static List<EquipmentDao.IncreaseStatus> inventoryBaseStatusEntries(EquipmentDao owner,
      long inventoryBaseStatusEntriesId,
      long inputInventoryBaseStatusEntriesId,
      int inventoryBaseStatusEntriesIndex) {
    try (Connection connection = owner.db.open();
        PreparedStatement findCharacterInventory =
            connection.prepareStatement(
                "SELECT i.EquipInfo_BaseStatusId FROM character_inventory v JOIN ItemInfo i ON"
                    + " i.row_id=v.item_row_id AND i.Id=v.item_id WHERE v.character_id=? AND"
                    + " v.id=? AND v.tab=?"); ) {
      List currentEntries;

      findCharacterInventory.setLong(1, inventoryBaseStatusEntriesId);
      findCharacterInventory.setLong(2, inputInventoryBaseStatusEntriesId);
      findCharacterInventory.setInt(3, inventoryBaseStatusEntriesIndex);

      String text;
      try (ResultSet rows = findCharacterInventory.executeQuery()) {
        if (!rows.next()) {
          return List.of();
        }

        text = rows.getString(1);
      }

      if (text != null && !text.isBlank()) {
        NodeList nodeList =
            QuestRulesDao.document(owner.resourceDatabase.resolve("Item/BaseStatusOptionInfo.xml"))
                .getElementsByTagName("item");

        for (int index = 0; index < nodeList.getLength(); index++) {
          Element element = (Element) nodeList.item(index);
          if (!(element.getAttribute("type").equals("Apple::Sdb::BaseStatusOptionDetail"))) {
            continue;
          }

          QuestRulesDao.Value currentValue = QuestRulesDao.read(element);
          if (currentValue.value("Id").equals(text)) {
            return parsePackageBaseStatuses(currentValue);
          }
        }

        return List.of();
      }

      currentEntries = List.of();

      return currentEntries;
    } catch (Exception failure) {
      throw new IllegalStateException("Read package IncreaseStatus entries failed", failure);
    }
  }

  static EquipmentDao.InventoryMetadata inventoryMetadata(EquipmentDao owner,
      long inventoryMetadataId,
      long inputInventoryMetadataId,
      int inventoryMetadataIndex,
      int inputInventoryMetadataIndex) {
    try {
      EquipmentDao.InventoryMetadata currentInventoryMetadata;
      try (Connection connection = owner.db.open()) {
        currentInventoryMetadata =
            inventoryMetadata(owner,
                connection,
                inventoryMetadataId,
                inputInventoryMetadataId,
                inventoryMetadataIndex,
                inputInventoryMetadataIndex);
      }

      return currentInventoryMetadata;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Read inventory metadata failed: " + inputInventoryMetadataId, failure);
    }
  }

  static EquipmentDao.InventoryMetadata inventoryMetadata(EquipmentDao owner,
      Connection connection,
      long inventoryMetadataId,
      long inputInventoryMetadataId,
      int inventoryMetadataIndex,
      int inputInventoryMetadataIndex) {
    try {
      Object currentValue;
      try (PreparedStatement findCharacterInventory =
          connection.prepareStatement(
              "SELECT"
                  + (" v.grade,v.durability,v.item_id,i.ItemLevel,i.EquipInfo_EquipPart,i.src"
                      + "_file,i.EquipInfo_Status_key,i.EquipInfo_Status_value,d.attack_power,v."
                      + "enhance_level")
                  + " FROM character_inventory v LEFT JOIN ItemInfo i ON i.row_id=(SELECT"
                  + " MIN(j.row_id) FROM ItemInfo j WHERE j.Id=v.item_id) LEFT JOIN item_detail d"
                  + " ON d.equip_id=i.row_id WHERE v.character_id=? AND v.id=? AND v.tab=? AND"
                  + " v.equipped=0")) {
        findCharacterInventory.setLong(1, inventoryMetadataId);
        findCharacterInventory.setLong(2, inputInventoryMetadataId);
        findCharacterInventory.setInt(3, inventoryMetadataIndex);

        try (ResultSet rows = findCharacterInventory.executeQuery()) {
          if (rows.next()
              && ItemHash.of(rows.getString("item_id")) == inputInventoryMetadataIndex) {
            return mapInventoryMetadata(owner, connection, inputInventoryMetadataId, rows);
          }

          currentValue = null;
        }
      }

      return (EquipmentDao.InventoryMetadata) currentValue;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Read inventory metadata failed: " + inputInventoryMetadataId, failure);
    }
  }

  static List<EquipmentDao.IncreaseStatus> parsePackageBaseStatuses(
      QuestRulesDao.Value currentValue) {
    ArrayList localEntries = new ArrayList();

    for (QuestRulesDao.Value localValue : currentValue.child("Statuses").children()) {
      String[] parts = localValue.value("ValueRange").replace("(", "").replace(")", "").split(",");
      if (parts.length != 2) {
        throw new IllegalArgumentException("Invalid package BaseStatus range");
      }

      float floatValue = Float.parseFloat(parts[0].trim());
      float currentFloatValue = Float.parseFloat(parts[1].trim());
      if (floatValue == currentFloatValue) {
        String value2 = localValue.value("IncreaseType");
        if (value2.isBlank()) {
          throw new IllegalArgumentException("Missing package IncreaseType");
        }

        String value3 = localValue.value("RelativeRate");
        localEntries.add(
            new EquipmentDao.IncreaseStatus(
                localValue.value("Id"),
                value2,
                floatValue,
                value3.isBlank() ? 1.0F : Float.parseFloat(value3)));
      }
    }

    return List.copyOf(localEntries);
  }

  static EquipmentDao.InventoryMetadata mapInventoryMetadata(EquipmentDao owner,
      Connection connection, long inputInventoryMetadataId, ResultSet rows) throws Exception {
    String currentGrade = rows.getString("grade");
    if (currentGrade != null && !currentGrade.isBlank()) {
      String equipInfoEquipPart = rows.getString("EquipInfo_EquipPart");
      if (equipInfoEquipPart != null
          && !equipInfoEquipPart.isBlank()
          && !equipInfoEquipPart.equals("NONE")) {
        TreeMap sortedLookup =
            new TreeMap<>(
                EquipmentDefinitionStatus.readXmlStatus(owner, rows.getString("src_file"), rows.getString("item_id")).values());
        EquipmentDefinitionStatus.mergePairs(
            sortedLookup,
            rows.getString("EquipInfo_Status_key"),
            rows.getString("EquipInfo_Status_value"));
        if (sortedLookup.containsKey("AttackPower")
            && rows.getObject("attack_power") instanceof Number number) {
          sortedLookup.put("AttackPower", number.floatValue());
        }

        EquipmentDefinitionStatus.scaleStatus(connection, Math.max(1, rows.getInt("ItemLevel")), sortedLookup);
        EquipmentDefinitionStatus.readInstanceStatus(
            connection, inputInventoryMetadataId, sortedLookup, new TreeMap<>(), new TreeMap<>());
        // This locally owned map also feeds the later ED8C metadata rewrite. Keep both
        // projections deterministic without publishing mutable state or making a second copy.
        return new EquipmentDao.InventoryMetadata(
            currentGrade,
            rows.getFloat("durability"),
            java.util.Collections.unmodifiableMap(sortedLookup),
            rows.getInt("enhance_level"));
      }

      return new EquipmentDao.InventoryMetadata(currentGrade, null, null);
    }

    return null;
  }

  static void readBaseStatusEntries(
      XMLStreamReader reader, String baseStatusKey, Map<String, Float> orderedLookup)
      throws javax.xml.stream.XMLStreamException {
    ArrayDeque arrayDeque = new ArrayDeque();
    int number = -1;
    boolean enabled = false;
    String currentText = null;

    while (reader.hasNext()) {
      int currentNumber = reader.next();
      if (currentNumber == 1) {
        String localName = reader.getLocalName();
        arrayDeque.addLast(localName);
        if ("item".equals(localName)
            && "Apple::Sdb::BaseStatusOptionDetail"
                .equals(reader.getAttributeValue(null, "type"))) {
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

        if (enabled
            && "ValueRange".equals(localName)
            && currentText != null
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

  static void readEquipmentStatusEntries(
      XMLStreamReader reader, String inputXmlStatusKey, Map<String, Float> orderedLookup)
      throws javax.xml.stream.XMLStreamException {
    ArrayDeque arrayDeque = new ArrayDeque();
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
