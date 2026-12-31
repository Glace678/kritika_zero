// 【模块职责】以新建且不含玩家内容的 SQLite 库验证已接入的原版远征时钟与历史兼容。
// 【上下游】测试目录、核真的原表与两条摘要；输出旧/新截止时间及零货币变更。
// 【不变量】不登录、不接网络，不伪造稀有宠物魅力，不提前领取或发放原版/占位奖励。
// 【修改指南】只实际派遣原表零魅力的第一区；其余区只核配置，未验证魅力不得称已开放。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class Phase18PetClockProof {
  private static final long START = 1_700_000_000L;
  private static final Clock FIXED = Clock.fixed(Instant.ofEpochSecond(START), ZoneOffset.UTC);

  private Phase18PetClockProof() {}

  private static void check(boolean b) {
    if (!b) {
      throw new AssertionError("native expedition clock witness");
    }
  }

  private static void seed(Database db) throws Exception {
    try (var c = db.open();
        var s = c.createStatement()) {
      s.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,level INTEGER,gold"
              + " INTEGER)");
      s.execute("INSERT INTO game_character VALUES(101,10,70,100),(202,20,70,200)");
      s.execute(
          "CREATE TABLE p4_account_collection(account_id INTEGER,category TEXT,collection_id"
              + " TEXT)");
      s.execute("INSERT INTO p4_account_collection VALUES(10,'PET','demo-a'),(20,'PET','demo-b')");
      s.execute(
          "CREATE TABLE p9_explore(owner INTEGER,slot INTEGER,tier INTEGER,ready INTEGER,PRIMARY"
              + " KEY(owner,slot))");
      s.execute("CREATE TABLE p9_goods(owner INTEGER,item TEXT,n INTEGER,PRIMARY KEY(owner,item))");
    }
  }

  private static long ready(Database db, int id) throws Exception {
    try (var c = db.open()) {
      return Phase9Endgame.one(c, "SELECT ready FROM p9_explore WHERE owner=? AND slot=0", id);
    }
  }

  private static long gold(Database db) throws Exception {
    try (var c = db.open()) {
      check(Phase9Endgame.one(c, "SELECT COUNT(*) FROM p9_goods") == 0);
      return Phase9Endgame.one(c, "SELECT sum(gold) FROM game_character");
    }
  }

  private static void rejectBeforeReady(Phase9Endgame game) throws Exception {
    try {
      game.returnPet(0);
    } catch (IllegalArgumentException notReady) {
      return;
    }
    throw new AssertionError("premature native timer resolved");
  }

  public static void main(String[] args) throws Exception {
    Path file = Path.of(args[0]);
    if (Files.exists(file)) {
      throw new IllegalArgumentException("new synthetic DB required");
    }
    String fingerprint = args[2] + ":" + args[3];
    var solo = SoloBalance.from(new Properties());
    try (var db = new Database(file.toString(), solo)) {
      seed(db);
      System.setProperty(StockPetExpeditions.CLOCK, "off");
      var before = new Phase9Endgame(db, 101, args[1], FIXED);
      before.explore(1, 0);
      check(ready(db, 101) == START + 600);
      System.setProperty(StockPetExpeditions.CLOCK, fingerprint);
      var nativeGame = new Phase9Endgame(db, 202, args[1], FIXED);
      nativeGame.explore(1, 0);
      check(ready(db, 202) == START + 72_000 && ready(db, 101) == START + 600);
      rejectBeforeReady(nativeGame);
      check(ready(db, 202) == START + 72_000 && gold(db) == 300);
    } finally {
      System.clearProperty(StockPetExpeditions.CLOCK);
    }
    try (var reopened = new Database(file.toString(), solo)) {
      check(ready(reopened, 101) == START + 600 && ready(reopened, 202) == START + 72_000);
      check(gold(reopened) == 300);
    }
    System.out.println("P18-PET-CLOCK\t600\t72000\t300\t0\treopened");
  }
}
