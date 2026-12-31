/* 【模块职责】32 线程并发洗点实弹压测，复现未接线 AP 永久丢失并验证 L089 防御胶囊双守恒与回滚。
 * 【上游入口与下游输出】直接通过 JDK 21 main 入口运行；在临时 SQLite 库中驱动 SkillLearningDao、SkillResetSync 与防御胶囊。
 * 【线程模型与不变量】32 线程 CyclicBarrier 同步竞争 BEGIN IMMEDIATE，校验 SP/AP 零偏差、无 SQLITE_BUSY 失败及异常完整回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止修改任何存量类可见性，保持受控反射调用与临时目录自动清理。
 */

package org.jfzr.redteam.race;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AwakeningProgressionDao;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.data.dao.SkillLearningDao;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.protocol.SkillActionCodec;
import org.jfzr.redteam.guards.L089_AwakeningPointConservationGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L089_ClassChangeSkillResetRaceTest_PR1237 {
  private static final int THREADS = 32;
  private static final long CHARACTER_ID = 1001L;
  private static final int LEGAL_SP_CAP = 20;
  private static final int LEGAL_AP_CAP = 10;
  private static final int INITIAL_STONES = 5;
  private static final int RESET_TAB = 2;
  private static final int RESET_SLOT = 0;
  private static final String AWAKEN_SKILL = "BzkAwaken";
  private static final int SKILL_SP_COST = 2;
  private static final int SKILL_AP_COST = 5;

  private record RaceSummary(int ok, int rejected, int busy, int errors) {}

  private L089_ClassChangeSkillResetRaceTest_PR1237() {}

  public static void main(String[] args) throws Exception {
    System.out.println("=== L089 32-Thread Awakening Point Conservation Race Suite ===");
    runScenarioABaselineLeak();
    runScenarioBGuardedDualConservation();
    runScenarioCReplayRollbackAndPromotion();
    System.out.println("ALL L089 SCENARIOS PASSED.");
  }

  /** 场景 A：未接线基线复现——32 线程并发洗点确认 SP 守恒而 5 点 AP 永久丢失。 */
  private static void runScenarioABaselineLeak() throws Exception {
    Path tempDir = Files.createTempDirectory("l089-scenario-a-");
    try (Database db = openFixtureDb(tempDir)) {
      learnAwakenSkillUnwired(db, 1);
      assertBalance(db, 18, 5, 1, INITIAL_STONES, "Scenario A post-learn");

      RaceSummary race = runConcurrentReset(db, false, null);
      int finalSp = readSp(db);
      int finalAp = AwakeningProgressionDao.read(db, CHARACTER_ID).awakeningPoints();
      int remainingSkills = countLearnedSkills(db);
      int stonesLeft = readStoneCount(db);
      int spDelta = finalSp - LEGAL_SP_CAP;
      int leakedAp = LEGAL_AP_CAP - finalAp;

      System.out.printf(
          "[Scenario A - Baseline Unwired] ok=%d rejected=%d busy=%d errors=%d stonesLeft=%d "
              + "remainingSkills=%d finalSp=%d (spDelta=%d) finalAp=%d (leaked=%d)%n",
          race.ok(), race.rejected(), race.busy(), race.errors(), stonesLeft,
          remainingSkills, finalSp, spDelta, finalAp, leakedAp);

      requireEq(1, race.ok(), "Scenario A ok");
      requireEq(THREADS - 1, race.rejected(), "Scenario A rejected");
      requireEq(0, race.busy(), "Scenario A busy");
      requireEq(0, race.errors(), "Scenario A errors");
      requireEq(INITIAL_STONES - 1, stonesLeft, "Scenario A stonesLeft");
      requireEq(0, remainingSkills, "Scenario A remainingSkills");
      requireEq(LEGAL_SP_CAP, finalSp, "Scenario A finalSp");
      requireEq(5, finalAp, "Scenario A leaked finalAp baseline");
      requireEq(5, leakedAp, "Scenario A leakedAp");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  /** 场景 B：接入防御胶囊后的 32 线程 SP/AP 双守恒 + 多轮循环 + 历史存量反算兜底。 */
  private static void runScenarioBGuardedDualConservation() throws Exception {
    Path tempDir = Files.createTempDirectory("l089-scenario-b-");
    try (Database db = openFixtureDb(tempDir)) {
      // 第 1 轮：带防御胶囊学技 lv1（2 SP + 5 AP），32 线程并发洗点
      learnAwakenSkillGuarded(db, 1);
      verifyDualConservation(db, LEGAL_SP_CAP, LEGAL_AP_CAP, "Scenario B round1 post-learn");

      RaceSummary round1 = runConcurrentReset(db, true, LEGAL_AP_CAP);
      int finalSp = readSp(db);
      int finalAp = AwakeningProgressionDao.read(db, CHARACTER_ID).awakeningPoints();
      int stonesLeft = readStoneCount(db);
      int spDelta = finalSp - LEGAL_SP_CAP;
      int apDelta = finalAp - LEGAL_AP_CAP;

      System.out.printf(
          "[Scenario B - Guarded Round 1] ok=%d rejected=%d busy=%d errors=%d stonesLeft=%d "
              + "finalSp=%d (spDelta=%d) finalAp=%d (apDelta=%d)%n",
          round1.ok(), round1.rejected(), round1.busy(), round1.errors(), stonesLeft,
          finalSp, spDelta, finalAp, apDelta);

      requireEq(1, round1.ok(), "Scenario B r1 ok");
      requireEq(THREADS - 1, round1.rejected(), "Scenario B r1 rejected");
      requireEq(0, round1.busy(), "Scenario B r1 busy");
      requireEq(0, round1.errors(), "Scenario B r1 errors");
      requireEq(INITIAL_STONES - 1, stonesLeft, "Scenario B r1 stonesLeft");
      requireEq(LEGAL_SP_CAP, finalSp, "Scenario B r1 finalSp");
      requireEq(LEGAL_AP_CAP, finalAp, "Scenario B r1 finalAp");
      verifyDualConservation(db, LEGAL_SP_CAP, LEGAL_AP_CAP, "Scenario B round1 post-reset");

      // 第 2 轮：学技 lv2（4 SP + 10 AP），再次 32 线程并发洗点
      learnAwakenSkillGuarded(db, 2);
      assertBalance(db, 16, 0, 1, INITIAL_STONES - 1, "Scenario B round2 post-learn");
      verifyDualConservation(db, LEGAL_SP_CAP, LEGAL_AP_CAP, "Scenario B round2 post-learn");

      RaceSummary round2 = runConcurrentReset(db, true, LEGAL_AP_CAP);
      requireEq(1, round2.ok(), "Scenario B r2 ok");
      requireEq(THREADS - 1, round2.rejected(), "Scenario B r2 rejected");
      requireEq(0, round2.busy(), "Scenario B r2 busy");
      requireEq(INITIAL_STONES - 2, readStoneCount(db), "Scenario B r2 stonesLeft");
      verifyDualConservation(db, LEGAL_SP_CAP, LEGAL_AP_CAP, "Scenario B round2 post-reset");

      // 第 3 轮：模拟胶囊上线前历史存量学技（无 l089_skill_ap_spending 记录），验证 Skill 静态表反算兜底
      learnAwakenSkillUnwired(db, 1);
      verifyDualConservation(db, LEGAL_SP_CAP, LEGAL_AP_CAP, "Scenario B legacy post-learn");
      RaceSummary round3 = runConcurrentReset(db, true, LEGAL_AP_CAP);
      requireEq(1, round3.ok(), "Scenario B legacy ok");
      requireEq(THREADS - 1, round3.rejected(), "Scenario B legacy rejected");
      requireEq(INITIAL_STONES - 3, readStoneCount(db), "Scenario B legacy stonesLeft");
      verifyDualConservation(db, LEGAL_SP_CAP, LEGAL_AP_CAP, "Scenario B legacy post-reset");
      System.out.println(
          "[Scenario B - Multi-Round & Legacy Fallback] round2=PASS legacyFallback=PASS "
              + "available+spent==legalCap verified across all rounds");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  /** 场景 C：重复同游标重放、空消费并发重放、篡改守恒失衡回滚、以及转职触发器对齐验证。 */
  private static void runScenarioCReplayRollbackAndPromotion() throws Exception {
    Path tempDir = Files.createTempDirectory("l089-scenario-c-");
    try (Database db = openFixtureDb(tempDir)) {
      // C1: 先学技并洗点一次，然后尝试重放相同 (prev, new) 游标，断言拒绝且不二次返还
      learnAwakenSkillGuarded(db, 1);
      RaceSummary firstReset = runConcurrentReset(db, true, LEGAL_AP_CAP);
      requireEq(1, firstReset.ok(), "Scenario C1 first reset ok");

      long currentWatermark = readResetWatermark(db);
      boolean replayRejected = false;
      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        L089_AwakeningPointConservationGuard.refundAndVerifyInReset(
            conn, CHARACTER_ID, 0L, currentWatermark, LEGAL_AP_CAP);
        tx.commit();
      } catch (IllegalArgumentException expected) {
        replayRejected = true;
      }
      requireTrue(replayRejected, "Scenario C1 duplicate cursor replay must be rejected");
      requireEq(LEGAL_AP_CAP, AwakeningProgressionDao.read(db, CHARACTER_ID).awakeningPoints(),
          "Scenario C1 AP unchanged after replay");

      // C2: 空消费状态 32 线程并发洗点，必须全部拒绝且洗点石不扣减
      int stonesBeforeEmpty = readStoneCount(db);
      RaceSummary emptyRace = runConcurrentReset(db, true, LEGAL_AP_CAP);
      requireEq(0, emptyRace.ok(), "Scenario C2 empty reset ok==0");
      requireEq(THREADS, emptyRace.rejected(), "Scenario C2 empty reset rejected==32");
      requireEq(stonesBeforeEmpty, readStoneCount(db), "Scenario C2 stones unchanged");

      // C3: 篡改 AP 余额触发守恒失衡，验证整笔 WriteTxn 原子回滚（洗点石、技能、SP、AP、游标均不变）
      learnAwakenSkillGuarded(db, 1);
      int stonesBeforeTamper = readStoneCount(db);
      long watermarkBeforeTamper = readResetWatermark(db);
      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        AwakeningProgressionDao.setAwakeningPoints(conn, CHARACTER_ID, 7);
        tx.commit();
      }
      boolean conservationFailed = false;
      try {
        executeSingleGuardedReset(db, LEGAL_AP_CAP);
      } catch (IllegalStateException expected) {
        conservationFailed = true;
      }
      requireTrue(conservationFailed, "Scenario C3 tampered AP must fail conservation check");
      requireEq(stonesBeforeTamper, readStoneCount(db), "Scenario C3 stone rollback");
      requireEq(1, countLearnedSkills(db), "Scenario C3 skill rollback");
      requireEq(18, readSp(db), "Scenario C3 SP rollback");
      requireEq(7, AwakeningProgressionDao.read(db, CHARACTER_ID).awakeningPoints(),
          "Scenario C3 AP rollback");
      requireEq(watermarkBeforeTamper, readResetWatermark(db), "Scenario C3 cursor rollback");

      // 恢复篡改前的合法 AP=5 并验证 C4 转职路径与 skill_reset_on_promotion 触发器游标对齐
      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        AwakeningProgressionDao.setAwakeningPoints(conn, CHARACTER_ID, 5);
        tx.commit();
      }
      verifyPromotionRefundAndTriggerAlignment(db);
      System.out.println(
          "[Scenario C - Replay, Rollback & Promotion] duplicateCursor=REJECTED "
              + "emptyReplay=REJECTED tamperRollback=ATOMIC promotionAlign=PASS");
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static void verifyPromotionRefundAndTriggerAlignment(Database db) throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      L089_AwakeningPointConservationGuard.RefundReceipt receipt =
          L089_AwakeningPointConservationGuard.refundAndVerifyInPromotion(
              conn, CHARACTER_ID, LEGAL_AP_CAP);
      requireEq(SKILL_AP_COST, receipt.apRefunded(), "Scenario C4 promotion apRefunded");
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO character_class_change(character_id, old_class, new_class) VALUES(?,1,2)")) {
        ps.setLong(1, CHARACTER_ID);
        ps.executeUpdate();
      }
      tx.commit();
    }
    requireEq(LEGAL_AP_CAP, AwakeningProgressionDao.read(db, CHARACTER_ID).awakeningPoints(),
        "Scenario C4 AP after promotion");

    // 再次调用转职返还应为 0（不重复返还）
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      L089_AwakeningPointConservationGuard.RefundReceipt second =
          L089_AwakeningPointConservationGuard.refundAndVerifyInPromotion(
              conn, CHARACTER_ID, LEGAL_AP_CAP);
      requireEq(0, second.apRefunded(), "Scenario C4 second promotion apRefunded==0");
      tx.commit();
    }
    requireEq(LEGAL_AP_CAP, AwakeningProgressionDao.read(db, CHARACTER_ID).awakeningPoints(),
        "Scenario C4 AP no double refund");
  }

  private static RaceSummary runConcurrentReset(Database db, boolean guarded, Integer legalApCap)
      throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    AtomicInteger ok = new AtomicInteger();
    AtomicInteger rejected = new AtomicInteger();
    AtomicInteger busy = new AtomicInteger();
    AtomicInteger errors = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>(THREADS);
    try {
      for (int i = 0; i < THREADS; i++) {
        futures.add(pool.submit(() -> {
          try {
            barrier.await();
            if (guarded) {
              executeSingleGuardedReset(db, legalApCap);
            } else {
              executeSingleUnwiredReset(db);
            }
            ok.incrementAndGet();
          } catch (IllegalArgumentException expectedReject) {
            rejected.incrementAndGet();
          } catch (Exception failure) {
            if (isSqliteBusy(failure)) {
              busy.incrementAndGet();
            } else {
              errors.incrementAndGet();
              failure.printStackTrace(System.err);
            }
          }
        }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    return new RaceSummary(ok.get(), rejected.get(), busy.get(), errors.get());
  }

  private static void executeSingleUnwiredReset(Database db) throws Exception {
    Session session = newSession();
    ConsumableUseCodec.Request req = new ConsumableUseCodec.Request(RESET_TAB, RESET_SLOT);
    Method applyIfReset = reflectApplyIfReset();
    try (Connection conn = db.open()) {
      try {
        Object result = applyIfReset.invoke(null, conn, session, req);
        if (result == null) {
          throw new IllegalArgumentException("No reset stone");
        }
      } catch (InvocationTargetException wrapped) {
        rethrowCause(wrapped);
      }
    }
  }

  private static void executeSingleGuardedReset(Database db, Integer legalApCap) throws Exception {
    Session session = newSession();
    ConsumableUseCodec.Request req = new ConsumableUseCodec.Request(RESET_TAB, RESET_SLOT);
    String inputSql = reflectSkillResetInputSql();
    Method resetMethod = reflectResetMethod();
    try (Connection conn = db.open();
        PreparedStatement item = conn.prepareStatement(inputSql)) {
      item.setLong(1, CHARACTER_ID);
      item.setInt(2, req.tab());
      item.setInt(3, req.slot());
      try (WriteTxn tx = new WriteTxn(conn)) {
        long prevWatermark =
            L089_AwakeningPointConservationGuard.readResetWatermark(conn, CHARACTER_ID);
        try {
          resetMethod.invoke(null, conn, item, session, req);
        } catch (InvocationTargetException wrapped) {
          rethrowCause(wrapped);
        }
        long newWatermark =
            L089_AwakeningPointConservationGuard.readResetWatermark(conn, CHARACTER_ID);
        L089_AwakeningPointConservationGuard.refundAndVerifyInReset(
            conn, CHARACTER_ID, prevWatermark, newWatermark, legalApCap);
        tx.commit();
      }
    }
  }

  private static void learnAwakenSkillUnwired(Database db, int targetLevel) {
    SkillLearningDao dao = new SkillLearningDao(db);
    SkillActionCodec.Request request = new SkillActionCodec.Request(
        0, List.of(new SkillActionCodec.Target(SkillInstanceDao.hash(AWAKEN_SKILL), targetLevel, 0)));
    dao.learn(CHARACTER_ID, request);
  }

  private static void learnAwakenSkillGuarded(Database db, int targetLevel) throws Exception {
    Method learnInTx = reflectLearnInTransaction();
    SkillActionCodec.Request request = new SkillActionCodec.Request(
        0, List.of(new SkillActionCodec.Target(SkillInstanceDao.hash(AWAKEN_SKILL), targetLevel, 0)));
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      Map<String, Integer> known = readKnownSkills(conn);
      int prevLevel = known.getOrDefault(AWAKEN_SKILL, 0);
      int spentAp = (targetLevel - prevLevel) * SKILL_AP_COST;
      try {
        learnInTx.invoke(null, conn, CHARACTER_ID, request);
      } catch (InvocationTargetException wrapped) {
        rethrowCause(wrapped);
      }
      Map<String, Integer> requested = new LinkedHashMap<>();
      requested.put(AWAKEN_SKILL, targetLevel);
      L089_AwakeningPointConservationGuard.recordAwakeningSpend(
          conn, CHARACTER_ID, requested, known, spentAp);
      tx.commit();
    }
  }

  private static void verifyDualConservation(Database db, int spCap, int apCap, String label)
      throws Exception {
    try (Connection conn = db.open()) {
      int availableSp = CharacterProgressionDao.state(conn, CHARACTER_ID).skillPoints();
      int spentSp = readActiveSpentSp(conn);
      int availableAp = AwakeningProgressionDao.read(conn, CHARACTER_ID).awakeningPoints();
      int spentAp = L089_AwakeningPointConservationGuard.computeActiveSpentAp(conn, CHARACTER_ID);
      requireEq(spCap, availableSp + spentSp, label + " SP conservation");
      requireEq(apCap, availableAp + spentAp, label + " AP conservation");
    }
  }

  private static void assertBalance(
      Database db, int expectedSp, int expectedAp, int expectedSkills, int expectedStones,
      String label) throws Exception {
    requireEq(expectedSp, readSp(db), label + " SP");
    requireEq(expectedAp, AwakeningProgressionDao.read(db, CHARACTER_ID).awakeningPoints(),
        label + " AP");
    requireEq(expectedSkills, countLearnedSkills(db), label + " skills");
    requireEq(expectedStones, readStoneCount(db), label + " stones");
  }

  private static Database openFixtureDb(Path tempDir) throws Exception {
    Path dbFile = tempDir.resolve("l089_race.db");
    Database db = new Database(dbFile.toString());
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      createSchema(st);
      seedData(st);
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      AwakeningProgressionDao.setAwakened(conn, CHARACTER_ID, true);
      AwakeningProgressionDao.setAwakeningPoints(conn, CHARACTER_ID, LEGAL_AP_CAP);
      tx.commit();
    }
    return db;
  }

  private static void createSchema(Statement st) throws SQLException {
    st.execute("CREATE TABLE game_character("
        + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, class_id INTEGER, "
        + "level INTEGER, exp INTEGER)");
    st.execute("CREATE TABLE ClassInfo("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, ActionListId TEXT, "
        + "IsCreateableClass TEXT)");
    st.execute("CREATE TABLE character_progression("
        + "character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL, "
        + "updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    st.execute("CREATE TABLE Skill("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, "
        + "SkillDetailInfo_MaxLevel INTEGER, SkillDetailInfo_MinLevelToLearn INTEGER, "
        + "SkillDetailInfo_LearnInterval INTEGER, SkillDetailInfo_LimitedLevel INTEGER, "
        + "SkillDetailInfo_SpToLearn INTEGER, IncompatibleSkills TEXT, BeAwakenToLearn TEXT, "
        + "IsAwakeningSkill TEXT, IsDeadlySkill TEXT, IsOvercome TEXT, "
        + "SkillDetailInfo_AwakeningPointToLearn INTEGER, "
        + "SkillDetailInfo_TierAttackPowerToLearn INTEGER, IsCatalapisSkill TEXT, "
        + "SkillType TEXT, SkillDetailInfo_AutoLearnSkillLevel INTEGER, UseEventOptionInPvp TEXT)");
    st.execute("CREATE TABLE OverrideSkillInfo("
        + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, "
        + "SkillLevelRange TEXT, SpToLearn TEXT)");
    st.execute("CREATE TABLE PrecedingSkill("
        + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, "
        + "SkillId TEXT, Level INTEGER)");
    st.execute("CREATE TABLE EventOptionInfo("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, _parent_table TEXT, _parent_row_id TEXT, "
        + "SkillLevelRange TEXT, EventOptionIds TEXT)");
    st.execute("CREATE TABLE character_protocol_skill("
        + "oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
        + "skill_id TEXT NOT NULL, bonus_point INTEGER DEFAULT 0, bonus_cooldown REAL DEFAULT 0, "
        + "catalapis_consume_count INTEGER DEFAULT 0, overclock_point INTEGER DEFAULT 0, "
        + "UNIQUE(character_id, skill_id))");
    st.execute("CREATE TABLE character_skill_event("
        + "serial INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
        + "skill_id TEXT NOT NULL, event_id TEXT NOT NULL, UNIQUE(character_id, skill_id, event_id))");
    st.execute("CREATE TABLE character_skill("
        + "character_id INTEGER NOT NULL, skill_id TEXT NOT NULL, level INTEGER NOT NULL, "
        + "source TEXT, slot_order INTEGER, created_at TEXT DEFAULT CURRENT_TIMESTAMP, "
        + "updated_at TEXT DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, skill_id))");
    st.execute("CREATE TABLE character_skill_spending("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
        + "skill_id TEXT NOT NULL, old_level INTEGER NOT NULL, new_level INTEGER NOT NULL, "
        + "sp_cost INTEGER NOT NULL, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    st.execute("CREATE TABLE character_skill_reset_mark("
        + "character_id INTEGER PRIMARY KEY, last_id INTEGER NOT NULL)");
    st.execute("CREATE TABLE character_class_change("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
        + "old_class INTEGER NOT NULL, new_class INTEGER NOT NULL, "
        + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    st.execute("CREATE TRIGGER skill_reset_on_promotion AFTER INSERT ON character_class_change "
        + "BEGIN INSERT INTO character_skill_reset_mark "
        + "SELECT NEW.character_id, coalesce(max(id),0) FROM character_skill_spending "
        + "WHERE character_id=NEW.character_id "
        + "ON CONFLICT(character_id) DO UPDATE SET last_id=excluded.last_id; END");
    st.execute("CREATE TABLE skill_level_growth_rule(skill_id TEXT PRIMARY KEY, enabled INTEGER)");
    st.execute("CREATE TABLE character_skill_growth_event("
        + "character_id INTEGER, skill_id TEXT, old_level INTEGER, new_level INTEGER)");
    st.execute("CREATE TABLE ItemInfo("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, UsableInfo_UseEffect TEXT)");
    st.execute("CREATE TABLE inventory_tab_map("
        + "tab_value INTEGER PRIMARY KEY, code TEXT NOT NULL, scope TEXT NOT NULL)");
    st.execute("CREATE TABLE consumable_item_definition(item_id TEXT PRIMARY KEY, definition_xml TEXT)");
    st.execute("CREATE TABLE character_inventory("
        + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, tab INTEGER NOT NULL, "
        + "slot_index INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT NOT NULL, "
        + "stack_count INTEGER NOT NULL, option_choice TEXT DEFAULT '', equipped INTEGER DEFAULT 0, "
        + "expire_time TEXT DEFAULT '0')");
    st.execute("CREATE TABLE character_inventory_expansion("
        + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
    st.execute("CREATE TABLE InventoryExtendLevelInfo("
        + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
  }

  private static void seedData(Statement st) throws SQLException {
    st.execute("INSERT INTO ClassInfo VALUES(1, 'Bzk', '1', 'Bzk', 'true')");
    st.execute("INSERT INTO game_character VALUES(1001, 1, 'L089Tester', 1, 70, 0)");
    st.execute("INSERT INTO character_progression(character_id, skill_points) VALUES(1001, 20)");
    st.execute("INSERT INTO Skill VALUES("
        + "1, 'BzkAwaken', 'Bzk', 'Bzk', 5, 1, 1, 0, 2, '', 'true', 'true', 'false', 'false', "
        + "5, 0, 'false', 'ACTIVE', 0, 'false')");
    st.execute("INSERT INTO inventory_tab_map VALUES(2, 'CONSUMABLE', 'ROLE')");
    st.execute("INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml', 1, 32, 0)");
    st.execute("INSERT INTO ItemInfo VALUES(101, 'Item_ResetSkill', 'CONSUMABLE', 'RESET_SKILLS')");
    String xml = "<Item><UsableInfo>"
        + "<UseEffect value=\"RESET_SKILLS\"/>"
        + "<Params/><PlayerInfoStates/><DailyUseCountLimit/>"
        + "<CooldownCategory value=\"NONE\"/>"
        + "<CanUseInVillage value=\"true\"/>"
        + "<LimitLevel value=\"(0,0)\"/>"
        + "</UsableInfo></Item>";
    st.execute("INSERT INTO consumable_item_definition VALUES('Item_ResetSkill', '" + xml + "')");
    st.execute("INSERT INTO character_inventory VALUES("
        + "5001, 1001, 2, 0, 101, 'Item_ResetSkill', 5, '', 0, '0')");
  }

  private static Session newSession() {
    Session s = new Session("l089-session", null, Stage.GAME);
    s.characterId((int) CHARACTER_ID);
    s.combatPlayerHp(100.0);
    return s;
  }

  private static Method reflectApplyIfReset() throws Exception {
    Class<?> cls = Class.forName("org.jfzr.feature.SkillResetSync");
    Method m = cls.getDeclaredMethod(
        "applyIfReset", Connection.class, Session.class, ConsumableUseCodec.Request.class);
    m.setAccessible(true);
    return m;
  }

  private static Method reflectResetMethod() throws Exception {
    Class<?> cls = Class.forName("org.jfzr.feature.SkillResetSync");
    Method m = cls.getDeclaredMethod(
        "reset", Connection.class, PreparedStatement.class, Session.class,
        ConsumableUseCodec.Request.class);
    m.setAccessible(true);
    return m;
  }

  private static String reflectSkillResetInputSql() throws Exception {
    Class<?> cls = Class.forName("org.jfzr.feature.SkillResetSync");
    Field f = cls.getDeclaredField("INPUT");
    f.setAccessible(true);
    return (String) f.get(null);
  }

  private static Method reflectLearnInTransaction() throws Exception {
    Method m = SkillLearningDao.class.getDeclaredMethod(
        "learnInTransaction", Connection.class, long.class, SkillActionCodec.Request.class);
    m.setAccessible(true);
    return m;
  }

  private static void rethrowCause(InvocationTargetException wrapped) throws Exception {
    Throwable cause = wrapped.getCause();
    if (cause instanceof Exception ex) {
      throw ex;
    }
    if (cause instanceof Error err) {
      throw err;
    }
    throw wrapped;
  }

  private static boolean isSqliteBusy(Throwable t) {
    for (Throwable cur = t; cur != null; cur = cur.getCause()) {
      String msg = cur.getMessage();
      if (msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"))) {
        return true;
      }
    }
    return false;
  }

  private static int readSp(Database db) throws Exception {
    try (Connection conn = db.open()) {
      return CharacterProgressionDao.state(conn, CHARACTER_ID).skillPoints();
    }
  }

  private static int readActiveSpentSp(Connection conn) throws SQLException {
    String sql = "SELECT COALESCE(SUM(sp_cost),0) FROM character_skill_spending "
        + "WHERE character_id=? AND id>COALESCE("
        + "(SELECT last_id FROM character_skill_reset_mark WHERE character_id=?),0)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, CHARACTER_ID);
      ps.setLong(2, CHARACTER_ID);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static long readResetWatermark(Database db) throws SQLException {
    try (Connection conn = db.open()) {
      return L089_AwakeningPointConservationGuard.readResetWatermark(conn, CHARACTER_ID);
    }
  }

  private static int countLearnedSkills(Database db) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM character_skill WHERE character_id=?")) {
      ps.setLong(1, CHARACTER_ID);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static Map<String, Integer> readKnownSkills(Connection conn) throws SQLException {
    Map<String, Integer> map = new LinkedHashMap<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT skill_id, level FROM character_skill WHERE character_id=?")) {
      ps.setLong(1, CHARACTER_ID);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          map.put(rows.getString(1), rows.getInt(2));
        }
      }
    }
    return map;
  }

  private static int readStoneCount(Database db) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=?")) {
      ps.setLong(1, CHARACTER_ID);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static void requireEq(long expected, long actual, String label) {
    if (expected != actual) {
      throw new AssertionError(label + ": expected=" + expected + ", actual=" + actual);
    }
  }

  private static void requireTrue(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError(label + ": expected true");
    }
  }

  private static void deleteRecursive(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort cleanup of temp SQLite WAL/SHM files.
        }
      });
    }
  }
}
