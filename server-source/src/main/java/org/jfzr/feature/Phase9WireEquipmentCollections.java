// 【模块职责】外观、纹章收藏与已验证材料的扣取。
// 【上下游】由 Phase9Expansion 正常入口传递已确定的角色与事务；不修改协议或表。
// 【不变量】沿用现有写通道、价格、时钟和奖励条件；不向客户端委托判定。
// 【修改指南】同一业务在本文件内完成；新增情形先核合法来源及原有行为。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;
import org.jfzr.protocol.*;

final class Phase9WireEquipmentCollections {
  private Phase9WireEquipmentCollections() {}

  static int appearance(
      Phase9Expansion ctx, Connection connection, Phase9Wire.Request request, long acct)
      throws Exception {
    switch (request.shape().opcode()) {
      case 0xE292 -> {
        require(
            exec(
                    connection,
                    "UPDATE p9_selection SET active=? WHERE owner=? AND expires>?",
                    request.i(0),
                    ctx.owner,
                    ctx.now)
                == 1);
        return request.i(0);
      }
      case 0x70F6 -> {
        return exec(
            connection,
            "DELETE FROM p9_selection WHERE owner=? AND expires<=?",
            ctx.owner,
            ctx.now);
      }
      case 0xE9F1 -> {
        require(
            one(
                    connection,
                    "SELECT count(*) FROM p4_account_collection WHERE account_id=?"
                        + " AND collection_id=? AND category='TRANSFORM'",
                    acct,
                    request.text(0))
                > 0);
        return exec(
            connection,
            "INSERT OR REPLACE INTO p9_selection VALUES(?,?,?,0,?)",
            ctx.owner,
            request.i(1),
            request.text(0),
            Long.MAX_VALUE);
      }
      default -> {
        String id = ctx.take(connection, request.i(0), -1, 1, "*Transform*");
        return exec(
            connection,
            "INSERT OR REPLACE INTO p9_selection VALUES(?,0,?,?,?)",
            ctx.owner,
            id,
            request.shape().opcode() == 0x9631 ? 1 : 0,
            ctx.now + 3600);
      }
    }
  }

  static int crest(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws Exception {
    int op = request.shape().opcode();
    String item;
    if (op == 0xB7E4) {
      int a = org.jfzr.util.InventoryTabIndex.of(request.text(0)),
          b = org.jfzr.util.InventoryTabIndex.of(request.text(2));
      require(a < 12 && b < 12);
      String first = ctx.take(connection, request.i(1), a, 1, "Material_Crest_NormalGrowth*");
      require(first.startsWith("Material_Crest_NormalGrowth"));
      ctx.take(connection, request.i(3), b, 1, "Material_Crest_AdvancedGrowth*");
      ctx.data.crest =
          Phase9Expansion.text(
              connection,
              "SELECT Id FROM ItemInfo WHERE UsableInfo_Params_key='CrestId'"
                  + " AND Id GLOB 'CrestMaker_*_Bind' ORDER BY Id LIMIT 1");
      ctx.game.credit(connection, ctx.data.crest, 1);
      return 1;
    }
    if (op == 0x5B01) {
      if (CrestRegistration.authoritative(connection)) {
        ctx.data.crest = CrestRegistration.register(connection, ctx.game, request.i(0));
      } else {
        item = ctx.take(connection, request.i(0), 1, 1, "*Crest*");
        ctx.data.crest = ctx.fromItem(connection, item, "CrestId");
      }
      ctx.add(connection, "crest:" + ctx.data.crest, 1);
      return 1;
    }
    item = request.text(op == 0x2267 ? 1 : 0);
    require(
        one(connection, "SELECT v FROM p9_traits WHERE owner=? AND k=?", ctx.owner, "crest:" + item)
            > 0);
    if (op == 0x2267) {
      int n = ctx.materials(connection, request.list(0), "Material_Crest_*Growth*");
      ctx.add(connection, "enhance:" + item, n);
      return n;
    }
    if (op == 0x70E6) {
      return exec(
          connection, "DELETE FROM p9_traits WHERE owner=? AND k=?", ctx.owner, "growth:" + item);
    }

    require(request.i(2) > 0 && request.i(2) <= 10 && request.i(1) >= 0 && request.i(1) <= 3);
    ctx.game.consume(connection, "P9_Essence", request.i(2));
    ctx.add(connection, "growth:" + item, request.i(2));
    return request.i(2);
  }
}
