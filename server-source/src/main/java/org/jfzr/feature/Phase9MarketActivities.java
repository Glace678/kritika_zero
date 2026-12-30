// 【模块职责】本地市场库存、采购和托管物品提取。
// 【上下游】由 Phase9Endgame 正常入口传递已确定的角色与事务；不修改协议或表。
// 【不变量】沿用现有写通道、价格、时钟和奖励条件；不向客户端委托判定。
// 【修改指南】同一业务在本文件内完成；新增情形先核合法来源及原有行为。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;

final class Phase9MarketActivities {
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

  static void buy(Phase9Endgame ctx, long id, int n, UUID nonce) throws Exception {
    purchase(ctx, id, n, nonce, false);
  }

  /** 在线 0x3356 原子购买：同事务校验库存、扣减金币并直发背包，满包抛受控异常回滚。 */
  static void buyDirect(Phase9Endgame ctx, long id, int n, UUID nonce) throws Exception {
    purchase(ctx, id, n, nonce, true);
  }

  /** 在当前事务内直接入包；背包满或超过持有上限时抛出受控异常触发外层事务回滚。 */
  static void giveDirect(Connection connection, long owner, String item, int n) throws Exception {
    try {
      RewardInventory.give(connection, owner, item, n);
    } catch (RewardInventory.Full full) {
      throw new P12WaveStateDao.BusinessRejectionException(full.getMessage());
    }
  }

  private static void purchase(
      Phase9Endgame ctx, long id, int n, UUID nonce, boolean directToInventory) throws Exception {
    Phase9Endgame.require(id > 0 && n >= 1 && n <= 12 && nonce != null);
    ctx.write(
        connection -> {
          long epoch = Math.max(0L, ctx.now()) / 1800L;
          String item = reserveAndPay(connection, ctx, id, epoch, n, nonce);
          if (directToInventory) {
            giveDirect(connection, ctx.who, item, n);
          } else {
            ctx.credit(connection, item, n);
          }
          return true;
        });
  }

  private static String reserveAndPay(
      Connection connection, Phase9Endgame ctx, long id, long epoch, int n, UUID nonce)
      throws Exception {
    try (var findP =
        connection.prepareStatement(
            "SELECT item,price FROM p9_market WHERE oid=? AND epoch=? AND stock>=?")) {
      findP.setLong(1, id);
      findP.setLong(2, epoch);
      findP.setInt(3, n);
      try (var row = findP.executeQuery()) {
        Phase9Endgame.require(row.next());
        long unitPrice = row.getLong(2);
        Phase9Endgame.require(unitPrice > 0 && unitPrice <= Integer.MAX_VALUE / n);
        long price = unitPrice * n;
        String item = row.getString(1);
        Phase9Endgame.require(
            exec(
                    connection,
                    "INSERT OR IGNORE INTO p9_orders VALUES(?,?,?,?)",
                    ctx.who,
                    nonce.toString(),
                    id,
                    n)
                == 1);
        Phase9Endgame.require(
            exec(
                    connection,
                    "UPDATE p9_market SET stock=stock-? WHERE oid=? AND stock>=?",
                    n,
                    id,
                    n)
                == 1);
        ctx.gold(connection, -price);
        return item;
      }
    }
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
