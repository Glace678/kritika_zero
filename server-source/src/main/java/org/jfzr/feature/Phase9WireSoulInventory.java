// 【模块职责】魂石识别、创建与装备状态的写入及响应。
// 【上下游】由 Phase9Expansion 正常入口传递已确定的角色与事务；不修改协议或表。
// 【不变量】沿用现有写通道、价格、时钟和奖励条件；不向客户端委托判定。
// 【修改指南】同一业务在本文件内完成；新增情形先核合法来源及原有行为。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;
import org.jfzr.protocol.*;

final class Phase9WireSoulInventory {
  private Phase9WireSoulInventory() {}

  static Phase9ResponseData.Soul readSoul(Phase9Expansion ctx, Connection connection, long id)
      throws SQLException {
    try (var findP =
        connection.prepareStatement(
            "SELECT kind,lvl,identified,equipped FROM p9_souls WHERE owner=? AND oid=?")) {
      findP.setLong(1, ctx.owner);
      findP.setLong(2, id);
      try (var rows = findP.executeQuery()) {
        require(rows.next());
        return new Phase9ResponseData.Soul(
            id,
            ctx.owner,
            rows.getString(1),
            rows.getInt(2),
            rows.getInt(3) == 1,
            rows.getInt(4) == 1);
      }
    }
  }

  static void createSoul(Phase9Expansion ctx, Connection connection, String kind, int level)
      throws SQLException {
    require(one(connection, "SELECT count(*) FROM SoulInfo WHERE Id=?", kind) > 0);
    exec(connection, "INSERT INTO p9_souls(owner,kind,lvl) VALUES(?,?,?)", ctx.owner, kind, level);
    ctx.data.added.add(readSoul(ctx, connection, one(connection, "SELECT last_insert_rowid()")));
  }

  static int openStones(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws Exception {
    int n = request.i(1);
    require(n >= 1 && n <= 20);
    require(one(connection, "SELECT count(*) FROM p9_souls WHERE owner=?", ctx.owner) + n <= 256);
    String item = ctx.take(connection, request.i(0), 1, n, "*Soul*");
    String kind = ctx.fromItem(connection, item, "SoulId");
    for (int i = 0; i < n; i++) {
      String id =
          kind.equals("RANDOM")
              ? Phase9Expansion.text(
                  connection,
                  "SELECT Id FROM SoulInfo WHERE Grade="
                      + "(SELECT Grade FROM ItemInfo WHERE Id=? LIMIT 1) ORDER BY random() LIMIT 1",
                  item)
              : kind;
      createSoul(ctx, connection, id, 0);
    }
    return n;
  }

  static int singleSoul(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws Exception {
    int op = request.shape().opcode();
    long id = request.oid(0);
    if (op == 0x0BA8) {
      ctx.game.consume(connection, "P9_Essence", 1);
      require(
          exec(
                  connection,
                  "UPDATE p9_souls SET lvl=lvl+1 WHERE owner=? AND oid=? AND lvl<15",
                  ctx.owner,
                  id)
              == 1);
      ctx.data.points =
          (int)
              one(
                  connection,
                  "SELECT n FROM p9_goods WHERE owner=? AND item='P9_Essence'",
                  ctx.owner);
    } else {
      int enabled = op == 0x4C4B ? 1 : 0;
      if (enabled == 1) {
        exec(connection, "UPDATE p9_souls SET equipped=0 WHERE owner=?", ctx.owner);
      }

      require(
          exec(
                  connection,
                  "UPDATE p9_souls SET equipped=? WHERE owner=? AND oid=? AND identified=1",
                  enabled,
                  ctx.owner,
                  id)
              == 1);
    }
    ctx.data.added.add(readSoul(ctx, connection, id));
    return 1;
  }

  private static List<Long> unidentified(Connection connection, long owner) throws SQLException {
    List<Long> ids = new ArrayList<>();
    try (var findP =
        connection.prepareStatement(
            "SELECT oid FROM p9_souls WHERE owner=? AND identified=0 ORDER BY oid LIMIT 257")) {
      findP.setLong(1, owner);
      try (var rows = findP.executeQuery()) {
        while (rows.next()) {
          ids.add(rows.getLong(1));
        }
      }
    }
    return ids;
  }

  static int identify(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws SQLException {
    List<Long> ids = request.list(0);
    if (request.i(1) == 1) {
      ids = unidentified(connection, ctx.owner);
    }
    require(!ids.isEmpty() && ids.size() <= 256);
    for (long id : ids) {
      require(
          exec(
                  connection,
                  "UPDATE p9_souls SET identified=1 WHERE owner=? AND oid=? AND identified=0",
                  ctx.owner,
                  id)
              == 1);
      ctx.data.added.add(readSoul(ctx, connection, id));
    }
    return ids.size();
  }

  static int soul(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws Exception {
    int op = request.shape().opcode();
    if (op == 0x4496) {
      return openStones(ctx, connection, request);
    }

    if (op == 0x4C4B || op == 0x9D6A || op == 0x0BA8) {
      return singleSoul(ctx, connection, request);
    }

    if (op == 0x632F) {
      return identify(ctx, connection, request);
    }

    List<Long> ids;
    if (op == 0x24FC) {
      Map<Integer, List<Long>> groups = request.map(0);
      require(groups.size() == 1);
      ctx.data.group = groups.keySet().iterator().next();
      ids = groups.get(ctx.data.group);
      require(ids.size() == 3);
    } else {
      ids = request.list(0);
    }

    require(!ids.isEmpty() && ids.size() <= 64);
    String kind = null;
    for (long oid : ids) {
      var row = readSoul(ctx, connection, oid);
      require(!row.equipped() && (op != 0x24FC || kind == null || kind.equals(row.kind())));
      kind = row.kind();
      ctx.data.deleted.add(row);
      require(
          exec(
                  connection,
                  "DELETE FROM p9_souls WHERE owner=? AND oid=? AND equipped=0",
                  ctx.owner,
                  oid)
              == 1);
    }
    if (op == 0x24FC) {
      createSoul(ctx, connection, kind, 1);
    }

    if (op == 0x3913) {
      ctx.game.credit(connection, "P9_Essence", ids.size());
    }

    return ids.size();
  }
}
