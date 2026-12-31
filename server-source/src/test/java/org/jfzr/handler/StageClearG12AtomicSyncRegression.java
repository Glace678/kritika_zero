// 【模块职责】端到端验证 stage_clear_commit 新列迁移、0x1B1D/0x3BBF 双向顺序无关 G12 评分与真实扇区数、以及单事务并发与故障回滚原子性。
// 【上游入口与下游输出】独立 main 回归入口；使用隔离临时 SQLite 库驱动 StageClearRewards、StageSettlementDao 与 StageG12LifecycleBridge。
// 【线程模型与不变量】并发测试经 CountDownLatch 同步竞争；每组用例隔离于独立临时库，退出前完整关闭连接池与删除临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 StageClearRewards、StageG12LifecycleBridge、StageRankingStore 或 StageGradedRewardStore 后必须运行本测试。

package org.jfzr.handler;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.RunMetrics;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.StageSettlementMigration;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.feature.StageG12LifecycleBridge;
import org.jfzr.feature.StageGradedRewardStore;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.redteam.guards.L084_G12AtomicProgressGuard;
import org.jfzr.session.Session;

public final class StageClearG12AtomicSyncRegression {
  private static final byte[] CLEAR_BODY = new byte[4];
  private static final String ARENA_STAGE = "Arena_Stage01";
  private static final String HERO_DIFF = "HERO";
  private static final float CLEAR_TIME_SEC = 15.0F;

  private StageClearG12AtomicSyncRegression() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("stage-clear-g12-atomic-");
    try {
      verifyLegacyTableMigration(root.resolve("legacy-mig.db"));
      verifyOrderIndependentScoreAndRealSectors(root.resolve("order-parity.db"));
      verifySoloCombatScorePrecedenceAndSessionFallback(root.resolve("solo-score-fallback.db"));
      verifyConcurrentSingleSync(root.resolve("concurrent-sync.db"));
      verifyFaultInjectionRollbackAndRetry(root.resolve("fault-rank.db"), "g12_stage_wave_rank");
      verifyFaultInjectionRollbackAndRetry(root.resolve("fault-prog.db"), "p12_progression_state");
      System.out.println(
          "PASS: StageClearG12AtomicSyncRegression (migration, order-independent score/DPS, "
              + "solo combat score precedence, session sector fallback, 24-thread concurrency, "
              + "rank & progression fault rollback/retry)");
    } finally {
      deleteTree(root);
    }
  }

  private static void verifyLegacyTableMigration(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      installBaseFixture(conn, 101L, "LegacyHero");
      try (Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE stage_clear_commit("
                + "character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL,"
                + "difficulty TEXT NOT NULL, clear_time_sec REAL NOT NULL, clear_exp INTEGER NOT NULL,"
                + "clear_gold INTEGER NOT NULL, body_hash TEXT NOT NULL,"
                + "committed_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,"
                + "PRIMARY KEY(character_id, run_id))");
      }
      var res =
          StageClearRewards.commit(
              conn, 101L, "run-mig-1", ARENA_STAGE, HERO_DIFF, CLEAR_TIME_SEC, CLEAR_BODY, null, 2);
      check(res.committed(), "legacy migration commit must succeed");
      check(
          scalar(conn, "SELECT cleared_sectors FROM stage_clear_commit WHERE character_id=101 AND run_id='run-mig-1'") == 2L,
          "migrated cleared_sectors must equal 2");
      check(
          scalar(conn, "SELECT base_clear_exp FROM stage_clear_commit WHERE character_id=101 AND run_id='run-mig-1'") == 6000L,
          "migrated base_clear_exp must equal 6000");
      check(
          scalar(conn, "SELECT base_clear_gold FROM stage_clear_commit WHERE character_id=101 AND run_id='run-mig-1'") == 12000L,
          "migrated base_clear_gold must equal 12000");
    }
  }

  private static void verifyOrderIndependentScoreAndRealSectors(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      StageSettlementDao cards = new StageSettlementDao(db, new Random(7));
      P12WaveStateDao waveDao = new P12WaveStateDao(db);
      try (Connection conn = db.open()) {
        installBaseFixture(conn, 201L, "CardFirstPlayer");
        installBaseFixture(conn, 202L, "ClearFirstPlayer");
        RunMetrics.Snapshot metrics = new RunMetrics.Snapshot(35L, 1L, 0L, 0L, "S", "S");

        // 路径 A：正常顺序 0x1B1D -> 0x3BBF，HERO 难度但仅清 1 扇区
        cards.prepare(201L, "run-card-first", ARENA_STAGE, HERO_DIFF, "S", 1, metrics);
        var claimA = cards.claim(201L, "run-card-first", 0);
        check(claimA.ok() && !claimA.replay(), "card-first 0x1B1D claim must succeed");
        var clearA =
            StageClearRewards.commit(
                conn, 201L, "run-card-first", ARENA_STAGE, HERO_DIFF, CLEAR_TIME_SEC, CLEAR_BODY, null, 1);
        check(clearA.committed(), "card-first 0x3BBF commit must succeed");
        check(
            scalar(conn, "SELECT clear_exp FROM stage_clear_commit WHERE character_id=201 AND run_id='run-card-first'") == 0L
                && scalar(conn, "SELECT clear_gold FROM stage_clear_commit WHERE character_id=201 AND run_id='run-card-first'") == 0L,
            "card-first stage_clear_commit must preserve clear_exp=0 and clear_gold=0");

        // 路径 B：抢发顺序 0x3BBF -> 0x1B1D，同副本同难度仅清 1 扇区
        var clearB =
            StageClearRewards.commit(
                conn, 202L, "run-clear-first", ARENA_STAGE, HERO_DIFF, CLEAR_TIME_SEC, CLEAR_BODY, null, 1);
        check(clearB.committed(), "clear-first 0x3BBF commit must succeed");
        cards.prepare(202L, "run-clear-first", ARENA_STAGE, HERO_DIFF, "S", 1, metrics);
        var claimB = cards.claim(202L, "run-clear-first", 0);
        check(claimB.ok() && !claimB.replay(), "clear-first 0x1B1D claim must succeed");

        // 经济守恒校验
        long goldA = scalar(conn, "SELECT gold FROM game_character WHERE id=201");
        long goldB = scalar(conn, "SELECT gold FROM game_character WHERE id=202");
        long expA = scalar(conn, "SELECT exp FROM game_character WHERE id=201");
        long expB = scalar(conn, "SELECT exp FROM game_character WHERE id=202");
        check(goldA == goldB && expA == expB, "gold/exp must be strictly equal across both packet orders");
      }

      int syncedA = StageG12LifecycleBridge.syncPendingClearsForCharacter(waveDao, 201, null);
      int syncedB = StageG12LifecycleBridge.syncPendingClearsForCharacter(waveDao, 202, null);
      check(syncedA == 1 && syncedB == 1, "each character must sync exactly 1 clear");

      StageRankingStore.StageRankPage pageA =
          StageRankingStore.queryPage(waveDao, StageRankingStore.BOARD_ARENA, 201, 1, 10);
      StageRankingStore.StageRankPage pageB =
          StageRankingStore.queryPage(waveDao, StageRankingStore.BOARD_ARENA, 202, 1, 10);
      check(pageA.targetEntry() != null && pageB.targetEntry() != null, "both characters must be ranked");
      check(
          pageA.targetEntry().clearSectorCount() == 1 && pageB.targetEntry().clearSectorCount() == 1,
          "HERO difficulty with 1 real cleared sector must stay 1 (not inflated to 9)");
      check(
          pageA.targetEntry().scorePoint() == pageB.targetEntry().scorePoint()
              && pageA.targetEntry().scorePoint() == 18000,
          "score_point must be identical (18000) regardless of 0x1B1D/0x3BBF order");
      check(
          pageA.targetEntry().dps() == pageB.targetEntry().dps() && pageA.targetEntry().dps() > 0L,
          "dps must be identical regardless of 0x1B1D/0x3BBF order");
    }
  }

  private static void verifySoloCombatScorePrecedenceAndSessionFallback(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      P12WaveStateDao waveDao = new P12WaveStateDao(db);
      try (Connection conn = db.open()) {
        installBaseFixture(conn, 251L, "SoloScorePlayer");
        var res =
            StageClearRewards.commit(
                conn, 251L, "run-solo-score", ARENA_STAGE, HERO_DIFF, CLEAR_TIME_SEC, CLEAR_BODY);
        check(res.committed(), "solo score fixture commit must succeed");
        try (Statement st = conn.createStatement()) {
          st.execute(
              "INSERT INTO solo_run_performance(character_id,run_id,kills,hits,deaths,score,tier) "
                  + "VALUES(251,'run-solo-score',40,2,0,4850,'SS')");
        }
      }
      Session fallbackSession = new Session("solo-fallback", null, null);
      fallbackSession.characterId(251);
      fallbackSession.clearedSectors().add(ARENA_STAGE + "/Sector01");
      fallbackSession.clearedSectors().add(ARENA_STAGE + "/Sector02");
      fallbackSession.clearedSectors().add("OtherStage/Sector99");

      int synced = StageG12LifecycleBridge.syncPendingClearsForCharacter(waveDao, 251, fallbackSession);
      check(synced == 1, "solo score + session fallback row must sync once");
      StageRankingStore.StageRankPage page =
          StageRankingStore.queryPage(waveDao, StageRankingStore.BOARD_ARENA, 251, 1, 10);
      check(page.targetEntry() != null, "solo score player must be ranked");
      check(
          page.targetEntry().scorePoint() == 4850,
          "solo_run_performance.score (4850) must take precedence over base rewards, got "
              + page.targetEntry().scorePoint());
      check(
          page.targetEntry().clearSectorCount() == 2,
          "legacy cleared_sectors=0 row must fall back to matching stage entries in session.clearedSectors (2), got "
              + page.targetEntry().clearSectorCount());
    }
  }

  private static void verifyConcurrentSingleSync(Path dbPath) throws Exception {
    int threads = 24;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      P12WaveStateDao waveDao = new P12WaveStateDao(db);
      try (Connection conn = db.open()) {
        installBaseFixture(conn, 301L, "RaceHero");
        var res =
            StageClearRewards.commit(
                conn, 301L, "run-race-1", ARENA_STAGE, HERO_DIFF, CLEAR_TIME_SEC, CLEAR_BODY, null, 3);
        check(res.committed(), "race fixture commit must succeed");
      }
      CountDownLatch ready = new CountDownLatch(threads);
      CountDownLatch start = new CountDownLatch(1);
      List<Future<Integer>> futures = new ArrayList<>(threads);
      for (int i = 0; i < threads; i++) {
        boolean perCharacter = (i % 2 == 0);
        Callable<Integer> task =
            () -> {
              ready.countDown();
              start.await();
              return perCharacter
                  ? StageG12LifecycleBridge.syncPendingClearsForCharacter(waveDao, 301, null)
                  : StageG12LifecycleBridge.syncPendingClears(waveDao, null);
            };
        futures.add(pool.submit(task));
      }
      check(ready.await(5, TimeUnit.SECONDS), "concurrent workers ready timeout");
      start.countDown();
      int totalSynced = 0;
      for (Future<Integer> future : futures) {
        totalSynced += future.get(15, TimeUnit.SECONDS);
      }
      check(totalSynced == 1, "expected sum of synced counts == 1 across 24 threads, got " + totalSynced);
      try (Connection conn = db.open()) {
        check(
            scalar(conn, "SELECT COUNT(*) FROM g12_clear_sync_cursor WHERE character_id=301 AND run_id='run-race-1'") == 1L,
            "cursor row must be inserted exactly once");
        check(
            scalar(conn, "SELECT level_value FROM p12_progression_state WHERE character_id=301 AND state_key='arena_clear_count'") == 1L,
            "arena_clear_count must increment exactly once");
        check(
            scalar(conn, "SELECT clear_sector_count FROM g12_stage_wave_rank WHERE board_type='ARENA' AND character_id=301") == 3L,
            "arena rank clear_sector_count must equal 3");
      }
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static void verifyFaultInjectionRollbackAndRetry(Path dbPath, String faultTable)
      throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      P12WaveStateDao waveDao = new P12WaveStateDao(db);
      L084_G12AtomicProgressGuard.ensureSchemaCommitted(waveDao);
      StageRankingStore.ensureSchemaCommitted(waveDao);
      StageGradedRewardStore.ensureSchemaCommitted(waveDao);
      try (Connection conn = db.open()) {
        installBaseFixture(conn, 401L, "FaultHero");
        var res =
            StageClearRewards.commit(
                conn, 401L, "run-fault-1", ARENA_STAGE, HERO_DIFF, CLEAR_TIME_SEC, CLEAR_BODY, null, 2);
        check(res.committed(), "fault fixture commit must succeed");
        try (Statement st = conn.createStatement()) {
          st.execute(
              "CREATE TRIGGER trg_fault_inject BEFORE INSERT ON "
                  + faultTable
                  + " BEGIN SELECT RAISE(ABORT, 'injected_sqlite_fault'); END;");
        }
      }

      boolean threw = false;
      try {
        StageG12LifecycleBridge.syncPendingClearsForCharacter(waveDao, 401, null);
      } catch (RuntimeException expected) {
        threw = true;
      }
      check(threw, "injected fault on " + faultTable + " must propagate");

      try (Connection conn = db.open()) {
        check(
            scalar(conn, "SELECT COUNT(*) FROM g12_clear_sync_cursor WHERE character_id=401") == 0L,
            "cursor must roll back on " + faultTable + " fault");
        check(
            scalar(conn, "SELECT COUNT(*) FROM g12_stage_wave_rank WHERE character_id=401") == 0L,
            "rank table must roll back on " + faultTable + " fault");
        check(
            scalar(conn, "SELECT COUNT(*) FROM g12_graded_stage_progress WHERE character_id=401") == 0L,
            "graded progress must roll back on " + faultTable + " fault");
        check(
            scalar(conn, "SELECT COUNT(*) FROM p12_progression_state WHERE character_id=401") == 0L,
            "progression state must roll back on " + faultTable + " fault");
        try (Statement st = conn.createStatement()) {
          st.execute("DROP TRIGGER trg_fault_inject");
        }
      }

      int retrySynced = StageG12LifecycleBridge.syncPendingClearsForCharacter(waveDao, 401, null);
      int secondRetry = StageG12LifecycleBridge.syncPendingClearsForCharacter(waveDao, 401, null);
      check(retrySynced == 1 && secondRetry == 0, "retry after fault removal must succeed once and be idempotent");
      try (Connection conn = db.open()) {
        check(
            scalar(conn, "SELECT COUNT(*) FROM g12_clear_sync_cursor WHERE character_id=401") == 1L,
            "cursor must have 1 row after retry");
        check(
            scalar(conn, "SELECT level_value FROM p12_progression_state WHERE character_id=401 AND state_key='arena_clear_count'") == 1L,
            "arena_clear_count must equal 1 after retry");
        check(
            scalar(conn, "SELECT clear_sector_count FROM g12_stage_wave_rank WHERE board_type='ARENA' AND character_id=401") == 2L,
            "rank clear_sector_count must equal 2 after retry");
      }
    }
  }

  private static void installBaseFixture(Connection conn, long charId, String name)
      throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS account(id INTEGER PRIMARY KEY,cash_point INTEGER,bound_cash_point INTEGER)");
      st.execute("INSERT OR IGNORE INTO account VALUES(1,0,0)");
      st.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER PRIMARY KEY,membership_expire TEXT)");
      st.execute("INSERT OR IGNORE INTO account_vip VALUES(1,'2099-01-01 00:00:00')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL DEFAULT 1,"
              + "name TEXT NOT NULL DEFAULT '', class_id INTEGER NOT NULL DEFAULT 1,"
              + "level INTEGER NOT NULL DEFAULT 1, exp INTEGER NOT NULL DEFAULT 0,"
              + "gold INTEGER NOT NULL DEFAULT 1000, updated_at TEXT, delete_at TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO game_character(id, account_id, name, class_id, level, exp, gold, updated_at, delete_at) "
              + "VALUES(" + charId + ", 1, '" + name + "', 1, 1, 10, 1000, CURRENT_TIMESTAMP, NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY,skill_points INTEGER,updated_at TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY,required_exp INTEGER)");
      st.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(1,100000),(2,100000)");
      st.execute("CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER,event_key TEXT,amount INTEGER,source TEXT,"
          + "old_level INTEGER,new_level INTEGER,old_exp INTEGER,new_exp INTEGER,old_sp INTEGER,new_sp INTEGER,"
          + "base_amount INTEGER,multiplier INTEGER,PRIMARY KEY(character_id,event_key))");
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY,value TEXT)");
      st.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('progression.max_level','2'),('progression.experience_multiplier','1')");
      st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType TEXT)");
      st.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1')");
      st.execute("CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT,enabled INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY,Id TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,"
          + "SkillType TEXT,SkillDetailInfo_SpToLearn TEXT,SkillDetailInfo_MinLevelToLearn INTEGER,"
          + "SkillDetailInfo_LearnInterval INTEGER,SkillDetailInfo_MaxLevel INTEGER,"
          + "SkillDetailInfo_AutoLearnSkillLevel INTEGER,SkillDetailInfo_LimitedLevel INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,StageType TEXT,Level INTEGER,"
          + "ClearExp INTEGER,ClearGold INTEGER,StageClearRewardRule_Id TEXT,"
          + "StageClearRewardRule_EquipableItemLevelRange TEXT,StageClearRewardRule_VipAdditionalRewardId TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO StageInfo VALUES(1,'" + ARENA_STAGE + "','STAGE',10,5000,10000,'R_GOLD','(10,10)','R_ITEM')");
      st.execute("CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY,Id TEXT,"
          + "StageClearBonus_ExpBonusRate TEXT,StageClearBonus_GoldBonusRate TEXT)");
      st.execute("INSERT OR IGNORE INTO StageDifficultySettingInfo VALUES(1,'" + HERO_DIFF + "','0.2','0.2')");
      st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY,wire_value INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT,difficulty TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER,run_id TEXT,stage_id TEXT,"
          + "difficulty TEXT,next_difficulty TEXT,PRIMARY KEY(character_id,run_id))");
      st.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER,stage_id TEXT,difficulty TEXT,"
          + "oid INTEGER UNIQUE,license_type INTEGER,source TEXT,PRIMARY KEY(character_id,stage_id,difficulty))");
      st.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NORMAL',1),('" + HERO_DIFF + "',9)");
      StageSettlementMigration.createSettlementTables(st);
      st.execute("INSERT OR IGNORE INTO stage_settlement_rule VALUES('R_GOLD','" + HERO_DIFF + "','S',"
          + "'<item><CategoryDropInfoIds><item value=\"CAT_GOLD\"/></CategoryDropInfoIds>"
          + "<RandomDropInfo><DropCount value=\"0\"/></RandomDropInfo></item>','test')");
      st.execute("INSERT OR IGNORE INTO stage_settlement_rule VALUES('R_ITEM','" + HERO_DIFF + "','S',"
          + "'<item><CategoryDropInfoIds><item value=\"CAT_ITEM\"/></CategoryDropInfoIds>"
          + "<RandomDropInfo><DropCount value=\"0\"/></RandomDropInfo></item>','test')");
      st.execute("CREATE TABLE IF NOT EXISTS monster_loot_category(category_id TEXT PRIMARY KEY,definition_xml TEXT)");
      st.execute("INSERT OR IGNORE INTO monster_loot_category VALUES('CAT_GOLD','<item><DropCount value=\"1.0f\"/>"
          + "<DropProbability value=\"100.0f\"/><Gold><AmountRange value=\"(25,25)\"/><DropCount value=\"(1,1)\"/>"
          + "<Probability value=\"100.0\"/></Gold><DropInfos/></item>')");
      st.execute("INSERT OR IGNORE INTO monster_loot_category VALUES('CAT_ITEM','<item><DropCount value=\"1.0f\"/>"
          + "<DropProbability value=\"100.0f\"/><Gold><DropCount value=\"(0,0)\"/><Probability value=\"(0.00)\"/></Gold>"
          + "<DropInfos><item><Id value=\"TestGem\"/><Probability value=\"100.0\"/></item></DropInfos></item>')");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES('MISC',2,'CHARACTER')");
      st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(src_file TEXT,Level INTEGER,InventorySize INTEGER,ExtendPrice INTEGER)");
      st.execute("INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,40,0)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Grade TEXT,ItemLevel INTEGER,"
          + "InventoryTab TEXT,MaxStackCount INTEGER,MaxPossessionLimit INTEGER,EquipInfo_MaxDurability REAL,"
          + "src_file TEXT,StatusCondition_key TEXT,EquipInfo_EquipPart TEXT,EquipInfo_EquipCategory TEXT,"
          + "EquipInfo_LimitLevel TEXT)");
      st.execute("INSERT OR IGNORE INTO ItemInfo(row_id,Id,Grade,ItemLevel,InventoryTab,MaxStackCount,"
          + "MaxPossessionLimit,EquipInfo_MaxDurability) VALUES(2,'TestGem','HIGH',10,'MISC',99,0,0)");
      st.execute("CREATE TABLE IF NOT EXISTS class_equip_category(class_type TEXT,category TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS solo_run_performance(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,"
          + "kills INTEGER NOT NULL,hits INTEGER NOT NULL,deaths INTEGER NOT NULL,score INTEGER NOT NULL,"
          + "tier TEXT NOT NULL,PRIMARY KEY(character_id,run_id))");
      st.execute("CREATE TABLE IF NOT EXISTS solo_clear_income(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,"
          + "stage_id TEXT NOT NULL,tier TEXT NOT NULL,first_clear INTEGER NOT NULL,"
          + "gold INTEGER NOT NULL,cash INTEGER NOT NULL,bound INTEGER NOT NULL,PRIMARY KEY(character_id,run_id))");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,"
          + "slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER,item_id TEXT,"
          + "item_row_id INTEGER,grade TEXT,durability REAL,stack_count INTEGER,equipped INTEGER,tab INTEGER,"
          + "option_choice TEXT,enhance_level INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,"
          + "value REAL,source TEXT,PRIMARY KEY(instance_id,kind,status_key))");
    }
  }

  private static long scalar(Connection conn, String sql) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("StageClearG12AtomicSyncRegression FAILED: " + message);
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
