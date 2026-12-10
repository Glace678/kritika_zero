package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/** Writes a local-game wallet debit, delivery and receipt under the same SQLite writer reservation. */
final class FeatureLedger {
  private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private FeatureLedger() {}

  private static PreparedStatement query(Connection c, String sql, Object... args) throws SQLException {
    var q = c.prepareStatement(sql);
    try {
      for (int i = 0; i < args.length; i++) q.setObject(i + 1, args[i]);
      return q;
    } catch (SQLException ex) {
      try { q.close(); } catch (SQLException close) { ex.addSuppressed(close); }
      throw ex;
    }
  }

  private static int value(Connection c, String sql, Object... args) throws SQLException {
    try (var q = query(c, sql, args); var r = q.executeQuery()) { return r.next() ? r.getInt(1) : 0; }
  }

  private static String text(Connection c, String sql, Object... args) throws SQLException {
    try (var q = query(c, sql, args); var r = q.executeQuery()) { return r.next() ? r.getString(1) : null; }
  }

  private static void write(Connection c, String sql, Object... args) throws SQLException {
    try (var q = query(c, sql, args)) {
      if (q.executeUpdate() != 1) throw new SQLException("Local ledger update did not affect exactly one row");
    }
  }

  private record Item(long row, String item, boolean member, int price, int shelf, int limit, String memo) { }

  private static Item item(Connection c, FeatureDb db, String id) throws SQLException {
    String sql = "SELECT item_row_id,item_id,category,price_point,on_shelf,purchase_limit,memo FROM "
        + db.catalog() + " WHERE product_id=?";
    try (var q = query(c, sql, id); var r = q.executeQuery()) {
      return r.next() ? new Item(r.getLong(1), r.getString(2), "MEMBERSHIP".equalsIgnoreCase(r.getString(3)),
          r.getInt(4), r.getInt(5), r.getInt(6), r.getString(7)) : null;
    }
  }

  static FeatureService.Result purchase(FeatureDb db, long account, long role, String id) {
    try (var c = db.database().open(); var tx = new WriteTxn(c)) {
      int cash = value(c, "SELECT cash_point FROM account WHERE id=?", account);
      Item item = item(c, db, id);
      if (item == null) return new FeatureService.Result(false, "NO_PRODUCT", "商品不存在", cash);
      if (item.shelf != 1) return new FeatureService.Result(false, "OFF_SHELF", "商品已下架", cash);
      if (item.price < 1 || cash < item.price) return new FeatureService.Result(false, "NO_CASH", "点券不足", cash);
      if ((!item.member || role > 0) && value(c, "SELECT COUNT(*) FROM game_character WHERE id=? AND account_id=?",
          role, account) != 1) return new FeatureService.Result(false, "UNAVAILABLE", "角色不可用", cash);
      if (!item.member) {
        if (item.row < 1 || db.soloEnabled()) return new FeatureService.Result(false, "UNAVAILABLE", "商品不可用", cash);
        if (value(c, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=? AND status='STORED'",
            role) >= FeatureConfig.STORAGE_CAP) return new FeatureService.Result(false, "STORAGE_FULL", "保存箱已满", cash);
        if (item.limit > 0 && value(c, "SELECT COUNT(*) FROM cash_purchase_log WHERE character_id=? AND product_id=?"
            + " AND result='OK'", role, id) >= item.limit) return new FeatureService.Result(false, "LIMIT", "已达限购", cash);
      }
      write(c, "UPDATE account SET cash_point=cash_point-? WHERE id=? AND cash_point>=?", item.price, account, item.price);
      if (item.member) extend(c, account, FeatureService.parseDays(item.memo), DailyGrants.now());
      else write(c, "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,status,tab,slot_index,"
          + "stack_count) VALUES(?,?,?,?,'STORED','PURCHASE',?,1)", role, item.row, item.item, id,
          db.nextSlotIndex(c, role, "PURCHASE"));
      write(c, "INSERT INTO cash_purchase_log(account_id,character_id,product_id,price_point,cash_point_after,result)"
          + " VALUES(?,?,?,?,?,'OK')", account, role, id, item.price, cash - item.price);
      tx.commit();
      return new FeatureService.Result(true, "OK", item.member ? "会员续费 " + FeatureService.parseDays(item.memo) + " 天" : "购买成功", cash - item.price);
    } catch (SQLException ex) {
      throw new IllegalStateException("Local checkout rolled back", ex);
    }
  }

  static void extend(FeatureDb db, long account, int days) {
    try (var c = db.database().open(); var tx = new WriteTxn(c)) {
      extend(c, account, days, DailyGrants.now());
      tx.commit();
    } catch (SQLException ex) {
      throw new IllegalStateException("Membership renewal rolled back", ex);
    }
  }

  private static LocalDateTime expire(String raw) {
    try { return FeaturePackets.parseExpire(raw); }
    catch (java.time.DateTimeException invalidLegacyDate) { return null; }
  }

  private static void extend(Connection c, long account, int days, LocalDateTime now) throws SQLException {
    if (days < 1) throw new IllegalArgumentException("Membership duration must be positive");
    var previous = expire(text(c, "SELECT membership_expire FROM account_vip WHERE account_id=?", account));
    var expiry = (previous != null && previous.isAfter(now) ? previous : now).plusDays(days).format(DATE);
    write(c, "INSERT INTO account_vip(account_id,membership_expire) VALUES(?,?) ON CONFLICT(account_id) DO UPDATE"
        + " SET membership_expire=excluded.membership_expire,updated_at=CURRENT_TIMESTAMP", account, expiry);
  }

  static boolean dailyVip(FeatureDb db, long account, LocalDateTime now) {
    String day = DailyGrants.businessDay(now).toString();
    try (var c = db.database().open(); var tx = new WriteTxn(c)) {
      long points = 0;
      String ticket = null;
      try (var q = query(c, "SELECT vip_point,last_daily_grant,noble_ticket_expire FROM account_vip WHERE account_id=?",
          account); var r = q.executeQuery()) {
        if (r.next()) {
          String previousDay = r.getString(2);
          if (previousDay != null && previousDay.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")
              && previousDay.compareTo(day) >= 0) return false;
          points = r.getLong(1);
          ticket = r.getString(3);
        }
      }
      if (points >= FeatureConfig.VIP_POINT_CAP) return false;
      var until = expire(ticket);
      long grant = (long)FeatureConfig.DAILY_VIP_POINT * (until != null && until.isAfter(now) ? 2 : 1);
      long next = Math.min(FeatureConfig.VIP_POINT_CAP, points + grant);
      write(c, "INSERT INTO account_vip(account_id,vip_point,vip_step,last_daily_grant) VALUES(?,?,?,?)"
          + " ON CONFLICT(account_id) DO UPDATE SET vip_point=excluded.vip_point,vip_step=excluded.vip_step,"
          + "last_daily_grant=excluded.last_daily_grant,updated_at=CURRENT_TIMESTAMP",
          account, next, FeatureConfig.stepFor(next), day);
      tx.commit();
      return true;
    } catch (SQLException ex) {
      throw new IllegalStateException("Daily loyalty grant rolled back", ex);
    }
  }
}
