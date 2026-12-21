// 【模块职责】在全新的两角色花园证明显示、收回和删除是三种不同操作。
// 【上下游】原版家园表摘要、可控时钟和公开域操作；只访问合成隔离 SQLite 文件。
// 【不变量】看植物、收回植物和被冷却挡住都不花钱、不删植物、不改生长时间。
// 【修改指南】本测试不是原客户端、角色模型或 3D 方位实机验证。
package org.jfzr.feature;

import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.protocol.Phase9Wire;

public final class Phase18PlantDisplayProof {
  private static final long NOW = 1_700_000_000L;
  private static final String A = "Plnat_Piyoko_Yellow";
  private static final String B = "Plant_Element_Fire";
  private static final String C = "Plant_Drogon_Child";

  private Phase18PlantDisplayProof() {}

  private static void check(boolean v) {
    if (!v) {
      throw new AssertionError("plant display witness");
    }
  }

  private static void seed(Database db) throws Exception {
    Phase9Endgame.install(db);
    try (var c = db.open();
        var s = c.createStatement()) {
      s.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,gold INTEGER)");
      s.execute("INSERT INTO game_character VALUES(101,1234),(202,4567)");
      s.execute(
          "INSERT INTO p9_garden VALUES(101,0,'"
              + A
              + "',700),(101,1,'"
              + B
              + "',800),(202,0,'"
              + C
              + "',900)");
    }
  }

  private static Phase9Endgame at(
      Database db, PlantViewSession view, String root, long who, long offset) {
    return new Phase9Endgame(
        db,
        who,
        root,
        Clock.fixed(Instant.ofEpochMilli(NOW * 1000 + offset), ZoneOffset.UTC),
        null,
        view);
  }

  private static String durable(Database db) throws Exception {
    var lines = new ArrayList<String>();
    try (var c = db.open();
        var s = c.createStatement()) {
      try (var r =
          s.executeQuery(
              "SELECT p.owner,p.slot,p.kind,p.ready,g.gold FROM p9_garden p JOIN game_character g"
                  + " ON g.id=p.owner ORDER BY p.owner,p.slot")) {
        while (r.next()) {
          lines.add(
              r.getLong(1)
                  + ":"
                  + r.getInt(2)
                  + ":"
                  + r.getString(3)
                  + ":"
                  + r.getLong(4)
                  + ":"
                  + r.getLong(5));
        }
      }
    }
    return String.join("|", lines);
  }

  private static void shouldReject(Phase9Endgame g, String kind) throws Exception {
    try {
      PlantPresentation.summon(g, kind);
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("different owner or cooldown accepted");
  }

  private static void hide(Phase9Endgame game, int slot) throws Exception {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(q -> q.system().equals("Plant") && q.name().equals("UnsummonObject"))
            .findFirst()
            .orElseThrow();
    var r = new Phase9Wire.Request(shape, List.of(slot));
    check(new Phase9Expansion(game).execute(r, null, 0, 0) == slot);
  }

  private static void actions(Database db, String root) throws Exception {
    var view = new PlantViewSession(101);
    var otherView = new PlantViewSession(202);
    var game = at(db, view, root, 101, 0);
    var other = at(db, otherView, root, 202, 0);
    String before = durable(db);
    PlantPresentation.summon(game, A);
    PlantPresentation.summon(game, A);
    PlantPresentation.summon(other, C);
    check(view.displayedSlot() == 0 && otherView.displayedSlot() == 0);
    hide(game, 0);
    hide(game, 0);
    check(view.displayedSlot() == -1 && otherView.displayedSlot() == 0);
    shouldReject(at(db, view, root, 101, 4999), B);
    shouldReject(at(db, view, root, 101, 5000), C);
    game = at(db, view, root, 101, 5000);
    PlantPresentation.summon(game, B);
    check(view.displayedSlot() == 1 && before.equals(durable(db)));
    System.out.println("nondestructive\t" + before);
    game.uproot(1);
    check(view.displayedSlot() == -1 && otherView.displayedSlot() == 0 && !durable(db).contains(B));
    System.out.println("explicit-remove\t" + durable(db));
  }

  public static void main(String[] args) throws Exception {
    var target = Path.of(args[0]);
    check(!Files.exists(target));
    System.setProperty(StockGardenDisplayRules.DIGESTS, args[2] + ":" + args[3]);
    var rules = StockGardenDisplayRules.selected(args[1]);
    check(rules.ids().size() == 13 && rules.summonCooldownMs() == 5000);
    check(rules.summonDistance() == 4 && rules.hideDistance() == 10);
    check(!rules.beyondDisplayRange(10) && rules.beyondDisplayRange(10.001));
    var balance = SoloBalance.from(new Properties());
    try (var db = new Database(target.toString(), balance)) {
      seed(db);
      actions(db, args[1]);
    }
    try (var db = new Database(target.toString(), balance)) {
      check(!durable(db).contains(B) && durable(db).contains(A) && durable(db).contains(C));
      var fresh = new PlantViewSession(101);
      check(fresh.displayedSlot() == -1);
      PlantPresentation.summon(at(db, fresh, args[1], 101, 6000), A);
      check(fresh.displayedSlot() == 0);
    }
    System.out.println("catalog\t13\t5000\t4.0\t10.0\treopened\tfresh view");
  }
}
