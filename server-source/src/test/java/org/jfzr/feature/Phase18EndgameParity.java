// 【模块职责】在全新临时 SQLite 文件中比较拆分前后的真实终局业务与库存结果。
// 【上下游】固定合法植物 ID、两个虚构角色和普通公开域方法；仅输出可对照的统计行。
// 【不变量】不登录、不开网络、不发原版奖励；不触碰外部用户或既有存档。
// 【修改指南】参照组与新实现使用相同测试类及原材料；假设必须能由 SQL 或返回值直接复核。
package org.jfzr.feature;

import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.Phase9Wire;

public final class Phase18EndgameParity {
  private static final long T = 1_700_000_000L;
  private static final String PLANT = "Plnat_Piyoko_Yellow";

  private Phase18EndgameParity() {}

  private static void require(boolean b) {
    if (!b) {
      throw new AssertionError("endgame domain witness differs");
    }
  }

  private static void schema(Database db) throws Exception {
    Phase9Endgame.install(db);
    try (var c = db.open();
        var s = c.createStatement()) {
      for (var sql :
          List.of(
              "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,level"
                  + " INTEGER,gold INTEGER)",
              "INSERT INTO game_character VALUES(101,10,70,1000),(202,20,70,1200)",
              "CREATE TABLE ItemInfo(Id TEXT)",
              "INSERT INTO ItemInfo VALUES('Material_P18_Domain')",
              "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,item_id"
                  + " TEXT,tab INTEGER,slot_index INTEGER,equipped INTEGER,stack_count INTEGER)",
              "INSERT INTO character_inventory"
                  + " VALUES(1,101,'CN_ACBindCash_Plant_Food_01',1,7,0,3), "
                  + "(2,202,'CN_ACBindCash_Plant_Food_01',1,7,0,4)",
              "INSERT INTO p9_souls(oid,owner,kind,identified,equipped,lvl)"
                  + " VALUES(1,101,'sample-a',0,0,1),(2,202,'sample-b',0,0,2)",
              "INSERT INTO p9_selection"
                  + " VALUES(101,1,'appearance-a',1,0),(202,2,'appearance-b',1,0)")) {
        s.execute(sql);
      }
    }
  }

  private static long get(Database db, String sql) throws Exception {
    try (var c = db.open()) {
      return Phase9Endgame.one(c, sql);
    }
  }

  private static Phase9Wire.Request request(int op, Object... args) {
    var shape =
        Phase9Wire.shapes().stream().filter(s -> s.opcode() == op).findFirst().orElseThrow();
    return new Phase9Wire.Request(shape, List.of(args));
  }

  private static int apply(Phase9Endgame game, int op, Object... args) throws Exception {
    return new Phase9Expansion(game).execute(request(op, args), null, 0, 0);
  }

  private static Phase9Endgame game(Database db, long id, long t, String root) {
    return new Phase9Endgame(db, id, root, Clock.fixed(Instant.ofEpochSecond(t), ZoneOffset.UTC));
  }

  private static void plant(Database db, String root) throws Exception {
    var first = game(db, 101, T, root);
    var other = game(db, 202, T, root);
    first.sow(PLANT);
    other.sow(PLANT);
    int twice = apply(first, 0xB4D4, List.of(new Phase9Wire.Trace(1, 7, 2)), 0);
    require(twice == 2 && get(db, "SELECT stack_count FROM character_inventory WHERE id=1") == 1);
    int once = apply(first, 0xB4D4, List.of(new Phase9Wire.Trace(1, 7, 1)), 0);
    require(once == 1 && get(db, "SELECT count(*) FROM character_inventory WHERE id=1") == 0);
    long a = get(db, "SELECT ready FROM p9_garden WHERE owner=101") - T;
    long b = get(db, "SELECT ready FROM p9_garden WHERE owner=202") - T;
    require(a == 255 && b == 300);
    game(db, 101, T + 255, root).harvest(0);
    require(first.count("P9_Essence") == 2 && other.count("P9_Essence") == 0);
    require(get(db, "SELECT gold FROM game_character WHERE id=101") == 1015);
    require(get(db, "SELECT stack_count FROM character_inventory WHERE id=2") == 4);
    System.out.println(
        "garden\t"
            + twice
            + "\t"
            + once
            + "\t"
            + a
            + "\t"
            + b
            + "\t"
            + first.count("P9_Essence")
            + "\t4");
  }

  private static void market(Database db, Phase9Endgame first) throws Exception {
    var offers = first.market();
    require(offers.size() == 1 && offers.equals(first.market()));
    var item = offers.getFirst();
    require(item.item().equals("Material_P18_Domain") && item.remaining() == 12);
    first.buy(item.id(), 1, new UUID(0, 11));
    long gold = get(db, "SELECT gold FROM game_character WHERE id=101");
    require(item.price() > 0 && gold == 1015 - item.price());
    require(
        get(
                db,
                "SELECT coalesce(sum(stack_count),0) FROM character_inventory"
                    + " WHERE character_id=101 AND item_id='Material_P18_Domain'")
            == 1
            && first.count(item.item()) == 0
            && first.market().getFirst().remaining() == 11);
    require(get(db, "SELECT count(*) FROM p9_orders") == 1);
    System.out.println("market\t" + item.price() + "\t" + gold + "\t11\t1");
  }

  private static void town(Database db, Phase9Endgame first) throws Exception {
    int ticket = apply(first, 0xC50F, "plant sample", "isolated test record", 1);
    int souls = apply(first, 0x632F, List.of(), 1);
    int expire = apply(first, 0x70F6);
    require(ticket == 1 && souls == 1 && expire == 1);
    require(get(db, "SELECT count(*) FROM p9_tickets WHERE owner=101") == 1);
    require(get(db, "SELECT identified FROM p9_souls WHERE owner=101") == 1);
    require(get(db, "SELECT identified FROM p9_souls WHERE owner=202") == 0);
    require(get(db, "SELECT count(*) FROM p9_selection WHERE owner=202") == 1);
    System.out.println("town\t" + ticket + "\t" + souls + "\t" + expire + "\tother unchanged");
  }

  public static void main(String[] args) throws Exception {
    var target = Path.of(args[0]);
    require(!Files.exists(target) && Files.isDirectory(target.toAbsolutePath().getParent()));
    var balance = SoloBalance.from(new Properties());
    try (var db = new Database(target.toString(), balance)) {
      schema(db);
      plant(db, args[1]);
      var first = game(db, 101, T + 255, args[1]);
      market(db, first);
      town(db, first);
    }
    try (var db = new Database(target.toString(), balance)) {
      require(get(db, "SELECT COUNT(*) FROM p9_garden WHERE owner=202") == 1);
      require(get(db, "SELECT gold FROM game_character WHERE id=202") == 1180);
      System.out.println("reopen\tother gold 1180\tremaining garden 1");
    }
  }
}
