// 【模块职责】独立 SQLite 回归验证成就定义入参校验、角色存在性守卫及一次性建表初始化。
// 【上游入口与下游输出】直接调用 AchievementAndPetitionService 公开入口，断言异常、落库状态与只读无写锁行为。
// 【线程模型与不变量】严禁触碰正式存档；每次运行使用独立临时 SQLite 目录并在退出前清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增校验规则或边界用例时在此补充断言，不吞异常。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.feature.AchievementAndPetitionService;
import org.jfzr.feature.AchievementAndPetitionService.AchievementDef;
import org.jfzr.feature.AchievementAndPetitionService.AchievementView;
import org.jfzr.feature.WriteTxn;

public final class AchievementValidationAndSchemaInitRegression {
  private static int passed;

  @FunctionalInterface
  private interface ThrowingOp {
    void run() throws Exception;
  }

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("FAIL: " + label);
    }
    passed++;
  }

  private static void rejectsIae(ThrowingOp op, String label) throws Exception {
    try {
      op.run();
    } catch (IllegalArgumentException ex) {
      passed++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }

  private static void seedCharacterTable(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(101,'hero_acc','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES(101,101,0,'RealHero',1,50,1000)");
    }
  }

  private static void testRegisterDefinitionValidation(Database db) throws Exception {
    rejectsIae(
        () -> AchievementAndPetitionService.registerDefinition(
            null, new AchievementDef("ACH_OK", "Ok", 1, 0L, "", 0)),
        "null db rejected");
    rejectsIae(() -> AchievementAndPetitionService.registerDefinition(db, null), "null def rejected");
    rejectsIae(
        () -> AchievementAndPetitionService.registerDefinition(
            db, new AchievementDef(null, "Title", 1, 0L, "", 0)),
        "null id rejected");
    rejectsIae(
        () -> AchievementAndPetitionService.registerDefinition(
            db, new AchievementDef("   ", "Title", 1, 0L, "", 0)),
        "blank id rejected");
    rejectsIae(
        () -> AchievementAndPetitionService.registerDefinition(
            db, new AchievementDef("ACH\0BAD", "Title", 1, 0L, "", 0)),
        "NUL in id rejected");
    rejectsIae(
        () -> AchievementAndPetitionService.registerDefinition(
            db, new AchievementDef("ACH_NULL_TITLE", null, 1, 0L, "", 0)),
        "null title rejected");
    rejectsIae(
        () -> AchievementAndPetitionService.registerDefinition(
            db, new AchievementDef("ACH_BLANK_TITLE", "  ", 1, 0L, "", 0)),
        "blank title rejected");
    rejectsIae(
        () -> AchievementAndPetitionService.registerDefinition(
            db, new AchievementDef("ACH_NUL_TITLE", "Bad\0Title", 1, 0L, "", 0)),
        "NUL in title rejected");
    rejectsIae(
        () -> AchievementAndPetitionService.registerDefinition(
            db, new AchievementDef("ACH_NULL_ITEM", "Title", 1, 0L, null, 0)),
        "null rewardItem rejected");
    rejectsIae(
        () -> AchievementAndPetitionService.registerDefinition(
            db, new AchievementDef("ACH_NUL_ITEM", "Title", 1, 0L, "Item\0X", 1)),
        "NUL in rewardItem rejected");
    rejectsIae(
        () -> AchievementAndPetitionService.registerDefinition(
            db, new AchievementDef("ACH_ZERO_TARGET", "Title", 0, 0L, "", 0)),
        "zero targetProgress rejected");
    rejectsIae(
        () -> AchievementAndPetitionService.registerDefinition(
            db, new AchievementDef("ACH_NEG_GOLD", "Title", 1, -1L, "", 0)),
        "negative rewardGold rejected");
    rejectsIae(
        () -> AchievementAndPetitionService.registerDefinition(
            db, new AchievementDef("ACH_OVER_GOLD", "Title", 1, 3_000_000_000L, "", 0)),
        "3B rewardGold rejected");
    rejectsIae(
        () -> AchievementAndPetitionService.registerDefinition(
            db, new AchievementDef("ACH_OVER_MAX_INT", "Title", 1, (long) Integer.MAX_VALUE + 1L, "", 0)),
        "INT_MAX+1 rewardGold rejected");
    rejectsIae(
        () -> AchievementAndPetitionService.registerDefinition(
            db, new AchievementDef("ACH_NEG_QTY", "Title", 1, 0L, "P9_Item", -1)),
        "negative rewardQty rejected");
    rejectsIae(
        () -> AchievementAndPetitionService.registerDefinition(
            db, new AchievementDef("ACH_ITEM_ZERO_QTY", "Title", 1, 0L, "P9_Item", 0)),
        "non-blank rewardItem with qty=0 rejected");
    rejectsIae(
        () -> AchievementAndPetitionService.registerDefinition(
            db, new AchievementDef("ACH_BLANK_ITEM_POS_QTY", "Title", 1, 0L, "", 2)),
        "blank rewardItem with qty>0 rejected");
    rejectsIae(
        () -> AchievementAndPetitionService.registerDefinition(
            db, new AchievementDef("ACH_SPACE_ITEM_POS_QTY", "Title", 1, 0L, "   ", 1)),
        "whitespace rewardItem with qty>0 rejected");

    AchievementAndPetitionService.registerDefinition(
        db, new AchievementDef("ACH_ITEM_ONLY", "纯物品成就", 2, 0L, "P9_PureItem", 3));
    AchievementAndPetitionService.registerDefinition(
        db, new AchievementDef("ACH_GOLD_ONLY", "纯金币成就", 1, 1500L, "", 0));
    AchievementAndPetitionService.registerDefinition(
        db, new AchievementDef("ACH_HONOR_ONLY", "纯荣誉成就", 1, 0L, "", 0));
    AchievementAndPetitionService.registerDefinition(
        db, new AchievementDef("ACH_MAX_GOLD", "上限金币成就", 1, Integer.MAX_VALUE, "", 0));
    passed += 4;
  }

  private static void testCharacterExistenceAndRewards(Database db) throws Exception {
    long ghostId = 999999L;
    rejectsIae(
        () -> AchievementAndPetitionService.recordProgress(db, ghostId, "ACH_ITEM_ONLY", 2),
        "ghost character recordProgress rejected");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_achievement_progress WHERE character_id=?", ghostId) == 0,
        "ghost character wrote zero progress rows");

    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p12_achievement_progress(character_id,achievement_id,progress,claimed,updated_at) "
                    + "VALUES(?,?,?,?,1)")) {
      for (String achId : List.of("ACH_ITEM_ONLY", "ACH_GOLD_ONLY", "ACH_HONOR_ONLY")) {
        ps.setLong(1, ghostId);
        ps.setString(2, achId);
        ps.setInt(3, 5);
        ps.setInt(4, 0);
        ps.addBatch();
      }
      ps.executeBatch();
    }

    check(!AchievementAndPetitionService.claimReward(db, ghostId, "ACH_ITEM_ONLY"), "ghost pure-item claim rejected");
    check(!AchievementAndPetitionService.claimReward(db, ghostId, "ACH_GOLD_ONLY"), "ghost gold claim rejected");
    check(!AchievementAndPetitionService.claimReward(db, ghostId, "ACH_HONOR_ONLY"), "ghost honor claim rejected");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_achievement_progress WHERE character_id=? AND claimed=1", ghostId) == 0,
        "ghost character claimed flag stayed 0");
    check(
        scalar(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_goods'") == 0
            || scalar(db, "SELECT COUNT(*) FROM p9_goods WHERE owner=?", ghostId) == 0,
        "ghost character received zero p9_goods rows");

    long heroId = 101L;
    long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=?", heroId);

    AchievementView itemView = AchievementAndPetitionService.recordProgress(db, heroId, "ACH_ITEM_ONLY", 2);
    check(itemView.completed() && !itemView.claimed(), "real character completed pure-item achievement");
    check(AchievementAndPetitionService.claimReward(db, heroId, "ACH_ITEM_ONLY"), "real character claimed pure-item");
    check(!AchievementAndPetitionService.claimReward(db, heroId, "ACH_ITEM_ONLY"), "pure-item cannot double-claim");
    check(
        scalar(db, "SELECT n FROM p9_goods WHERE owner=? AND item='P9_PureItem'", heroId) == 3,
        "real character received pure-item goods");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=?", heroId) == goldBefore,
        "pure-item claim did not alter gold");

    AchievementView goldView = AchievementAndPetitionService.recordProgress(db, heroId, "ACH_GOLD_ONLY", 1);
    check(goldView.completed() && !goldView.claimed(), "real character completed gold achievement");
    check(AchievementAndPetitionService.claimReward(db, heroId, "ACH_GOLD_ONLY"), "real character claimed gold");
    check(!AchievementAndPetitionService.claimReward(db, heroId, "ACH_GOLD_ONLY"), "gold cannot double-claim");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=?", heroId) == goldBefore + 1500L,
        "real character received gold reward");

    AchievementView honorView = AchievementAndPetitionService.recordProgress(db, heroId, "ACH_HONOR_ONLY", 1);
    check(honorView.completed() && !honorView.claimed(), "real character completed honor achievement");
    check(AchievementAndPetitionService.claimReward(db, heroId, "ACH_HONOR_ONLY"), "real character claimed honor");
    check(!AchievementAndPetitionService.claimReward(db, heroId, "ACH_HONOR_ONLY"), "honor cannot double-claim");
  }

  private static void testOneTimeSchemaInitAndReadOnlyList(Path dir) throws Exception {
    Path freshDbFile = dir.resolve("fresh-init.db");
    try (Database freshDb = new Database(freshDbFile.toString())) {
      seedCharacterTable(freshDb);
      rejectsIae(
          () -> AchievementAndPetitionService.recordProgress(freshDb, 888888L, "ACH_FIRST_FISH", 1),
          "first-call ghost recordProgress rolls back its WriteTxn");

      List<AchievementView> initial = AchievementAndPetitionService.listAchievements(freshDb, 101L);
      check(initial.size() >= 4, "schema remained committed after first-call rollback");

      try (Connection writerConn = freshDb.open();
          WriteTxn lockTx = new WriteTxn(writerConn)) {
        long startNs = System.nanoTime();
        List<AchievementView> duringWriteLock =
            AchievementAndPetitionService.listAchievements(freshDb, 101L);
        var petitionsDuringWriteLock =
            AchievementAndPetitionService.listPetitions(freshDb, 101L, true);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        check(duringWriteLock.size() == initial.size(), "listAchievements readable under active write lock");
        check(petitionsDuringWriteLock.isEmpty(), "listPetitions readable under active write lock");
        check(elapsedMs < 2000L, "read-only paths did not block on SQLite write lock: " + elapsedMs + "ms");
        lockTx.rollback();
      }
    }
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("ach-val-schema-");
    try {
      Path dbFile = dir.resolve("main.db");
      try (Database db = new Database(dbFile.toString())) {
        seedCharacterTable(db);
        testRegisterDefinitionValidation(db);
        testCharacterExistenceAndRewards(db);
      }
      testOneTimeSchemaInitAndReadOnlyList(dir);
      System.out.println("AchievementValidationAndSchemaInitRegression PASS assertions=" + passed);
    } finally {
      deleteTree(dir);
    }
  }
}
