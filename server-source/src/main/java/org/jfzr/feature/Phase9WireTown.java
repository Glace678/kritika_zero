// 【模块职责】既有城镇工单及交易业务的数据库动作。
// 【上下游】由 Phase9Expansion 正常入口传递已确定的角色与事务；不修改协议或表。
// 【不变量】沿用现有写通道、价格、时钟和奖励条件；不向客户端委托判定。
// 【修改指南】同一业务在本文件内完成；新增情形先核合法来源及原有行为。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;
import org.jfzr.protocol.*;

final class Phase9WireTown {
  private Phase9WireTown() {}

  static int petition(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws Exception {
    switch (request.shape().opcode()) {
      case 0xC50F -> {
        require(
            !request.text(0).isBlank()
                && !request.text(1).isBlank()
                && request.text(0).length() <= 120
                && request.i(2) >= 0
                && request.i(2) <= 100);
        require(
            one(
                    connection,
                    "SELECT count(*) FROM p9_tickets WHERE owner=? AND created>?",
                    ctx.owner,
                    ctx.now - 60)
                == 0);
        return exec(
            connection,
            "INSERT INTO p9_tickets(owner,created,title,content,category) VALUES(?,?,?,?,?)",
            ctx.owner,
            ctx.now,
            request.text(0),
            request.text(1),
            request.i(2));
      }
      case 0x54C1 -> {
        return Phase9WirePetGarden.claimExplorationMap(ctx, connection, request);
      }
      case 0xDF8A -> {
        return Phase9WirePetGarden.claimPetStorage(ctx, connection, request);
      }
      default -> throw new IllegalArgumentException();
    }
  }

  static int trade(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws Exception {
    var market = new AuctionMarket(ctx.game);
    Integer fullListing = market.settleDisplayedListing(connection, request);
    if (fullListing != null) {
      return fullListing;
    }
    if (AuctionMarket.usesStock(connection)) {
      return market.stockTrade(connection, request);
    }
    if (request.shape().opcode() == 0x7373) {
      return market.register(connection, request);
    }

    long oid = request.oid(0);
    require(oid < 0 && oid != Long.MIN_VALUE);
    oid = -oid;
    String item =
        Phase9Expansion.text(connection, "SELECT item FROM p9_trades WHERE oid=? AND qty>0", oid);
    long seller = one(connection, "SELECT owner FROM p9_trades WHERE oid=?", oid);
    if (request.shape().opcode() == 0x9E6C) {
      require(seller == ctx.owner);
      int n = (int) one(connection, "SELECT qty FROM p9_trades WHERE oid=?", oid);
      require(
          exec(connection, "DELETE FROM p9_trades WHERE oid=? AND owner=?", oid, ctx.owner) == 1);
      ctx.game.credit(connection, item, n);
      return n;
    }
    require(seller != ctx.owner);
    int n = request.i(1);
    require(n > 0 && n <= 12);
    long cost =
        Math.multiplyExact(one(connection, "SELECT price FROM p9_trades WHERE oid=?", oid), n);
    require(
        exec(
                connection,
                "UPDATE p9_trades SET qty=qty-? WHERE oid=? AND qty>=? AND expires>?",
                n,
                oid,
                n,
                ctx.now)
            == 1);
    ctx.game.gold(connection, -cost);
    require(
        exec(
                connection,
                "UPDATE game_character SET gold=gold+? WHERE id=? AND gold+?<=2147483647",
                cost,
                seller,
                cost)
            == 1);
    ctx.game.credit(connection, item, n);
    return n;
  }
}
