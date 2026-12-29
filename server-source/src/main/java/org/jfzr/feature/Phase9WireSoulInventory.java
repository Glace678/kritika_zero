// 【模块职责】魂石识别、创建与装备状态的写入及响应。
// 【上下游】由 Phase9Expansion 正常入口传递已确定的角色与事务；不修改协议或表。
// 【不变量】沿用现有写通道、价格、时钟和奖励条件；不向客户端委托判定。
// 【修改指南】同一业务在本文件内完成；新增情形先核合法来源及原有行为。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.protocol.*;

public final class Phase9WireSoulInventory {
  public static final int MAX_SOUL_CAPACITY = SoulInventorySlotSupport.MAX_SOUL_CAPACITY;

  private Phase9WireSoulInventory() {}

  public static long storeSoulAtSlot(
      Database db, long owner, String kind, int level, boolean identified, int targetSlot)
      throws SQLException {
    return SoulInventorySlotSupport.storeSoulAtSlot(db, owner, kind, level, identified, targetSlot);
  }

  public static void moveOrSwapSlot(Database db, long owner, int fromSlot, int toSlot)
      throws SQLException {
    SoulInventorySlotSupport.moveOrSwapSlot(db, owner, fromSlot, toSlot);
  }

  public static void equipSoul(Database db, long owner, long oid) throws SQLException {
    SoulInventorySlotSupport.setEquipped(db, owner, oid, true);
  }

  public static void unequipSoul(Database db, long owner, long oid) throws SQLException {
    SoulInventorySlotSupport.setEquipped(db, owner, oid, false);
  }

  public static int disassembleSouls(Database db, long owner, List<Long> oids)
      throws SQLException {
    return SoulInventorySlotSupport.disassembleSouls(db, owner, oids);
  }

  public static Map<Integer, Long> listSlots(Database db, long owner) throws SQLException {
    return SoulInventorySlotSupport.listSlots(db, owner);
  }

  static Phase9ResponseData.Soul readSoul(Phase9Expansion ctx, Connection connection, long id)
      throws SQLException {
    require(id > 0);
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
    createSoul(ctx, connection, kind, level, false);
  }

  static void createSoul(
      Phase9Expansion ctx, Connection connection, String kind, int level, boolean identified)
      throws SQLException {
    require(kind != null && !kind.isBlank());
    require(level >= 0 && level <= SoulInventorySlotSupport.MAX_SOUL_LEVEL);
    require(one(connection, "SELECT count(*) FROM SoulInfo WHERE Id=?", kind) > 0);
    SoulInventorySlotSupport.syncMissingSlotsInTxn(connection, ctx.owner);
    require(
        one(connection, "SELECT count(*) FROM p9_souls WHERE owner=?", ctx.owner)
            < MAX_SOUL_CAPACITY);
    exec(
        connection,
        "INSERT INTO p9_souls(owner,kind,identified,lvl) VALUES(?,?,?,?)",
        ctx.owner,
        kind,
        identified ? 1 : 0,
        level);
    long oid = one(connection, "SELECT last_insert_rowid()");
    SoulInventorySlotSupport.assignFirstFreeSlotIfTracked(connection, ctx.owner, oid);
    ctx.data.added.add(readSoul(ctx, connection, oid));
  }

  static int openStones(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws Exception {
    int n = request.i(1);
    require(n >= 1 && n <= 20);
    require(
        one(connection, "SELECT count(*) FROM p9_souls WHERE owner=?", ctx.owner) + n
            <= MAX_SOUL_CAPACITY);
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
    require(id > 0);
    if (op == 0x0BA8) {
      ctx.game.consume(connection, "P9_Essence", 1);
      require(
          exec(
                  connection,
                  "UPDATE p9_souls SET lvl=lvl+1 WHERE owner=? AND oid=?"
                      + " AND identified=1 AND lvl<?",
                  ctx.owner,
                  id,
                  SoulInventorySlotSupport.MAX_SOUL_LEVEL)
              == 1);
      ctx.data.points =
          (int)
              one(
                  connection,
                  "SELECT n FROM p9_goods WHERE owner=? AND item='P9_Essence'",
                  ctx.owner);
    } else if (op == 0x4C4B) {
      require(
          one(
                  connection,
                  "SELECT count(*) FROM p9_souls WHERE owner=? AND oid=?"
                      + " AND identified=1 AND equipped=0",
                  ctx.owner,
                  id)
              == 1);
      exec(connection, "UPDATE p9_souls SET equipped=0 WHERE owner=?", ctx.owner);
      require(
          exec(
                  connection,
                  "UPDATE p9_souls SET equipped=1 WHERE owner=? AND oid=? AND identified=1",
                  ctx.owner,
                  id)
              == 1);
    } else {
      require(op == 0x9D6A);
      require(
          exec(
                  connection,
                  "UPDATE p9_souls SET equipped=0 WHERE owner=? AND oid=?"
                      + " AND identified=1 AND equipped=1",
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
    require(ids != null && !ids.isEmpty() && ids.size() <= MAX_SOUL_CAPACITY);
    Set<Long> seen = new HashSet<>();
    for (Long id : ids) {
      require(id != null && id > 0 && seen.add(id));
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

    require(op == 0x24FC || op == 0x3913);
    List<Long> ids = resolveBatchIds(ctx, request, op);
    BatchDeleteSummary summary = deleteBatchSouls(ctx, connection, ids, op);
    if (op == 0x24FC) {
      int outputLevel =
          Math.min(SoulInventorySlotSupport.MAX_SOUL_LEVEL, Math.max(1, summary.maxLevel()));
      createSoul(ctx, connection, summary.kind(), outputLevel, summary.allIdentified());
    } else {
      ctx.game.credit(connection, "P9_Essence", ids.size());
    }
    return ids.size();
  }

  private record BatchDeleteSummary(String kind, int maxLevel, boolean allIdentified) {}

  private static List<Long> resolveBatchIds(
      Phase9Expansion ctx, Phase9Wire.Request request, int op) {
    List<Long> ids;
    if (op == 0x24FC) {
      Map<Integer, List<Long>> groups = request.map(0);
      require(groups != null && groups.size() == 1);
      ctx.data.group = groups.keySet().iterator().next();
      ids = groups.get(ctx.data.group);
      require(ids != null && ids.size() == 3);
    } else {
      ids = request.list(0);
    }
    require(ids != null && !ids.isEmpty() && ids.size() <= SoulInventorySlotSupport.MAX_BATCH_SIZE);
    return ids;
  }

  private static BatchDeleteSummary deleteBatchSouls(
      Phase9Expansion ctx, Connection connection, List<Long> ids, int op) throws SQLException {
    SoulInventorySlotSupport.syncMissingSlotsInTxn(connection, ctx.owner);
    String kind = null;
    int maxLevel = 0;
    boolean allIdentified = true;
    Set<Long> seen = new HashSet<>();
    for (Long oid : ids) {
      require(oid != null && oid > 0 && seen.add(oid));
      var row = readSoul(ctx, connection, oid);
      require(!row.equipped() && (op != 0x24FC || kind == null || kind.equals(row.kind())));
      kind = row.kind();
      maxLevel = Math.max(maxLevel, row.level());
      allIdentified = allIdentified && row.identified();
      ctx.data.deleted.add(row);
      require(
          exec(
                  connection,
                  "DELETE FROM p9_souls WHERE owner=? AND oid=? AND equipped=0",
                  ctx.owner,
                  oid)
              == 1);
      SoulInventorySlotSupport.deleteSlotIfTracked(connection, ctx.owner, oid);
    }
    return new BatchDeleteSummary(kind, maxLevel, allIdentified);
  }
}
