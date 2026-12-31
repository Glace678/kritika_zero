// 【模块职责】为商人回购保存并刷新与出售票据对应的物品预览。
// 【上游入口与下游输出】出售事务 capture 写 track2_merchant_preview；publish 发 0x1561，回购发送槽回执。
// 【线程模型与不变量】在物品仍存在的出售事务内捕获；展示由当前角色和商人筛选。
// 【安全修改指南（供人类与轻量 AI 阅读）】不要以预览作为可领取权威，核对界面、快照和票据三者一致。

package org.jfzr.economy;

import java.sql.*;
import java.util.*;
import org.jfzr.economy.zenith.EconomyWriteReplayGuard.VerifiedEnvelope;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/**
 * Bind an unsigned zero-based native index to the exact sale advertised to this session. Never
 * interpret an index as a ticket or index a freshly reordered SQL query on redemption.
 */
public final class RebuyWire {
  private record Ref(long ticket, byte[] preview, int price) {}

  private record Shown(int owner, String vendor, List<Long> tickets) {}

  private static final Map<Session, Shown> VIEW = Collections.synchronizedMap(new WeakHashMap<>());

  /** Called only in the sale's BEGIN IMMEDIATE while the instance still exists. */
  public static void capture(
      Connection connection, long sale, long owner, long instance, int quantity)
      throws SQLException {
    byte[] preview;
    try (var findCharacterInventory =
        connection.prepareStatement(
            "SELECT slot_index,tab,item_row_id,item_id,stack_count,option_choice FROM character_inventory WHERE id=? AND character_id=? AND equipped=0")) {
      findCharacterInventory.setLong(1, instance);
      findCharacterInventory.setLong(2, owner);
      try (var currentRows = findCharacterInventory.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalArgumentException("Sale source no longer in bag");
        }

        var row =
            new FeatureDb.InvRow(
                instance,
                currentRows.getInt(1),
                currentRows.getInt(2),
                currentRows.getLong(3),
                currentRows.getString(4),
                currentRows.getInt(5),
                false,
                currentRows.getString(6));
        preview =
            NativeItemCodec.encode(InventoryItemBusiness.inventory(connection, row, quantity));
      }
    }
    try (var statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE IF NOT EXISTS track2_merchant_preview(sale INTEGER PRIMARY KEY REFERENCES track2_merchant_sale(id) ON DELETE CASCADE, item BLOB NOT NULL)");
    }
    EconomyTransaction.change(
        connection, "INSERT INTO track2_merchant_preview(sale,item) VALUES(?,?)", sale, preview);
  }

  /** Full replacement: stale indexes or another merchant's rows cannot be revived by a request. */
  public static void publish(GameContext gameContext, Session clientSession, String vendor)
      throws SQLException {
    int owner = EconomySession.owner(gameContext, clientSession, true);
    var role = gameContext.characters().findById(owner);
    if (role == null) {
      return;
    }

    if (!vendor.equals(clientSession.visibleNpc(ItemHash.of(vendor)))) {
      return;
    }

    List<Ref> rows;
    try (var db = gameContext.database().open()) {
      rows = loadVisibleOffers(db, owner, vendor);
    }
    var packetWriter =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(clientSession.account()))
            .bytes(RoleListBuilder.wstr(role.name()))
            .fieldTag("RebuyItems")
            .u16(14652)
            .u32(rows.size());
    for (int i = 0; i < rows.size(); i++) {
      var item = rows.get(i);
      packetWriter
          .fieldTag("item_" + i)
          .fieldTag("Apple::PlayerInfo::RebuyInfo")
          .fieldTag("Item")
          .bytes(item.preview)
          .u32(item.price);
    }
    if (!EconomySession.same(clientSession, owner)) {
      return;
    }

    VIEW.put(clientSession, new Shown(owner, vendor, rows.stream().map(Ref::ticket).toList()));
    gameContext.sendPacket(clientSession, new Packet(0x1561, packetWriter.toByteArray()));
  }

  private static List<Ref> loadVisibleOffers(Connection db, int owner, String vendor)
      throws SQLException {
    String expireFilter = hasSaleExpireColumn(db) ? BuyBackService.UNEXPIRED_SALE_S : "";
    String sql =
        "SELECT id,item,sold_for FROM ("
            + "SELECT s.id,p.item,s.sold_for FROM track2_merchant_sale s "
            + "JOIN track2_merchant_preview p ON p.sale=s.id "
            + "WHERE s.owner=? AND s.vendor=?"
            + expireFilter
            + " ORDER BY s.id DESC LIMIT "
            + BuyBackService.LIMIT
            + ") ORDER BY id";
    var rows = new ArrayList<Ref>();
    try (var findTrack = db.prepareStatement(sql)) {
      findTrack.setLong(1, owner);
      findTrack.setString(2, vendor);
      try (var currentRows = findTrack.executeQuery()) {
        while (currentRows.next()) {
          rows.add(new Ref(currentRows.getLong(1), currentRows.getBytes(2), currentRows.getInt(3)));
        }
      }
    }
    return rows;
  }

  private static boolean hasSaleExpireColumn(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery("PRAGMA table_info(track2_merchant_sale)")) {
      while (rows.next()) {
        if ("expire_time".equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  static void clear(Session clientSession) {
    VIEW.remove(clientSession);
  }

  static void restore(GameContext gameContext, Session clientSession, long index, long result)
      throws Exception {
    restore(gameContext, clientSession, index, result, null);
  }

  static void restore(
      GameContext gameContext,
      Session clientSession,
      long index,
      long result,
      VerifiedEnvelope envelope)
      throws Exception {
    int owner = EconomySession.owner(gameContext, clientSession, true);
    var shown = VIEW.get(clientSession);
    if (result != 0
        || shown == null
        || shown.owner != owner
        || index < 0
        || index >= shown.tickets.size()
        || !shown.vendor.equals(clientSession.visibleNpc(ItemHash.of(shown.vendor)))) {
      throw new IllegalArgumentException("No matching advertised sale");
    }

    BuyBackSync.restore(
        gameContext,
        clientSession,
        ItemHash.of(shown.vendor),
        shown.tickets.get((int) index),
        envelope);
    if (EconomySession.same(clientSession, owner)) {
      VIEW.remove(clientSession);
      gameContext.sendPacket(
          clientSession, new Packet(0xBF00, new PacketWriter().u32(index).u32(0).toByteArray()));
      publish(gameContext, clientSession, shown.vendor);
    }
  }

  private RebuyWire() {}
}
