// 【模块职责】外观、纹章收藏与已验证材料的扣取。
// 【上下游】由 Phase9Expansion 正常入口传递已确定的角色与事务；不修改协议或表。
// 【不变量】沿用现有写通道、价格、时钟和奖励条件；不向客户端委托判定。
// 【修改指南】同一业务在本文件内完成；新增情形先核合法来源及原有行为。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.protocol.*;

public final class Phase9WireEquipmentCollections {
  private Phase9WireEquipmentCollections() {}

  public static void registerEntry(
      Database db,
      String resourceRoot,
      long characterId,
      CollectionPassiveService.Category category,
      String collectionId)
      throws SQLException {
    EquipmentCollectionSupport.registerEntry(db, resourceRoot, characterId, category, collectionId);
  }

  public static List<String> registerEntryAndClaimMilestones(
      Database db,
      String resourceRoot,
      long characterId,
      CollectionPassiveService.Category category,
      String collectionId,
      List<EquipmentCollectionSupport.MilestoneRule> milestones,
      long nowSec)
      throws SQLException {
    return EquipmentCollectionSupport.registerEntryAndClaimMilestones(
        db, resourceRoot, characterId, category, collectionId, milestones, nowSec);
  }

  public static void claimMilestone(
      Database db,
      String resourceRoot,
      long characterId,
      CollectionPassiveService.Category category,
      EquipmentCollectionSupport.MilestoneRule rule,
      long nowSec)
      throws SQLException {
    EquipmentCollectionSupport.claimMilestone(
        db, resourceRoot, characterId, category, rule, nowSec);
  }

  public static EquipmentCollectionSupport.CategoryProgress categoryProgress(
      Database db, String resourceRoot, long accountId, CollectionPassiveService.Category category)
      throws SQLException {
    return EquipmentCollectionSupport.categoryProgress(db, resourceRoot, accountId, category);
  }

  static int appearance(
      Phase9Expansion ctx, Connection connection, Phase9Wire.Request request, long acct)
      throws Exception {
    switch (request.shape().opcode()) {
      case 0xE292 -> {
        int active = request.i(0);
        require(active == 0 || active == 1);
        require(
            exec(
                    connection,
                    "UPDATE p9_selection SET active=? WHERE owner=? AND expires>?",
                    active,
                    ctx.owner,
                    ctx.now)
                == 1);
        return active;
      }
      case 0x70F6 -> {
        return exec(
            connection,
            "DELETE FROM p9_selection WHERE owner=? AND expires<=?",
            ctx.owner,
            ctx.now);
      }
      case 0xE9F1 -> {
        String appearanceId = request.text(0);
        int slot = request.i(1);
        require(slot >= 0 && slot < 64);
        require(appearanceId != null && !appearanceId.isBlank());
        require(
            one(
                    connection,
                    "SELECT count(*) FROM p4_account_collection WHERE account_id=?"
                        + " AND collection_id=? AND category='TRANSFORM'",
                    acct,
                    appearanceId)
                > 0);
        return exec(
            connection,
            "INSERT OR REPLACE INTO p9_selection VALUES(?,?,?,0,?)",
            ctx.owner,
            slot,
            appearanceId,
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
      HomesteadInventoryBridge.grantSingleSourceItem(
          connection,
          ctx.game,
          ctx.owner,
          ctx.data.crest,
          1,
          "CONSUME_TAB",
          "HIGH",
          "crest_make:" + ctx.owner + ":" + ctx.now + ":" + ctx.data.crest,
          "纹章合成结果",
          "背包空间不足，合成的纹章已通过系统邮件发送。");
      return 1;
    }
    if (op == 0x5B01) {
      if (CrestRegistration.authoritative(connection)) {
        ctx.data.crest = CrestRegistration.register(connection, ctx.game, request.i(0));
      } else {
        item = ctx.take(connection, request.i(0), 1, 1, "*Crest*");
        ctx.data.crest = ctx.fromItem(connection, item, "CrestId");
        require(
            one(
                    connection,
                    "SELECT coalesce(sum(v),0) FROM p9_traits WHERE owner=? AND k=?",
                    ctx.owner,
                    "crest:" + ctx.data.crest)
                == 0);
        syncFallbackCrestToAccountCollection(ctx, connection, ctx.data.crest);
      }
      ctx.add(connection, "crest:" + ctx.data.crest, 1);
      return 1;
    }
    item = request.text(op == 0x2267 ? 1 : 0);
    require(item != null && !item.isBlank());
    require(hasCrestOwnership(connection, ctx.owner, item));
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

  private static boolean hasCrestOwnership(Connection connection, long owner, String crest)
      throws SQLException {
    if (one(
            connection,
            "SELECT coalesce(max(v),0) FROM p9_traits WHERE owner=? AND k=?",
            owner,
            "crest:" + crest)
        > 0) {
      return true;
    }
    if (one(
            connection,
            "SELECT count(*) FROM sqlite_master WHERE type='table'"
                + " AND name IN ('game_character','p4_account_collection')")
        < 2) {
      return false;
    }
    long accountId =
        one(
            connection,
            "SELECT coalesce(max(account_id),0) FROM game_character WHERE id=?",
            owner);
    if (accountId <= 0) {
      return false;
    }
    return one(
            connection,
            "SELECT count(*) FROM p4_account_collection WHERE account_id=?"
                + " AND category='CREST' AND collection_id=?",
            accountId,
            crest)
        > 0;
  }

  private static void syncFallbackCrestToAccountCollection(
      Phase9Expansion ctx, Connection connection, String crest) throws SQLException {
    if (one(
            connection,
            "SELECT count(*) FROM sqlite_master WHERE type='table'"
                + " AND name IN ('game_character','p4_account_collection')")
        < 2) {
      return;
    }
    long accountId = one(connection, "SELECT account_id FROM game_character WHERE id=?", ctx.owner);
    if (accountId <= 0) {
      return;
    }
    String insertSql =
        "INSERT OR IGNORE INTO p4_account_collection(account_id,category,collection_id)"
            + " VALUES(?,'CREST',?)";
    exec(connection, insertSql, accountId, crest);
    for (CollectionPassiveService.Entry group : ctx.game.crestGroups(crest)) {
      if (isCrestGroupComplete(connection, accountId, group)) {
        exec(connection, insertSql, accountId, group.id());
      }
    }
  }

  private static boolean isCrestGroupComplete(
      Connection connection, long accountId, CollectionPassiveService.Entry group)
      throws SQLException {
    if (group.registrations().isEmpty()) {
      return false;
    }
    for (String member : group.registrations()) {
      long present =
          one(
              connection,
              "SELECT count(*) FROM p4_account_collection WHERE account_id=?"
                  + " AND category='CREST' AND collection_id=?",
              accountId,
              member);
      if (present != 1) {
        return false;
      }
    }
    return true;
  }
}
