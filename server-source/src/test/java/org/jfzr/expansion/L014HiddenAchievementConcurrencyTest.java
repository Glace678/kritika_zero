// 【模块职责】并发与边界回归测试 L014 隐藏成就判定器、SQLite 幂等账本、背包满回滚与 0x297C/0xE4FA 帧编码。
// 【上游入口与下游输出】独立运行于临时 SQLite 库，验证 16 线程并发、反作弊拒绝、满包回滚与登录快照只读投影。
// 【线程模型与不变量】多线程屏障同步触发同一里程碑，断言 0 SQLITE_BUSY、0 双领、0 误发 0x2448。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 javac + java 直接执行，全项 PASS 方可交付。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog.ConditionKind;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog.HiddenAchievementRule;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog.RewardItemSpec;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog.SubGroupRule;
import org.jfzr.expansion.l014.L014HiddenAchievementCatalog.SubGroupStepSpec;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator.AuthoritativeCodexChangeEvent;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator.AuthoritativeMemorialEvent;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator.AuthoritativeStageClearEvent;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator.EvaluationOutcome;
import org.jfzr.expansion.l014.L014HiddenAchievementLedger;
import org.jfzr.expansion.l014.L014HiddenAchievementLedger.GmGrantAudit;
import org.jfzr.expansion.l014.L014TitleSubGroupNotifier;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;

public final class L014HiddenAchievementConcurrencyTest {
  private static final String TEST_REWARD_BOX = "L014_TitleStepRewardBox";

  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("FAILED: " + detail);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static void seedMinimalSchema(Database db, int bagCapacity) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 70, delete_at TEXT)");
    exec(db, "INSERT INTO game_character(id, level, delete_at) VALUES(1001, 70, NULL)");
    exec(
        db,
        "CREATE TABLE character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY,"
            + "paid_expand_level INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE InventoryExtendLevelInfo("
            + "ExpandLevel INTEGER NOT NULL,"
            + "SlotSize INTEGER NOT NULL,"
            + "CashInventoryNumber INTEGER NOT NULL,"
            + "src_file TEXT NOT NULL)");
    exec(
        db,
        "INSERT INTO InventoryExtendLevelInfo VALUES(1, "
            + bagCapacity
            + ", 0, 'GeneralInfo_CN.xml')");
    exec(
        db,
        "CREATE TABLE quest_title_definition("
            + "title_id TEXT PRIMARY KEY,"
            + "definition_xml TEXT NOT NULL)");
    String permXml =
        "<item><Status type=\"associative_array\">"
            + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"50\"/></item>"
            + "</Status></item>";
    for (String titleId :
        List.of("TitleB_4_6", "TitleB_5_1", "TitleB_6_1", "ACBind_Title_Rare_OBT7")) {
      try (Connection conn = db.open();
          var ps =
              conn.prepareStatement(
                  "INSERT INTO quest_title_definition(title_id, definition_xml) VALUES(?,?)")) {
        ps.setString(1, titleId);
        ps.setString(2, permXml);
        ps.executeUpdate();
      }
    }
    exec(
        db,
        "CREATE TABLE character_quest_title("
            + "oid INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,"
            + "title_id TEXT NOT NULL,"
            + "source_quest TEXT NOT NULL,"
            + "UNIQUE(character_id, title_id))");
    exec(
        db,
        "CREATE TABLE inventory_tab_map("
            + "code TEXT PRIMARY KEY,"
            + "tab_value INTEGER NOT NULL,"
            + "scope TEXT NOT NULL)");
    exec(db, "INSERT INTO inventory_tab_map(code, tab_value, scope) VALUES('CONSUME', 2, 'ROLE')");
    exec(
        db,
        "CREATE TABLE ItemInfo("
            + "row_id INTEGER PRIMARY KEY,"
            + "Id TEXT NOT NULL,"
            + "InventoryTab TEXT NOT NULL,"
            + "MaxStackCount INTEGER NOT NULL,"
            + "MaxPossessionLimit INTEGER NOT NULL,"
            + "Grade TEXT NOT NULL,"
            + "EquipInfo_MaxDurability REAL NOT NULL)");
    exec(
        db,
        "INSERT INTO ItemInfo VALUES(9001, '"
            + TEST_REWARD_BOX
            + "', 'CONSUME', 1, 99, 'RARE', 0.0)");
    exec(
        db,
        "CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL,"
            + "slot_index INTEGER NOT NULL,"
            + "item_serial INTEGER NOT NULL,"
            + "item_serial_hi INTEGER NOT NULL DEFAULT 0,"
            + "item_id TEXT NOT NULL,"
            + "item_row_id INTEGER NOT NULL,"
            + "grade TEXT NOT NULL DEFAULT '',"
            + "durability REAL NOT NULL DEFAULT 0,"
            + "stack_count INTEGER NOT NULL DEFAULT 1,"
            + "equipped INTEGER NOT NULL DEFAULT 0,"
            + "tab INTEGER NOT NULL DEFAULT 2,"
            + "option_choice TEXT)");
  }

  private static L014HiddenAchievementCatalog buildTestCatalogWithBox() {
    HiddenAchievementRule borgRule =
        new HiddenAchievementRule(
            "ACH_TITLEB_4_6",
            "TitleB_4_6",
            "TitleB_4",
            1,
            ConditionKind.NO_HIT_SOLO_BOSS,
            "Stage_Borg",
            Set.of("MASTER", "HELL", "HERO", "CONQUER"),
            300.0f,
            15,
            0,
            0,
            1,
            "",
            "",
            0L,
            0L,
            null);
    HiddenAchievementRule comboRule =
        new HiddenAchievementRule(
            "ACH_COMBO_1000",
            "TitleB_5_1",
            "TitleB_5",
            1,
            ConditionKind.COMBO_THOUSAND,
            "",
            Set.of(),
            0.0f,
            Integer.MAX_VALUE,
            Integer.MAX_VALUE,
            1000,
            Integer.MAX_VALUE,
            "",
            "",
            0L,
            0L,
            null);
    HiddenAchievementRule codexRule =
        new HiddenAchievementRule(
            "ACH_CODEX_ALL",
            "TitleB_6_1",
            "TitleB_6",
            1,
            ConditionKind.CODEX_FULL_COLLECTION,
            "",
            Set.of(),
            0.0f,
            Integer.MAX_VALUE,
            Integer.MAX_VALUE,
            0,
            Integer.MAX_VALUE,
            "CODEX_ALL",
            "",
            0L,
            0L,
            null);
    HiddenAchievementRule memorialRule =
        new HiddenAchievementRule(
            "ACH_MEMORIAL_OBT7",
            "ACBind_Title_Rare_OBT7",
            "Title_Event",
            1,
            ConditionKind.MEMORIAL_EVENT_WINDOW,
            "",
            Set.of(),
            0.0f,
            Integer.MAX_VALUE,
            Integer.MAX_VALUE,
            0,
            Integer.MAX_VALUE,
            "",
            "EVENT_OBT_7TH",
            1_700_000_000L,
            1_700_100_000L,
            null);

    SubGroupRule borgSubGroup =
        new SubGroupRule(
            "TitleB_4",
            List.of("TitleB_4_6"),
            List.of(
                new SubGroupStepSpec(
                    1,
                    1,
                    new RewardItemSpec(TEST_REWARD_BOX, 1),
                    Map.of("AttackPower", 120.0f))));
    SubGroupRule comboSubGroup =
        new SubGroupRule(
            "TitleB_5",
            List.of("TitleB_5_1"),
            List.of(new SubGroupStepSpec(1, 1, null, Map.of("CriticalRating", 50.0f))));
    SubGroupRule codexSubGroup =
        new SubGroupRule(
            "TitleB_6",
            List.of("TitleB_6_1"),
            List.of(new SubGroupStepSpec(1, 1, null, Map.of("Strength", 30.0f))));
    SubGroupRule memorialSubGroup =
        new SubGroupRule(
            "Title_Event",
            List.of("ACBind_Title_Rare_OBT7"),
            List.of(new SubGroupStepSpec(1, 1, null, Map.of("AttackPower", 60.0f))));

    return L014HiddenAchievementCatalog.of(
        List.of(borgRule, comboRule, codexRule, memorialRule),
        List.of(borgSubGroup, comboSubGroup, codexSubGroup, memorialSubGroup));
  }

  private static void test16ThreadConcurrencyAndWireTruth(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l014-concurrency-16.db");
    L014HiddenAchievementCatalog catalog = buildTestCatalogWithBox();
    L014HiddenAchievementEvaluator evaluator = new L014HiddenAchievementEvaluator(catalog);

    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedMinimalSchema(db, 16);
      L014HiddenAchievementLedger.ensureSchemaOnce(db);

      int threads = 16;
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      CountDownLatch ready = new CountDownLatch(threads);
      CountDownLatch fire = new CountDownLatch(1);
      List<Future<EvaluationOutcome>> futures = new ArrayList<>();
      List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());

      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  fire.await(5, TimeUnit.SECONDS);
                  try {
                    return evaluator.onAuthoritativeStageClear(
                        db,
                        new AuthoritativeStageClearEvent(
                            1001L, "Stage_Borg", "HERO", 240.5f, 10, 0, 420, 1, 1_750_000_000L));
                  } catch (Throwable failure) {
                    errors.add(failure);
                    throw new RuntimeException(failure);
                  }
                }));
      }

      int committedCount = 0;
      List<Packet> allEmittedFrames = new ArrayList<>();
      try {
        check(ready.await(5, TimeUnit.SECONDS), "all 16 worker threads should reach start barrier");
        fire.countDown();
        for (Future<EvaluationOutcome> future : futures) {
          EvaluationOutcome outcome = future.get(15, TimeUnit.SECONDS);
          if (outcome.committed()) {
            committedCount++;
          }
          allEmittedFrames.addAll(outcome.postCommitFrames());
        }
      } finally {
        pool.shutdownNow();
      }

      check(errors.isEmpty(), "zero SQLITE_BUSY or runtime errors expected under 16-thread contention");
      check(committedCount == 1, "exactly 1 thread should commit the milestone, got " + committedCount);
      check(
          queryLong(db, "SELECT COUNT(*) FROM l014_hidden_achievement_claim") == 1L,
          "l014_hidden_achievement_claim must contain exactly 1 row");
      check(
          queryLong(db, "SELECT COUNT(*) FROM l014_title_subgroup_step") == 1L,
          "l014_title_subgroup_step must contain exactly 1 row");
      check(
          queryLong(db, "SELECT COUNT(*) FROM character_quest_title WHERE character_id=1001") == 1L,
          "character_quest_title must contain exactly 1 row");
      try (Connection conn = db.open()) {
        long boxQty = RewardInventory.count(conn, 1001L, TEST_REWARD_BOX);
        check(boxQty == 1L, "reward box must be granted strictly once, got " + boxQty);
      }

      // 逐字节协议验证：严格仅 1 组帧（0xE4FA + 0x297C），绝无 0x2448
      check(allEmittedFrames.size() == 2, "expected strictly 1 pair of frames (0xE4FA + 0x297C), got " + allEmittedFrames.size());
      boolean sawStepFrame = false;
      boolean sawCompleteFrame = false;
      for (Packet pkt : allEmittedFrames) {
        check(pkt.opcode() != 0x2448, "forbidden drifted opcode 0x2448 must never be emitted");
        if (pkt.opcode() == 0xE4FA) {
          Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(0xE4FA, pkt.body());
          check("TitleB_4".equals(decoded.get("SubGroupId")), "0xE4FA SubGroupId mismatch");
          check(Long.valueOf(1L).equals(decoded.get("NewStep")), "0xE4FA NewStep must equal 1");
          sawStepFrame = true;
        } else if (pkt.opcode() == 0x297C) {
          Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(0x297C, pkt.body());
          check("TitleB_4".equals(decoded.get("SubGroupId")), "0x297C SubGroupId mismatch");
          sawCompleteFrame = true;
        } else {
          throw new AssertionError("Unexpected opcode: " + pkt.opcodeHex());
        }
      }
      check(sawStepFrame && sawCompleteFrame, "both 0xE4FA and 0x297C frames must be emitted once");
    }
    System.out.println("PASS 16-thread concurrency: single ledger claim, single reward box, exact 0xE4FA+0x297C wire bytes");
  }

  private static void testAntiCheatAndExpiredMemorialRejection(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l014-anticheat.db");
    L014HiddenAchievementCatalog catalog = buildTestCatalogWithBox();
    L014HiddenAchievementEvaluator evaluator = new L014HiddenAchievementEvaluator(catalog);

    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedMinimalSchema(db, 16);

      // 1) 死亡次数超标、多人、被击超 15 次、超时、难度不符、低连击 -> 全部拒绝
      List<AuthoritativeStageClearEvent> invalidEvents =
          List.of(
              new AuthoritativeStageClearEvent(1001L, "Stage_Borg", "HERO", 200f, 5, 1, 500, 1, 1_750_000_000L),
              new AuthoritativeStageClearEvent(1001L, "Stage_Borg", "HERO", 200f, 5, 0, 500, 2, 1_750_000_000L),
              new AuthoritativeStageClearEvent(1001L, "Stage_Borg", "HERO", 200f, 16, 0, 500, 1, 1_750_000_000L),
              new AuthoritativeStageClearEvent(1001L, "Stage_Borg", "HERO", 301f, 5, 0, 500, 1, 1_750_000_000L),
              new AuthoritativeStageClearEvent(1001L, "Stage_Borg", "NORMAL", 120f, 0, 0, 999, 1, 1_750_000_000L),
              new AuthoritativeStageClearEvent(1001L, "Stage_Borg", "HERO", -1f, 0, 0, 1500, 1, 1_750_000_000L));
      for (AuthoritativeStageClearEvent bad : invalidEvents) {
        EvaluationOutcome out = evaluator.onAuthoritativeStageClear(db, bad);
        check(!out.committed() && out.postCommitFrames().isEmpty(), "invalid combat event must be rejected");
      }

      // 2) 未满图鉴收集 -> 拒绝
      EvaluationOutcome badCodex =
          evaluator.onAuthoritativeCodexChange(
              db, new AuthoritativeCodexChangeEvent(1001L, "CODEX_ALL", 99, 100, 1_750_000_000L));
      check(!badCodex.committed(), "incomplete codex event must be rejected");

      // 3) 绝版纪念称号活动窗已过期且无 GM 审计 -> 100% 拒绝
      EvaluationOutcome expiredMemorial =
          evaluator.onAuthoritativeMemorialEvent(
              db,
              new AuthoritativeMemorialEvent(
                  1001L, "EVENT_OBT_7TH", "ACBind_Title_Rare_OBT7", 1_750_000_000L, null));
      check(!expiredMemorial.committed(), "expired memorial window without GM audit must be rejected");
      check(
          queryLong(db, "SELECT COUNT(*) FROM character_quest_title") == 0L,
          "rejected events must never write into character_quest_title");

      // 4) 合法绝版窗口（或合法 GM 审计）允许授予，且重放幂等
      EvaluationOutcome gmGranted =
          evaluator.onAuthoritativeMemorialEvent(
              db,
              new AuthoritativeMemorialEvent(
                  1001L,
                  "EVENT_OBT_7TH",
                  "ACBind_Title_Rare_OBT7",
                  1_750_000_000L,
                  new GmGrantAudit("GM-AUDIT-001", "gm_alpha", "legacy player compensation")));
      check(gmGranted.committed() && gmGranted.newlyGrantedTitles().equals(List.of("ACBind_Title_Rare_OBT7")),
          "valid GM audit memorial grant must succeed");
      check(
          queryLong(db, "SELECT COUNT(*) FROM l014_gm_title_grant_audit WHERE audit_id='GM-AUDIT-001'") == 1L,
          "GM audit record must be persisted");
      EvaluationOutcome replay =
          evaluator.onAuthoritativeMemorialEvent(
              db,
              new AuthoritativeMemorialEvent(
                  1001L, "EVENT_OBT_7TH", "ACBind_Title_Rare_OBT7", 1_700_050_000L, null));
      check(!replay.committed() && replay.postCommitFrames().isEmpty(), "replayed memorial claim must be idempotent");
    }
    System.out.println("PASS anti-cheat & memorial window: low-threshold/expired rejected, GM audit persisted");
  }

  private static void testInventoryFullRollbackAndRetry(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l014-bag-full.db");
    L014HiddenAchievementCatalog catalog = buildTestCatalogWithBox();
    L014HiddenAchievementEvaluator evaluator = new L014HiddenAchievementEvaluator(catalog);

    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      // 容量仅 1 格并预先占满
      seedMinimalSchema(db, 1);
      exec(
          db,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
              + "VALUES(1001, 0, 0, 7777, 0, 'DummyFiller', 1, 'COMMON', 0.0, 1, 0, 2)");

      AuthoritativeStageClearEvent clear =
          new AuthoritativeStageClearEvent(1001L, "Stage_Borg", "HERO", 180f, 3, 0, 200, 1, 1_750_000_000L);
      EvaluationOutcome fullOutcome = evaluator.onAuthoritativeStageClear(db, clear);

      check(!fullOutcome.committed(), "full bag must not commit");
      check(fullOutcome.inventoryFullRollback(), "full bag must report inventoryFullRollback");
      check(fullOutcome.postCommitFrames().isEmpty(), "full bag rollback must emit 0 frames");
      check(
          queryLong(db, "SELECT COUNT(*) FROM l014_hidden_achievement_claim") == 0L
              && queryLong(db, "SELECT COUNT(*) FROM l014_title_subgroup_step") == 0L
              && queryLong(db, "SELECT COUNT(*) FROM character_quest_title") == 0L,
          "full bag rollback must leave ledger and character_quest_title completely clean");

      // 清理背包后重试应成功入包并出帧
      exec(db, "DELETE FROM character_inventory WHERE character_id=1001");
      EvaluationOutcome retryOutcome = evaluator.onAuthoritativeStageClear(db, clear);
      check(retryOutcome.committed() && !retryOutcome.inventoryFullRollback(), "retry after freeing bag must succeed");
      check(retryOutcome.postCommitFrames().size() == 2, "retry must emit 0xE4FA and 0x297C");
      try (Connection conn = db.open()) {
        check(RewardInventory.count(conn, 1001L, TEST_REWARD_BOX) == 1L, "retry must grant reward box once");
      }
    }
    System.out.println("PASS bag-full rollback: zero ledger lockup on RewardInventory.Full, retry succeeds");
  }

  private static void testAllCategoriesAndReadOnlySnapshotProjection(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l014-snapshot.db");
    L014HiddenAchievementCatalog defaultCatalog = L014HiddenAchievementCatalog.loadDefault();
    check(
        defaultCatalog.loadedTitleLocaleCount() >= 1100 && defaultCatalog.loadedSubGroupLocaleCount() == 144,
        "default catalog must load vanilla locale_zh.json titles & subgroups");
    check("血裔骑士".equals(defaultCatalog.titleName("TitleB_4_6")), "TitleB_4_6 locale name mismatch");

    L014HiddenAchievementCatalog catalog = buildTestCatalogWithBox();
    L014HiddenAchievementEvaluator evaluator = new L014HiddenAchievementEvaluator(catalog);

    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedMinimalSchema(db, 16);
      // 触发无伤首领 + 千连击 + 图鉴全收集
      EvaluationOutcome s1 =
          evaluator.onAuthoritativeStageClear(
              db,
              new AuthoritativeStageClearEvent(1001L, "Stage_Borg", "CONQUER", 250f, 5, 0, 1200, 1, 1_750_000_000L));
      check(s1.committed() && s1.newlyGrantedTitles().containsAll(List.of("TitleB_4_6", "TitleB_5_1")),
          "authoritative clear with 1200 combo should unlock both solo boss and combo titles");

      EvaluationOutcome s2 =
          evaluator.onAuthoritativeCodexChange(
              db, new AuthoritativeCodexChangeEvent(1001L, "CODEX_ALL", 100, 100, 1_750_000_000L));
      check(s2.committed() && s2.newlyGrantedTitles().equals(List.of("TitleB_6_1")),
          "codex full collection should unlock TitleB_6_1");
    }

    // 只读快照连接验证：绝不触发写入，且正确投影 TitleSubGroupStepReward 与 TitleSubGroupRewardStatus
    try (Database roDb = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA);
        Connection roConn = roDb.open()) {
      Map<String, Integer> steps =
          L014TitleSubGroupNotifier.queryTitleSubGroupStepReward(roConn, 1001L);
      check(
          Integer.valueOf(1).equals(steps.get("TitleB_4"))
              && Integer.valueOf(1).equals(steps.get("TitleB_5"))
              && Integer.valueOf(1).equals(steps.get("TitleB_6")),
          "read-only snapshot must project all 3 claimed subgroup steps");

      Map<String, Float> status =
          L014TitleSubGroupNotifier.queryTitleSubGroupRewardStatus(roConn, catalog, 1001L);
      check(
          Float.compare(status.get("AttackPower"), 120.0f) == 0
              && Float.compare(status.get("CriticalRating"), 50.0f) == 0
              && Float.compare(status.get("Strength"), 30.0f) == 0,
          "read-only snapshot must aggregate subgroup reward status bonuses accurately");
    }
    System.out.println("PASS default locale catalog + 4 condition categories + read-only login snapshot projection");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l014-hidden-ach-test-");
    try {
      test16ThreadConcurrencyAndWireTruth(tempDir);
      testAntiCheatAndExpiredMemorialRejection(tempDir);
      testInventoryFullRollbackAndRetry(tempDir);
      testAllCategoriesAndReadOnlySnapshotProjection(tempDir);
      System.out.println("ALL L014HiddenAchievementConcurrencyTest CHECKS PASSED");
    } finally {
      try (var stream = Files.walk(tempDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}
