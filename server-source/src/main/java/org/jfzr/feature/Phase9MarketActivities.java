// 【模块职责】本地市场库存、采购和托管物品提取。
// 【上下游】由 Phase9Endgame 正常入口传递已确定的角色与事务；不修改协议或表。
// 【不变量】沿用现有写通道、价格、时钟和奖励条件；不向客户端委托判定。
// 【修改指南】同一业务在本文件内完成；新增情形先核合法来源及原有行为。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.util.InventoryTabIndex;

final class Phase9MarketActivities {
  static final long ONLINE_IDEMPOTENCY_BUCKET_SECONDS = 1L;
  private static final String MARKET_MAIL_SENDER = "拍卖行";
  private static final String MARKET_MAIL_KIND = "AUCTION";
  private static final String BUY_MAIL_TITLE = "市场购买到货";
  private static final String BUY_MAIL_CONTENT =
      "背包已满，您在市场购买的物品已通过系统邮件寄出，请及时查收。";

  private record MailItemMeta(
      long rowId, String grade, double durability, int maxStack, int tab) {}

  private Phase9MarketActivities() {}

  /** A deterministic 30-minute bot auction. Only validated existing ItemInfo rows can be listed. */
  static void readWrittenMarketOffer(Connection connection, long oid, List<Offer> items)
      throws SQLException {
    try (var findP =
        connection.prepareStatement("SELECT item,price,stock FROM p9_market WHERE oid=?")) {
      findP.setLong(1, oid);
      try (var row = findP.executeQuery()) {
        if (row.next()) {
          items.add(new Offer(oid, row.getString(1), row.getLong(2), row.getInt(3)));
        }
      }
    }
  }

  static List<Offer> market(Phase9Endgame ctx) throws Exception {
    return ctx.write(
        connection -> {
          long epoch = Math.max(0L, ctx.now()) / 1800L;
          List<Offer> items = new ArrayList<>();
          try (var old =
              connection.prepareStatement(
                  "SELECT oid,item,price,stock FROM p9_market WHERE epoch=? ORDER BY oid")) {
            old.setLong(1, epoch);
            try (var rows = old.executeQuery()) {
              while (rows.next()) {
                items.add(
                    new Offer(rows.getLong(1), rows.getString(2), rows.getLong(3), rows.getInt(4)));
              }
            }
          }
          // Rotation is atomic. A committed nonempty page is authoritative until the next epoch.
          if (!items.isEmpty()) {
            return List.copyOf(items);
          }

          try (var findItemInfo =
                  connection.prepareStatement(
                      "WITH products AS (SELECT DISTINCT Id, CASE WHEN Id GLOB 'Avatar_*' THEN 1"
                          + " WHEN Id GLOB 'Material_*' THEN 2 ELSE 3 END AS kind FROM ItemInfo"
                          + " WHERE Id='Event_Bind_EnhanceStone' OR Id GLOB 'Material_*' OR Id GLOB"
                          + " 'Avatar_*'), ranked AS (SELECT Id,kind,row_number() OVER(PARTITION BY"
                          + " kind ORDER BY Id) AS rn FROM products) SELECT Id FROM ranked WHERE"
                          + " rn<=30 ORDER BY kind,Id");
              var rs = findItemInfo.executeQuery()) {
            while (rs.next()) {
              String id = rs.getString(1);
              int index = items.size();
              long oid = epoch * 100 + index + 1;
              boolean avatar = id.startsWith("Avatar_");
              int price =
                  (avatar ? 500 : 50)
                      * (85 + Math.floorMod(31 * id.hashCode() + epoch * 13, 31))
                      / 100;
              exec(
                  connection,
                  "INSERT OR IGNORE INTO p9_market VALUES(?,?,?,?,?)",
                  oid,
                  epoch,
                  id,
                  price,
                  avatar ? 1 : 12);
              readWrittenMarketOffer(connection, oid, items);
            }
          }
          Phase9Endgame.exec(connection, "DELETE FROM p9_market WHERE epoch<?", epoch - 2);
          return List.copyOf(items);
        });
  }

  static UUID deterministicNonce(long charId, long oid, int qty, long nowSec) {
    long bucket = Math.max(0L, nowSec) / ONLINE_IDEMPOTENCY_BUCKET_SECONDS;
    String key = "p9:market:buy:" + charId + ":" + oid + ":" + qty + ":" + bucket;
    return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
  }

  static void buyOnline(Phase9Endgame ctx, long id, int n) throws Exception {
    Phase9Endgame.require(ctx != null && id > 0 && n >= 1 && n <= 12);
    buy(ctx, id, n, deterministicNonce(ctx.who, id, n, ctx.now()));
  }

  static void buy(Phase9Endgame ctx, long id, int n, UUID nonce) throws Exception {
    Phase9Endgame.require(id > 0 && n >= 1 && n <= 12 && nonce != null);
    ctx.write(
        connection -> {
          Phase9Endgame.require(
              exec(
                      connection,
                      "INSERT OR IGNORE INTO p9_orders VALUES(?,?,?,?)",
                      ctx.who,
                      nonce.toString(),
                      id,
                      n)
                  == 1);
          Offer offer = loadActiveOffer(connection, id, Math.max(0L, ctx.now()) / 1800L, n);
          long unitPrice = offer.price();
          Phase9Endgame.require(unitPrice > 0 && unitPrice <= Integer.MAX_VALUE / n);
          long price = Math.multiplyExact(unitPrice, (long) n);
          Phase9Endgame.require(price > 0 && price <= Integer.MAX_VALUE);
          Phase9Endgame.require(
              exec(
                      connection,
                      "UPDATE p9_market SET stock=stock-? WHERE oid=? AND stock>=?",
                      n,
                      id,
                      n)
                  == 1);
          ctx.gold(connection, -price);
          deliverPurchasedItem(
              connection,
              ctx.who,
              "market:buy:" + id + ":" + nonce,
              offer.item(),
              n,
              BUY_MAIL_TITLE,
              BUY_MAIL_CONTENT);
          return true;
        });
  }

  private static Offer loadActiveOffer(Connection connection, long id, long epoch, int n)
      throws SQLException {
    try (var findP =
        connection.prepareStatement(
            "SELECT item,price,stock FROM p9_market WHERE oid=? AND epoch=? AND stock>=?")) {
      findP.setLong(1, id);
      findP.setLong(2, epoch);
      findP.setInt(3, n);
      try (var row = findP.executeQuery()) {
        Phase9Endgame.require(row.next());
        String item = row.getString(1);
        Phase9Endgame.require(item != null && !item.isBlank());
        return new Offer(id, item, row.getLong(2), row.getInt(3));
      }
    }
  }

  static void deliverPurchasedItem(
      Connection connection,
      long owner,
      String sourceKey,
      String item,
      int n,
      String mailTitle,
      String mailContent)
      throws Exception {
    Phase9Endgame.require(owner > 0 && item != null && !item.isBlank() && n > 0);
    enforceMaxPossessionLimit(connection, owner, item, n);
    if (hasRewardInventorySchema(connection)) {
      if (!tryGiveRewardInventory(connection, owner, item, n)) {
        deliverItemByMail(connection, owner, sourceKey, item, n, mailTitle, mailContent);
      }
      return;
    }
    if (TradeModels.tableExists(connection, "character_inventory")) {
      if (!tryGiveBridgeInventory(connection, owner, item, n)) {
        deliverItemByMail(connection, owner, sourceKey, item, n, mailTitle, mailContent);
      }
      return;
    }
    deliverItemByMail(connection, owner, sourceKey, item, n, mailTitle, mailContent);
  }

  private static void enforceMaxPossessionLimit(
      Connection connection, long owner, String item, int quantity) throws Exception {
    int limit = readMaxPossessionLimit(connection, item);
    if (limit <= 0) {
      return;
    }
    long owned = ownedCount(connection, owner, item);
    if (owned > (long) limit - quantity) {
      throw new IllegalArgumentException(
          "MAX_POSSESSION_LIMIT_EXCEEDED: item=" + item + " owned=" + owned
              + " buy=" + quantity + " limit=" + limit);
    }
  }

  private static int readMaxPossessionLimit(Connection connection, String item)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.columnExists(connection, "ItemInfo", "MaxPossessionLimit")) {
      return 0;
    }
    String sql = hasRewardInventorySchema(connection)
        ? "SELECT COALESCE(i.MaxPossessionLimit,0) FROM ItemInfo i "
            + "JOIN inventory_tab_map m ON m.code=i.InventoryTab AND m.code<>'PENDING' "
            + "WHERE i.Id=? ORDER BY i.row_id LIMIT 1"
        : "SELECT COALESCE(MaxPossessionLimit,0) FROM ItemInfo WHERE Id=? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, item);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long ownedCount(Connection connection, long owner, String item) throws Exception {
    long held = TradeModels.tableExists(connection, "character_inventory")
        ? RewardInventory.totalCount(connection, owner, item)
        : 0L;
    return Math.addExact(held, pendingMailItemCount(connection, owner, item));
  }

  private static long pendingMailItemCount(Connection connection, long owner, String item)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "track2_mail")
        || !TradeModels.columnExists(connection, "track2_mail", "owner")
        || !TradeModels.columnExists(connection, "track2_mail", "claimed")
        || !TradeModels.columnExists(connection, "track2_mail", "deleted")) {
      return 0L;
    }
    long total = 0L;
    boolean hasAttachments = TradeModels.tableExists(connection, "mail_attachments");
    if (hasAttachments) {
      String attachSql = "SELECT COALESCE(SUM(a.stack_count),0) FROM mail_attachments a "
          + "JOIN track2_mail m ON m.id=a.mail_id "
          + "WHERE m.owner=? AND m.claimed=0 AND m.deleted=0 AND a.item_id=? AND a.state='HELD'";
      total = Math.addExact(total, queryOwnerItemSum(connection, attachSql, owner, item));
    }
    if (TradeModels.columnExists(connection, "track2_mail", "item")
        && TradeModels.columnExists(connection, "track2_mail", "quantity")) {
      String legacySql = "SELECT COALESCE(SUM(m.quantity),0) FROM track2_mail m "
          + "WHERE m.owner=? AND m.claimed=0 AND m.deleted=0 AND m.item=? AND m.quantity>0"
          + (hasAttachments
              ? " AND NOT EXISTS (SELECT 1 FROM mail_attachments a WHERE a.mail_id=m.id AND a.state='HELD')"
              : "");
      total = Math.addExact(total, queryOwnerItemSum(connection, legacySql, owner, item));
    }
    return total;
  }

  private static long queryOwnerItemSum(
      Connection connection, String sql, long owner, String item) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setString(2, item);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static boolean tryGiveRewardInventory(
      Connection connection, long owner, String item, int n) throws Exception {
    Savepoint sp = connection.setSavepoint("p9_mkt_inv");
    try {
      RewardInventory.give(connection, owner, item, n);
      connection.releaseSavepoint(sp);
      return true;
    } catch (RewardInventory.Full full) {
      connection.rollback(sp);
      connection.releaseSavepoint(sp);
      return false;
    }
  }

  private static boolean tryGiveBridgeInventory(
      Connection connection, long owner, String item, int n) throws Exception {
    Savepoint sp = connection.setSavepoint("p9_mkt_bridge");
    try {
      HomesteadInventoryBridge.grantItem(connection, owner, item, defaultTabCode(item), "LOW", n);
      connection.releaseSavepoint(sp);
      return true;
    } catch (IllegalArgumentException full) {
      if (full.getMessage() == null || !full.getMessage().startsWith("INVENTORY_FULL")) {
        throw full;
      }
      connection.rollback(sp);
      connection.releaseSavepoint(sp);
      return false;
    }
  }

  private static void deliverItemByMail(
      Connection connection,
      long owner,
      String sourceKey,
      String item,
      int n,
      String mailTitle,
      String mailContent)
      throws SQLException {
    Phase9Endgame.require(TradeModels.tableExists(connection, "track2_mail"));
    ensureMailDeliveryTable(connection);
    MailItemMeta meta = readMailItemMeta(connection, item);
    int remaining = n;
    int part = 0;
    while (remaining > 0) {
      int chunk = Math.min(remaining, meta.maxStack());
      long uid = TradeModels.allocateSplitUid(connection);
      EscrowedItemSpec spec =
          new EscrowedItemSpec(
              uid,
              uid,
              item,
              meta.rowId(),
              meta.grade(),
              meta.durability(),
              chunk,
              0,
              null,
              meta.tab(),
              0);
      String key = part == 0 ? sourceKey : sourceKey + ":" + part;
      MailService.deliverEscrowedItem(
          connection,
          owner,
          key,
          mailTitle,
          mailContent,
          0,
          0L,
          0L,
          MARKET_MAIL_SENDER,
          MARKET_MAIL_KIND,
          spec);
      remaining -= chunk;
      part++;
    }
  }

  private static void ensureMailDeliveryTable(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
              + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
              + "source_key TEXT NOT NULL,"
              + "mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
              + "PRIMARY KEY(owner,source_key))");
    }
  }

  private static boolean hasRewardInventorySchema(Connection connection) throws SQLException {
    return TradeModels.tableExists(connection, "character_inventory")
        && TradeModels.tableExists(connection, "inventory_tab_map")
        && TradeModels.tableExists(connection, "ItemInfo")
        && TradeModels.columnExists(connection, "character_inventory", "slot_key")
        && TradeModels.columnExists(connection, "character_inventory", "item_serial")
        && TradeModels.columnExists(connection, "ItemInfo", "row_id")
        && TradeModels.columnExists(connection, "ItemInfo", "InventoryTab")
        && TradeModels.columnExists(connection, "ItemInfo", "MaxStackCount")
        && TradeModels.columnExists(connection, "ItemInfo", "MaxPossessionLimit")
        && TradeModels.columnExists(connection, "ItemInfo", "Grade")
        && TradeModels.columnExists(connection, "ItemInfo", "EquipInfo_MaxDurability");
  }

  private static MailItemMeta readMailItemMeta(Connection connection, String item)
      throws SQLException {
    String tabCode = defaultTabCode(item);
    int fallbackTab = HomesteadInventoryBridge.resolveTabValue(connection, tabCode);
    if (!TradeModels.tableExists(connection, "ItemInfo")) {
      return new MailItemMeta(0L, "LOW", 0.0, 9999, fallbackTab);
    }
    try (PreparedStatement ps = connection.prepareStatement(mailItemMetaQuery(connection))) {
      ps.setString(1, item);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new MailItemMeta(0L, "LOW", 0.0, 9999, fallbackTab);
        }
        String rawGrade = rs.getString(2);
        String grade = rawGrade == null || rawGrade.isBlank() ? "LOW" : rawGrade;
        int maxStack = Math.max(1, rs.getInt(4));
        String rawTab = rs.getString(5);
        String resolvedCode = rawTab == null || rawTab.isBlank() ? tabCode : rawTab;
        int tab = HomesteadInventoryBridge.resolveTabValue(connection, resolvedCode);
        if (tab < 0) {
          tab = InventoryTabIndex.of(tabCode);
        }
        return new MailItemMeta(rs.getLong(1), grade, rs.getDouble(3), maxStack, tab);
      }
    }
  }

  private static String mailItemMetaQuery(Connection connection) throws SQLException {
    String rowExpr = TradeModels.columnExists(connection, "ItemInfo", "row_id") ? "row_id" : "0";
    String gradeExpr = TradeModels.columnExists(connection, "ItemInfo", "Grade") ? "Grade" : "'LOW'";
    String durExpr =
        TradeModels.columnExists(connection, "ItemInfo", "EquipInfo_MaxDurability")
            ? "EquipInfo_MaxDurability"
            : "0.0";
    String stackExpr =
        TradeModels.columnExists(connection, "ItemInfo", "MaxStackCount")
            ? "MaxStackCount"
            : "9999";
    String tabExpr =
        TradeModels.columnExists(connection, "ItemInfo", "InventoryTab") ? "InventoryTab" : "''";
    return "SELECT "
        + rowExpr
        + ","
        + gradeExpr
        + ","
        + durExpr
        + ","
        + stackExpr
        + ","
        + tabExpr
        + " FROM ItemInfo WHERE Id=? LIMIT 1";
  }

  private static String defaultTabCode(String item) {
    if (item.startsWith("Avatar_")) {
      return "AVATAR_TAB";
    }
    if (item.startsWith("Material_")) {
      return "MATERIAL_TAB";
    }
    return "CONSUME_TAB";
  }

  /** Transfer from offline escrow only through the normal full-bag/ownership-aware grant. */
  static void redeem(Phase9Endgame ctx, String item, int n) throws Exception {
    Phase9Endgame.require(
        item != null && !item.isBlank() && !item.startsWith("P9_") && n >= 1 && n <= 12);
    ctx.write(
        connection -> {
          ctx.consume(connection, item, n);
          return RewardInventory.give(connection, ctx.who, item, n);
        });
  }
}
