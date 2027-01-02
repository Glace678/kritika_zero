// 【模块职责】按真实 item_serial、item_serial_hi、grade、durability 读取未装备背包并构建 13 页 0xF624 动态背包帧。
// 【上游入口与下游输出】供 FeatureInventoryMoves.sendDynamicInventory 与登录恢复委托调用，复用 InventoryDao.Item、InventoryCapacityDao 与 InventoryBuilder.build。
// 【线程模型与不变量】无状态纯只读单连接查询；严禁以行主键 id 替代 item_serial，发现 item_serial <= 0 显式抛 IllegalStateException，SQL 异常不静默吞没。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整列映射或线缆序列号校验后，运行 server-source/build.py 并执行 L079_DynamicInventorySerialGuardTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.protocol.InventoryBuilder;
import org.jfzr.protocol.Packet;

public final class L079_DynamicInventorySerialGuard {
  public static final int TAB_COUNT = 13;
  public static final int OPCODE_INVENTORY_TABLE = 63012;
  private static final long UNSIGNED_INT32_MASK = 0xFFFFFFFFL;

  private static final String QUERY_DYNAMIC_INVENTORY =
      "SELECT id, character_id, slot_key, slot_index, tab, item_serial, item_serial_hi,"
          + " item_id, item_row_id, grade, durability, stack_count, equipped"
          + " FROM character_inventory"
          + " WHERE character_id = ? AND equipped = 0 AND slot_index >= 0"
          + " ORDER BY tab, slot_index, id";

  private L079_DynamicInventorySerialGuard() {}

  public static Map<Integer, List<InventoryDao.Item>> loadDynamicInventoryByTab(
      Database db, long characterId) {
    Objects.requireNonNull(db, "db");
    requirePositiveCharacterId(characterId);
    try (Connection connection = db.open()) {
      return loadDynamicInventoryByTab(connection, characterId);
    } catch (IllegalStateException | IllegalArgumentException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new IllegalStateException("查询动态背包失败: " + characterId, failure);
    }
  }

  public static List<Packet> buildDynamicInventoryPackets(
      Database db, String account, String characterName, long characterId) {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(account, "account");
    Objects.requireNonNull(characterName, "characterName");
    requirePositiveCharacterId(characterId);
    try (Connection connection = db.open()) {
      Map<Integer, List<InventoryDao.Item>> byTab =
          loadDynamicInventoryByTab(connection, characterId);
      return buildPacketsInConnection(connection, account, characterName, characterId, byTab);
    } catch (IllegalStateException | IllegalArgumentException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new IllegalStateException("构建动态背包帧失败: " + characterId, failure);
    }
  }

  public static void assertWireSerialMatchesDb(long dbItemSerial, long wireSerialU32) {
    if (dbItemSerial <= 0L) {
      throw new IllegalStateException(
          "Invalid DB item_serial (must be > 0): " + dbItemSerial);
    }
    long expectedU32 = dbItemSerial & UNSIGNED_INT32_MASK;
    if (wireSerialU32 != expectedU32) {
      throw new IllegalStateException(
          "0xF624 wire serial mismatch: expected u32="
              + expectedU32
              + " (dbItemSerial="
              + dbItemSerial
              + "), actual="
              + wireSerialU32);
    }
  }

  private static Map<Integer, List<InventoryDao.Item>> loadDynamicInventoryByTab(
      Connection connection, long characterId) throws SQLException {
    TreeMap<Integer, List<InventoryDao.Item>> grouped = new TreeMap<>();
    try (PreparedStatement query = connection.prepareStatement(QUERY_DYNAMIC_INVENTORY)) {
      query.setLong(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          int tab = rows.getInt("tab");
          InventoryDao.Item item = readValidatedItem(rows, characterId);
          grouped.computeIfAbsent(tab, key -> new ArrayList<>()).add(item);
        }
      }
    }
    TreeMap<Integer, List<InventoryDao.Item>> immutable = new TreeMap<>();
    for (Map.Entry<Integer, List<InventoryDao.Item>> entry : grouped.entrySet()) {
      immutable.put(entry.getKey(), List.copyOf(entry.getValue()));
    }
    return Collections.unmodifiableMap(immutable);
  }

  private static InventoryDao.Item readValidatedItem(ResultSet rows, long characterId)
      throws SQLException {
    long rowId = rows.getLong("id");
    long itemSerial = rows.getLong("item_serial");
    if (itemSerial <= 0L) {
      throw new IllegalStateException(
          "Refusing to fall back to row id for invalid item_serial: rowId="
              + rowId
              + ", characterId="
              + characterId
              + ", item_serial="
              + itemSerial);
    }
    return new InventoryDao.Item(
        rowId,
        rows.getLong("character_id"),
        rows.getInt("slot_key"),
        rows.getInt("slot_index"),
        itemSerial,
        rows.getLong("item_serial_hi"),
        rows.getString("item_id"),
        rows.getLong("item_row_id"),
        rows.getString("grade"),
        rows.getDouble("durability"),
        rows.getInt("stack_count"),
        rows.getInt("equipped") != 0);
  }

  private static List<Packet> buildPacketsInConnection(
      Connection connection,
      String account,
      String characterName,
      long characterId,
      Map<Integer, List<InventoryDao.Item>> byTab)
      throws Exception {
    List<Packet> packets = new ArrayList<>(TAB_COUNT);
    for (int tab = 0; tab < TAB_COUNT; tab++) {
      List<InventoryDao.Item> entries = byTab.getOrDefault(tab, List.of());
      int capacity = InventoryCapacityDao.capacity(connection, characterId, tab);
      byte[] payload = InventoryBuilder.build(account, characterName, tab, entries, capacity);
      if (payload == null) {
        throw new IllegalStateException(
            "InventoryBuilder.build returned null for characterId="
                + characterId
                + ", tab="
                + tab);
      }
      packets.add(new Packet(OPCODE_INVENTORY_TABLE, payload));
    }
    return List.copyOf(packets);
  }

  private static void requirePositiveCharacterId(long characterId) {
    if (characterId <= 0L) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
  }
}
