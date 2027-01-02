// 【模块职责】按装备实例持久化变更的染色通道并扣减染色点。
// 【上游入口与下游输出】DyePointService 触发；p3_dye 提供实例颜色，返回前后点数。
// 【线程模型与不变量】颜色与扣点一起提交；重复写相同颜色不再收费。
// 【安全修改指南（供人类与轻量 AI 阅读）】改通道校验应测试错误实例、同色重放与余额不足。

package org.jfzr.feature;

import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.economy.EconomyTransaction;
import org.jfzr.economy.TradeModels;

/**
 * Dye charges and all selected channels commit together. Replaying a chosen color costs nothing.
 */
public final class AvatarDyes {
  private AvatarDyes() {}

  public record Change(int tab, int slot, Map<Integer, Integer> channels) {}

  public record Wallet(int oldPoints, int newPoints) {}

  public static Map<Integer, Integer> palette(Database db, long instance) {
    var colors = new TreeMap<Integer, Integer>();
    try (var connection = db.open();
        var findP =
            connection.prepareStatement(
                "SELECT channel,color FROM p3_dye WHERE instance=? ORDER BY channel")) {
      findP.setLong(1, instance);
      try (var rows = findP.executeQuery()) {
        while (rows.next()) {
          colors.put(rows.getInt(1), rows.getInt(2));
        }
      }
      return Collections.unmodifiableMap(colors);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read dye channels", sqlFailure);
    }
  }

  private static void readPaletteBatch(
      java.sql.Connection connection,
      List<Long> ids,
      int start,
      Map<Long, Map<Integer, Integer>> result)
      throws SQLException {
    int count = Math.min(200, ids.size() - start);
    String marks = String.join(",", Collections.nCopies(count, "?"));
    try (var findP =
        connection.prepareStatement(
            "SELECT instance,channel,color FROM p3_dye WHERE instance IN ("
                + marks
                + ") ORDER BY instance,channel")) {
      for (int i = 0; i < count; i++) {
        findP.setLong(i + 1, ids.get(start + i));
      }

      try (var row = findP.executeQuery()) {
        while (row.next()) {
          result
              .computeIfAbsent(row.getLong(1), k -> new TreeMap<>())
              .put(row.getInt(2), row.getInt(3));
        }
      }
    }
  }

  public static Map<Long, Map<Integer, Integer>> palettes(Database db, Collection<Long> instances) {
    var ids = new ArrayList<>(new LinkedHashSet<>(instances));
    if (ids.isEmpty()) {
      return Map.of();
    }

    var result = new HashMap<Long, Map<Integer, Integer>>();
    try (var connection = db.open()) {
      connection.setAutoCommit(false);
      for (int start = 0; start < ids.size(); start += 200) {
        readPaletteBatch(connection, ids, start, result);
      }
      connection.commit();
      return result;
    } catch (SQLException ex) {
      throw new IllegalStateException("Read wardrobe palettes", ex);
    }
  }

  private static Map<Integer, Integer> readNormalDyeCosts(java.sql.Connection connection)
      throws SQLException {
    var normal = new HashMap<Integer, Integer>();
    try (var findAvatarDyePaletteInfo =
            connection.prepareStatement(
                "SELECT PaletteColorTable,RequiredDyePoint FROM AvatarDyePaletteInfo WHERE"
                    + " IsNormal='true'");
        var currentRows = findAvatarDyePaletteInfo.executeQuery()) {
      while (currentRows.next()) {
        addPalettePrice(normal, currentRows.getString(1), currentRows.getInt(2));
      }
    }
    return normal;
  }

  private static void addPalettePrice(Map<Integer, Integer> prices, String group, int price) {
    if (price < 0) {
      throw new IllegalStateException("Ambiguous dye cost");
    }
    for (String token : group.split("\\|")) {
      int color = Integer.parseInt(token);
      if (prices.put(color, price) != null) {
        throw new IllegalStateException("Ambiguous dye cost");
      }
    }
  }

  private static long verifyDyeableWornItem(
      java.sql.PreparedStatement findP, long cid, Change change, AppearanceCatalog rules)
      throws SQLException {
    findP.setLong(1, cid);
    findP.setInt(2, change.tab);
    findP.setInt(3, change.slot);
    long id;
    try (var localRows = findP.executeQuery()) {
      if (!localRows.next()
          || !rules.isDyeable(
              localRows.getString(2),
              localRows.getString(3),
              localRows.getString(5),
              "true".equals(localRows.getString(4)))) {
        throw new IllegalArgumentException("Item cannot be dyed");
      }
      id = localRows.getLong(1);
    }
    return id;
  }

  private static int applyDyeChannels(
      Change change,
      AppearanceCatalog rules,
      Map<Integer, Integer> normal,
      java.sql.PreparedStatement old,
      java.sql.PreparedStatement put,
      long id,
      int cost)
      throws SQLException {
    for (var entry : change.channels.entrySet()) {
      int ch = entry.getKey(), color = entry.getValue();
      if (ch < 0 || ch > 3 || !normal.containsKey(color) || !rules.colors.containsKey(color)) {
        throw new IllegalArgumentException("Unknown channel or non-basic palette");
      }

      old.setLong(1, id);
      old.setInt(2, ch);
      int prior;
      try (var rows2 = old.executeQuery()) {
        prior = rows2.next() ? rows2.getInt(1) : 0;
      }
      if (prior == color) {
        continue;
      }

      cost = Math.addExact(cost, normal.get(color));
      put.setLong(1, id);
      put.setInt(2, ch);
      put.setInt(3, color);
      if (put.executeUpdate() != 1) {
        throw new SQLException("Dye channel was not saved");
      }
    }
    return cost;
  }

  private static final String EXPIRE_FILTER_CLAUSE =
      " AND (trim(coalesce(v.expire_time,''), ' ' || char(9) || char(10) || char(13))=''"
          + " OR julianday(v.expire_time) > julianday('now'))";

  private static boolean hasInventoryExpireTimeColumn(Connection connection) throws SQLException {
    try (var statement = connection.prepareStatement("PRAGMA table_info(character_inventory)");
        var rows = statement.executeQuery()) {
      while (rows.next()) {
        if ("expire_time".equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static int applyDyeRows(
      java.sql.Connection connection,
      long cid,
      List<Change> input,
      AppearanceCatalog rules,
      Map<Integer, Integer> normal)
      throws SQLException {
    int cost = 0;
    var touched = new HashSet<String>();
    String expireClause =
        StockLedgerRows.hasColumn(connection, "character_inventory", "expire_time")
            ? " AND (trim(coalesce(v.expire_time,''), ' ' || char(9) || char(10) || char(13))=''"
                + " OR julianday(v.expire_time) > julianday('now'))"
            : "";
    try (var findP =
            connection.prepareStatement(
                "SELECT v.id,i.Id,i.Grade,i.Dyeable,i.EquipInfo_EquipPart FROM p3_worn w JOIN"
                    + " character_inventory v ON v.id=w.instance AND v.character_id=w.character_id"
                    + " AND v.equipped=1"
                    + expireClause
                    + " JOIN ItemInfo i ON i.row_id=v.item_row_id AND"
                    + " i.Id=v.item_id WHERE w.character_id=? AND w.tab=? AND w.slot=?");
        var old =
            connection.prepareStatement("SELECT color FROM p3_dye WHERE instance=? AND channel=?");
        var put =
            connection.prepareStatement(
                "INSERT INTO p3_dye(instance,channel,color) VALUES(?,?,?) ON"
                    + " CONFLICT(instance,channel) DO UPDATE SET color=excluded.color")) {
      for (var change : input) {
        if (change.tab < 1
            || change.tab > 2
            || change.channels.isEmpty()
            || change.channels.size() > 4
            || !touched.add(change.tab + ":" + change.slot)) {
          throw new IllegalArgumentException("Invalid duplicate dye target");
        }

        long id = verifyDyeableWornItem(findP, cid, change, rules);
        cost = applyDyeChannels(change, rules, normal, old, put, id, cost);
      }
    }
    return cost;
  }

  public static Wallet dye(Database db, long cid, List<Change> input) {
    var rules = SoloGuildProgress.catalog(db);
    if (rules == null || input.isEmpty() || input.size() > 30) {
      throw new IllegalArgumentException("Dye catalog/request unavailable");
    }

    try (var connection = db.open();
        var tx = new WriteTxn(connection)) {
      var account = walletOwner(connection, cid);
      var prices = readNormalDyeCosts(connection);
      int cost = applyDyeRows(connection, cid, input, rules, prices);
      charge(connection, account.id(), cost);
      tx.commit();
      return new Wallet(account.points(), account.points() - cost);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Apply dye", sqlFailure);
    }
  }

  private record DyeAccount(long id, int points) {}

  private static DyeAccount walletOwner(Connection connection, long character) throws SQLException {
    String query =
        "SELECT ch.account_id,coalesce(a.points,0) FROM game_character ch LEFT JOIN"
            + " account_dye_point a ON a.account_id=ch.account_id WHERE ch.id=?"
            + EconomyTransaction.activeCharacterClause(connection, "ch");
    try (var owner = connection.prepareStatement(query)) {
      owner.setLong(1, character);
      try (var row = owner.executeQuery()) {
        if (!row.next()) {
          throw new IllegalArgumentException("Unknown character");
        }
        return new DyeAccount(row.getLong(1), row.getInt(2));
      }
    }
  }

  private static void charge(Connection connection, long account, int cost) throws SQLException {
    if (cost == 0) {
      return;
    }
    String update = "UPDATE account_dye_point SET points=points-? WHERE account_id=? AND points>=?";
    try (var wallet = connection.prepareStatement(update)) {
      wallet.setInt(1, cost);
      wallet.setLong(2, account);
      wallet.setInt(3, cost);
      if (wallet.executeUpdate() != 1) {
        throw new IllegalArgumentException("Insufficient dye points");
      }
    }
  }
}
