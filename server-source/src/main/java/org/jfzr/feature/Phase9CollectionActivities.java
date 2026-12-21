// 【模块职责】角色收藏书签、收集资格及已有原表奖励。
// 【上下游】由 Phase9Endgame 正常入口传递已确定的角色与事务；不修改协议或表。
// 【不变量】沿用现有写通道、价格、时钟和奖励条件；不向客户端委托判定。
// 【修改指南】同一业务在本文件内完成；新增情形先核合法来源及原有行为。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;

final class Phase9CollectionActivities {
  private Phase9CollectionActivities() {}

  static CollectionPassiveService.Entry entry(Phase9Endgame ctx, String id) {
    var matches =
        CollectionPassiveService.catalog(ctx.root).values().stream()
            .filter(inputEntry -> inputEntry.id().equals(id))
            .toList();
    Phase9Endgame.require(matches.size() == 1);
    return matches.getFirst();
  }

  static void bookmark(Phase9Endgame ctx, String id, boolean on) throws Exception {
    entry(ctx, id);
    ctx.write(
        connection -> {
          long account =
              Phase9Endgame.one(
                  connection, "SELECT account_id FROM game_character WHERE id=?", ctx.who);
          return exec(
              connection,
              on
                  ? "INSERT OR IGNORE INTO p9_book VALUES(?,?)"
                  : "DELETE FROM p9_book WHERE account=? AND k=?",
              account,
              id);
        });
  }

  /** The existing P4 status pipeline reads this same table. Do not award on a bookmark alone. */
  static boolean collect(Phase9Endgame ctx, String id) throws Exception {
    var currentEntry = entry(ctx, id);
    Phase9Endgame.require(!currentEntry.targetItems().isEmpty());
    return ctx.write(
        connection -> {
          long account =
              Phase9Endgame.one(
                  connection, "SELECT account_id FROM game_character WHERE id=?", ctx.who);
          for (String item : currentEntry.targetItems()) {
            Phase9Endgame.require(
                one(
                        connection,
                        "SELECT count(*) FROM character_inventory WHERE character_id=? AND"
                            + " item_id=? AND stack_count>0",
                        ctx.who,
                        item)
                    > 0);
          }
          return exec(
                  connection,
                  "INSERT OR IGNORE INTO p4_account_collection(account_id,category,collection_id)"
                      + " VALUES(?,?,?)",
                  account,
                  currentEntry.category().name(),
                  id)
              > 0;
        });
  }
}
