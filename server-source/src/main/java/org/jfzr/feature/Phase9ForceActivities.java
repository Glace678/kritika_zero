// 【模块职责】力量方块的解锁、激活、变更及本地强化。
// 【上下游】由 Phase9Endgame 正常入口传递已确定的角色与事务；不修改协议或表。
// 【不变量】沿用现有写通道、价格、时钟和奖励条件；不向客户端委托判定。
// 【修改指南】同一业务在本文件内完成；新增情形先核合法来源及原有行为。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;
import org.jfzr.protocol.OpcodeHash;

final class Phase9ForceActivities {
  private Phase9ForceActivities() {}

  static void unlock(Phase9Endgame ctx, int hash) throws Exception {
    var entry = ctx.forces().resolve(hash);
    ctx.write(
        connection -> {
          int step = entry.stage();
          Phase9Endgame.require(
              Phase9Endgame.one(connection, "SELECT level FROM game_character WHERE id=?", ctx.who)
                  >= step * 5);
          if (step > 1) {
            Phase9Endgame.require(
                one(
                        connection,
                        "SELECT count(*) FROM p9_force WHERE owner=? AND k=?",
                        ctx.who,
                        OpcodeHash.hash("Force0" + (step - 1)))
                    == 1);
          }

          int inserted =
              exec(
                  connection,
                  "INSERT OR IGNORE INTO p9_force(owner,k) VALUES(?,?)",
                  ctx.who,
                  entry.key());
          if (inserted == 1 && entry.cost() > 0) {
            ctx.gold(connection, -entry.cost());
          }

          return inserted;
        });
  }

  static void activate(Phase9Endgame ctx, int hash, int cube) throws Exception {
    Phase9Endgame.require(cube >= 0 && cube < 5);
    int key = ctx.forces().resolve(hash).key();
    ctx.write(
        connection -> {
          exec(connection, "UPDATE p9_force SET cube=-1 WHERE owner=? AND cube=?", ctx.who, cube);
          Phase9Endgame.require(
              exec(
                      connection,
                      "UPDATE p9_force SET cube=? WHERE owner=? AND k=?",
                      cube,
                      ctx.who,
                      key)
                  == 1);
          return true;
        });
  }

  static void change(Phase9Endgame ctx, int hash, int opt) throws Exception {
    change(ctx, hash, opt, new Phase9ResponseData());
  }

  static void change(Phase9Endgame ctx, int hash, int opt, Phase9ResponseData out)
      throws Exception {
    var catalog = ctx.forces();
    var entry = catalog.resolve(hash);
    var option = catalog.resolve(entry, opt);
    ctx.write(
        connection -> {
          Phase9Endgame.require(
              exec(
                      connection,
                      "UPDATE p9_force SET opt=? WHERE owner=? AND k=? AND cube>=0",
                      OpcodeHash.hash(option.id()),
                      ctx.who,
                      entry.key())
                  == 1);
          catalog.roll(connection, ctx.who, entry, option, out);
          return true;
        });
  }

  static void save(Phase9Endgame ctx, int hash) throws Exception {
    int key = ctx.forces().resolve(hash).key();
    ctx.write(
        connection -> {
          Phase9Endgame.require(
              exec(
                      connection,
                      "UPDATE p9_force SET saved=opt WHERE owner=? AND k=? AND cube>=0 AND opt<>0",
                      ctx.who,
                      key)
                  == 1);
          exec(
              connection,
              "UPDATE p9_force_stats SET applied=pending WHERE owner=? AND k=?",
              ctx.who,
              key);
          return true;
        });
  }

  static int enhance(Phase9Endgame ctx, int type) throws Exception {
    Phase9Endgame.require(type >= 0 && type < 4);
    return ctx.write(
        connection -> {
          Phase9Endgame.require(
              Phase9Endgame.one(
                      connection,
                      "SELECT count(*) FROM p9_force WHERE owner=? AND cube>=0",
                      ctx.who)
                  > 0);
          exec(connection, "INSERT OR IGNORE INTO p9_tolerance VALUES(?,?,0)", ctx.who, type);
          int lvl =
              (int)
                  one(
                      connection,
                      "SELECT lvl FROM p9_tolerance WHERE owner=? AND k=?",
                      ctx.who,
                      type);
          Phase9Endgame.require(lvl < 15);
          ctx.consume(connection, "P9_Essence", 1 + lvl / 5);
          exec(
              connection, "UPDATE p9_tolerance SET lvl=lvl+1 WHERE owner=? AND k=?", ctx.who, type);
          return lvl + 1;
        });
  }
}
