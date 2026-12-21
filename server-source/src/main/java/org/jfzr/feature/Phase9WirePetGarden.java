// 【模块职责】既有宠物远征和种植业务请求的状态与响应。
// 【上下游】由 Phase9Expansion 正常入口传递已确定的角色与事务；不修改协议或表。
// 【不变量】沿用现有写通道、价格、时钟和奖励条件；不向客户端委托判定。
// 【修改指南】同一业务在本文件内完成；新增情形先核合法来源及原有行为。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;
import org.jfzr.protocol.*;

final class Phase9WirePetGarden {
  private Phase9WirePetGarden() {}

  static Phase9ResponseData.Pet pet(
      Phase9Expansion ctx, Connection connection, int slot, int tier, long ready, boolean repeat)
      throws Exception {
    String id =
        Phase9Expansion.text(
            connection,
            "SELECT collection_id FROM p4_account_collection WHERE category='PET' AND"
                + " account_id=(SELECT account_id FROM game_character WHERE id=?) ORDER BY"
                + " collection_id LIMIT 1 OFFSET ?",
            ctx.owner,
            slot);
    long serial =
        one(
            connection,
            "SELECT coalesce(max(item_serial),0) FROM character_inventory"
                + " WHERE character_id=? AND item_id=? AND tab=11",
            ctx.owner,
            id);
    return new Phase9ResponseData.Pet(serial, id, tier, ready, repeat);
  }

  static int explore(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws Exception {
    int tier = request.i(0), slot = request.i(1);
    boolean repeat = request.i(2) == 1;
    require(tier >= 1 && tier <= 5 && slot >= 0 && slot < 3);
    require(one(connection, "SELECT level FROM game_character WHERE id=?", ctx.owner) >= tier * 5);
    long ready = Math.addExact(ctx.now, ctx.game.expeditionSeconds(tier));
    ctx.data.pet = pet(ctx, connection, slot, tier, ready, repeat);
    require(
        exec(
                connection,
                "INSERT OR IGNORE INTO p9_explore VALUES(?,?,?,?)",
                ctx.owner,
                slot,
                tier,
                ready)
            == 1);
    exec(connection, "DELETE FROM p9_pet_repeat WHERE owner=? AND slot=?", ctx.owner, slot);
    if (repeat) {
      exec(connection, "INSERT INTO p9_pet_repeat VALUES(?,?)", ctx.owner, slot);
    }

    return slot;
  }

  static int garden(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws Exception {
    switch (request.shape().opcode()) {
      case 0xB4D4 -> {
        int n = ctx.materials(connection, request.list(0), "*Plant*Food*");
        require(
            exec(
                    connection,
                    "UPDATE p9_garden SET ready=max(?,ready-?) WHERE owner=? AND slot=? AND"
                        + " ready>?",
                    ctx.now,
                    n * 15,
                    ctx.owner,
                    request.i(1),
                    ctx.now)
                == 1);
        return n;
      }
      case 0xF077 -> {
        require(request.i(1) >= 0 && request.i(2) >= 0);
        require(
            exec(
                    connection,
                    "UPDATE p9_garden SET ready=? WHERE owner=? AND slot=? AND ready<?",
                    ctx.now + 60,
                    ctx.owner,
                    request.i(0),
                    ctx.now - 86400)
                == 1);
        ctx.game.gold(connection, -5);
        return 1;
      }
      case 0xFCA0 -> {
        require(request.i(0) >= 1 && request.i(0) <= 100);
        require(
            one(
                    connection,
                    "SELECT coalesce(sum(v),0) FROM p9_traits WHERE owner=? AND k='harvests'",
                    ctx.owner)
                >= request.i(0) * 5L);
        claim(ctx, connection, "garden:" + request.i(0));
        return 1;
      }
      default -> throw new IllegalArgumentException();
    }
  }

  static void claim(Phase9Expansion ctx, Connection connection, String key) throws Exception {
    require(
        exec(connection, "INSERT OR IGNORE INTO p9_traits VALUES(?,?,1)", ctx.owner, "claim:" + key)
            == 1);
    ctx.game.credit(connection, "P9_Essence", 1);
  }

  static int claimExplorationMap(
      Phase9Expansion ctx, Connection connection, Phase9Wire.Request request) throws Exception {
    Map<Integer, Integer> pets = request.map(1);
    require(!pets.isEmpty() && pets.size() <= 3);
    int result = 0;
    for (int slot : pets.keySet()) {
      int tier =
          (int)
              one(
                  connection,
                  "SELECT tier FROM p9_explore WHERE owner=? AND slot=? AND ready<=?",
                  ctx.owner,
                  slot,
                  ctx.now);
      require(
          exec(connection, "DELETE FROM p9_explore WHERE owner=? AND slot=?", ctx.owner, slot)
              == 1);
      boolean repeat =
          one(
                  connection,
                  "SELECT count(*) FROM p9_pet_repeat WHERE owner=? AND slot=?",
                  ctx.owner,
                  slot)
              > 0;
      if (repeat) {
        long next = Math.addExact(ctx.now, ctx.game.expeditionSeconds(tier));
        ctx.data.pet = pet(ctx, connection, slot, tier, next, true);
        require(
            exec(connection, "INSERT INTO p9_explore VALUES(?,?,?,?)", ctx.owner, slot, tier, next)
                == 1);
      }
      result += tier;
    }
    ctx.game.credit(connection, "P9_Essence", result);
    ctx.game.gold(connection, 25L * result);
    return result;
  }

  static int claimPetStorage(Phase9Expansion ctx, Connection connection, Phase9Wire.Request request)
      throws Exception {
    String item =
        Phase9Expansion.text(
            connection,
            "SELECT kind FROM p9_pet_storage WHERE oid=? AND owner=?",
            request.oid(0),
            ctx.owner);
    int n =
        (int)
            one(
                connection,
                "SELECT n FROM p9_pet_storage WHERE oid=? AND owner=?",
                request.oid(0),
                ctx.owner);
    require(
        exec(
                connection,
                "DELETE FROM p9_pet_storage WHERE oid=? AND owner=?",
                request.oid(0),
                ctx.owner)
            == 1);
    if (request.i(1) == 1) {
      ctx.game.credit(connection, item, n);
    }

    return n;
  }
}
