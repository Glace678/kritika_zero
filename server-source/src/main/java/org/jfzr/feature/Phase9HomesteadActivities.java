// 【模块职责】钓鱼、种植及宠物远征中的服务器时钟与种植槽。
// 【上下游】由 Phase9Endgame 正常入口传递已确定的角色与事务；不修改协议或表。
// 【不变量】沿用现有写通道、价格、时钟和奖励条件；不向客户端委托判定。
// 【修改指南】同一业务在本文件内完成；新增情形先核合法来源及原有行为。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;
import org.jfzr.physics.ServerPhysicsWorld;

final class Phase9HomesteadActivities {
  private Phase9HomesteadActivities() {}

  static void prepare(Phase9Endgame ctx, ServerPhysicsWorld world, int actor, long nanos)
      throws Exception {
    Phase9Endgame.require(world != null && world.canFish(actor, nanos));
    ctx.write(
        connection ->
            exec(
                connection,
                "INSERT INTO p9_fishing VALUES(?,?,?) ON CONFLICT(owner) DO UPDATE SET"
                    + " at=excluded.at,actor=excluded.actor",
                ctx.who,
                ctx.now(),
                actor));
  }

  static void cancel(Phase9Endgame ctx) throws Exception {
    ctx.write(
        connection ->
            Phase9Endgame.exec(connection, "DELETE FROM p9_fishing WHERE owner=?", ctx.who));
  }

  static int catchFish(Phase9Endgame ctx, ServerPhysicsWorld world, int actor, long nanos)
      throws Exception {
    Phase9Endgame.require(world != null && world.canFish(actor, nanos));
    return ctx.write(
        connection -> {
          long at =
              one(
                  connection,
                  "SELECT at FROM p9_fishing WHERE owner=? AND actor=?",
                  ctx.who,
                  actor);
          Phase9Endgame.require(ctx.now() - at >= 3 && ctx.now() - at <= 20);
          Phase9Endgame.require(
              exec(connection, "DELETE FROM p9_fishing WHERE owner=? AND at=?", ctx.who, at) == 1);
          ctx.credit(connection, "P9_Essence", 1);
          int amount = 5 + (int) Math.floorMod(at + ctx.who, 7L);
          ctx.gold(connection, amount);
          return amount;
        });
  }

  static void sow(Phase9Endgame ctx, String id) throws Exception {
    Phase9Endgame.require(Phase9Plants.ids(ctx.root).contains(id));
    ctx.write(
        connection -> {
          Phase9Endgame.require(
              exec(
                      connection,
                      "INSERT OR IGNORE INTO p9_garden VALUES(?,0,?,?)",
                      ctx.who,
                      id,
                      ctx.now() + 300)
                  == 1);
          ctx.gold(connection, -20);
          return true;
        });
  }

  static void harvest(Phase9Endgame ctx, int slot) throws Exception {
    ctx.write(
        connection -> {
          Phase9Endgame.require(
              exec(
                      connection,
                      "DELETE FROM p9_garden WHERE owner=? AND slot=? AND ready<=?",
                      ctx.who,
                      slot,
                      ctx.now())
                  == 1);
          ctx.credit(connection, "P9_Essence", 2);
          Phase9Endgame.exec(
              connection,
              "INSERT INTO p9_traits VALUES(?,'harvests',1) ON CONFLICT(owner,k) DO UPDATE SET"
                  + " v=v+1",
              ctx.who);
          ctx.gold(connection, 35);
          return true;
        });
  }

  static void uproot(Phase9Endgame ctx, int slot) throws Exception {
    ctx.write(
        connection -> {
          Phase9Endgame.require(
              exec(connection, "DELETE FROM p9_garden WHERE owner=? AND slot=?", ctx.who, slot)
                  == 1);
          return true;
        });
  }

  static void explore(Phase9Endgame ctx, int tier, int slot) throws Exception {
    Phase9Endgame.require(tier >= 1 && tier <= 5 && slot >= 0 && slot < 3);
    long duration = ctx.expeditionSeconds(tier);
    ctx.write(
        connection -> {
          Phase9Endgame.require(
              Phase9Endgame.one(connection, "SELECT level FROM game_character WHERE id=?", ctx.who)
                  >= tier * 5);
          long acct =
              Phase9Endgame.one(
                  connection, "SELECT account_id FROM game_character WHERE id=?", ctx.who);
          Phase9Endgame.require(
              Phase9Endgame.one(
                      connection,
                      "SELECT count(*) FROM p4_account_collection WHERE account_id=? AND"
                          + " category='PET'",
                      acct)
                  > slot);
          Phase9Endgame.require(
              exec(
                      connection,
                      "INSERT OR IGNORE INTO p9_explore VALUES(?,?,?,?)",
                      ctx.who,
                      slot,
                      tier,
                      Math.addExact(ctx.now(), duration))
                  == 1);
          return true;
        });
  }

  static int returnPet(Phase9Endgame ctx, int slot) throws Exception {
    return ctx.write(
        connection -> {
          int tier =
              (int)
                  one(
                      connection,
                      "SELECT tier FROM p9_explore WHERE owner=? AND slot=? AND ready<=?",
                      ctx.who,
                      slot,
                      ctx.now());
          Phase9Endgame.require(
              exec(connection, "DELETE FROM p9_explore WHERE owner=? AND slot=?", ctx.who, slot)
                  == 1);
          ctx.credit(connection, "P9_Essence", tier);
          ctx.gold(connection, 25L * tier);
          return tier;
        });
  }
}
