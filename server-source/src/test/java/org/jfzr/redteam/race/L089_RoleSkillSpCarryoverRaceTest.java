/* 【模块职责】32 线程并发压测套件，验证转职 RoleSkill_% 付费流水结转、SP 守恒及协议技能表孤儿清理。
 * 【上游入口与下游输出】直接通过 JDK 21 main 运行；在临时 SQLite 库中驱动 CharacterPromotionDao、SkillLearningDao、SkillResetSync 与 L089_RoleSkillSpCarryoverGuard。
 * 【线程模型与不变量】32 线程 CyclicBarrier 并发竞争洗点石与转职事务；校验 spDrift==0、orphanProtocolSkills==0、无双退及异常完整回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止改动任何存量类可见性，保持受控反射与临时目录自动清理。
 */

package org.jfzr.redteam.race;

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
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.data.SkillGrowthMigration;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.data.dao.SkillLearningDao;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.protocol.SkillActionCodec;
import org.jfzr.redteam.guards.L089_RoleSkillSpCarryoverGuard;
import org.jfzr.redteam.guards.L089_RoleSkillSpCarryoverGuard.CarryoverResult;
import org.jfzr.redteam.guards.L089_RoleSkillSpCarryoverGuard.CarryoverRow;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Live 32-thread race and functional test suite for {@link L089_RoleSkillSpCarryoverGuard}.
 */
public final class L089_RoleSkillSpCarryoverRaceTest {
  private static final int THREADS = 32;
  private static final long CHARACTER_ID = 2001L;
  private static final int LEGAL_SP_CAP = 20;
  private static final int INITIAL_STONES = 5;
  private static final int RESET_TAB = 2;
  private static final int RESET_SLOT = 0;

  private record RaceSummary(int ok, int rejected, int busy, int errors) {}

  private L089_RoleSkillSpCarryoverRaceTest() {}

  public static void main(String[] args) throws Exception {
    System.out.println("=== L089 RoleSkill SP Carryover & Protocol Orphan Purge Race Suite ===");
    runBaselineUnwiredReproduction();
    runScenarioADirectResetAfterPromotion();
    runScenarioBUpgradeAnd32ThreadConcurrentReset();
    runScenarioCDoublePromotionCarryover();
    runScenarioDNoOpAndRollbackNegativeControls();
    runScenarioEMixed32ThreadPromoAndResetRace();
    System.out.println("ALL L089 ROLESKILL CARRYOVER SCENARIOS PASSED.");
  }

  /** 基线复现：未接入防御胶囊时，转职吞没 RoleSkill_Dash 3 SP 且残留 WarStrike 协议表孤儿行。 */
  private static void runBaselineUnwiredReproduction() throws Exception {
    Path tempDir = Files.createTempDirectory("l089-roleskill-baseline-");
    try (Database db = openFixtureDb(tempDir)) {
      learnSkill(db, "WarStrike", 1);
      learnSkill(db, "RoleSkill_Dash", 1);
      touchProtocolSkills(db, "WarStrike", "RoleSkill_Dash");
      requireEq(12, readSp(db), "Baseline pre-promotion SP");

      promote(db, "Q_PROMO_BZK", false);
      int spAfterPromo = readSp(db);
      int orphanWarStrike = countProtocolSkill(db, "WarStrike");
      requireEq(17, spAfterPromo, "Baseline post-promotion SP");
      requireEq(1, orphanWarStrike, "Baseline orphanProtocolWarStrike");

      boolean directResetRejected = false;
      try {
        executeSingleReset(db);
      } catch (IllegalArgumentException expected) {
        directResetRejected =
            expected.getMessage() != null && expected.getMessage().contains("No purchased levels");
      }
      requireTrue(directResetRejected, "Baseline direct reset must fail with No purchased levels");
      System.out.printf(
          "[Baseline Unwired] spAfterPromo=%d orphanProtocolWarStrike=%d directResetBlocked=%s%n",
          spAfterPromo, orphanWarStrike, directResetRejected);
    } finally {
      deleteRecursive(tempDir);
    }
  }

  /** 场景 A：转职前学 WarStrike(5 SP) + RoleSkill_Dash(3 SP)，带胶囊转职后直接洗点，SP 精确恢复至 20。 */
  private static void runScenarioADirectResetAfterPromotion() throws Exception {
    Path tempDir = Files.createTempDirectory("l089-roleskill-scenario-a-");
    try (Database db = openFixtureDb(tempDir)) {
      learnSkill(db, "WarStrike", 1);
      learnSkill(db, "RoleSkill_Dash", 1);
      touchProtocolSkills(db, "WarStrike", "RoleSkill_Dash");
      requireEq(12, readSp(db), "Scenario A pre-promotion SP");

      CarryoverResult carryover = promote(db, "Q_PROMO_BZK", true);
      requireEq(1, carryover.carriedRows(), "Scenario A carriedRows");
      requireEq(3, carryover.carriedSp(), "Scenario A carriedSp");
      requireEq(1, carryover.purgedProtocolOrphans(), "Scenario A purgedProtocolOrphans");
      requireEq(17, readSp(db), "Scenario A post-promotion SP");
      requireEq(1, readSkillLevel(db, "RoleSkill_Dash"), "Scenario A RoleSkill_Dash retained");
      requireEq(0, countProtocolSkill(db, "WarStrike"), "Scenario A orphanProtocolWarStrike");
      requireEq(0, countProtocolOrphans(db), "Scenario A total orphanProtocolSkills");
      assertSpConservation(db, "Scenario A post-promotion");

      executeSingleReset(db);
      int finalSp = readSp(db);
      int dashLevel = readSkillLevel(db, "RoleSkill_Dash");
      int spDrift = finalSp - LEGAL_SP_CAP;
      requireEq(LEGAL_SP_CAP, finalSp, "Scenario A post-reset SP");
      requireEq(0, dashLevel, "Scenario A RoleSkill_Dash reset to 0");
      requireEq(0, spDrift, "Scenario A spDrift");
      requireEq(INITIAL_STONES - 1, readStoneCount(db), "Scenario A stone consumed");
      assertSpConservation(db, "Scenario A post-reset");
      System.out.printf(
          "[Scenario A - Direct Reset] sp=%d spDrift=%d dashLevel=%d orphanProtocolWarStrike=%d%n",
          finalSp, spDrift, dashLevel, countProtocolSkill(db, "WarStrike"));
    } finally {
      deleteRecursive(tempDir);
    }
  }

  /** 场景 B：转职后继续升级 RoleSkill_Dash(lv1->lv2, 3 SP)，再 32 线程并发 RESET_SKILLS。 */
  private static void runScenarioBUpgradeAnd32ThreadConcurrentReset() throws Exception {
    Path tempDir = Files.createTempDirectory("l089-roleskill-scenario-b-");
    try (Database db = openFixtureDb(tempDir)) {
      learnSkill(db, "WarStrike", 1);
      learnSkill(db, "RoleSkill_Dash", 1);
      touchProtocolSkills(db, "WarStrike", "RoleSkill_Dash");

      promote(db, "Q_PROMO_BZK", true);
      requireEq(17, readSp(db), "Scenario B post-promotion SP");
      requireEq(0, countProtocolOrphans(db), "Scenario B post-promotion orphans");

      learnSkill(db, "RoleSkill_Dash", 2);
      requireEq(14, readSp(db), "Scenario B post-upgrade SP");
      requireEq(2, readSkillLevel(db, "RoleSkill_Dash"), "Scenario B RoleSkill_Dash lv2");
      assertSpConservation(db, "Scenario B post-upgrade");

      RaceSummary race = runConcurrentReset(db);
      int finalSp = readSp(db);
      int dashLevel = readSkillLevel(db, "RoleSkill_Dash");
      int spDrift = finalSp - LEGAL_SP_CAP;
      requireEq(1, race.ok(), "Scenario B ok");
      requireEq(THREADS - 1, race.rejected(), "Scenario B rejected");
      requireEq(0, race.busy(), "Scenario B busy");
      requireEq(0, race.errors(), "Scenario B errors");
      requireEq(LEGAL_SP_CAP, finalSp, "Scenario B finalSp");
      requireEq(0, spDrift, "Scenario B spDrift");
      requireEq(0, dashLevel, "Scenario B RoleSkill_Dash reset to 0");
      requireEq(INITIAL_STONES - 1, readStoneCount(db), "Scenario B stonesLeft");
      assertSpConservation(db, "Scenario B post-reset");
      System.out.printf(
          "[Scenario B - 32-Thread Upgrade+Reset] ok=%d rejected=%d busy=%d errors=%d "
              + "sp=%d spDrift=%d dashLevel=%d%n",
          race.ok(), race.rejected(), race.busy(), race.errors(), finalSp, spDrift, dashLevel);
    } finally {
      deleteRecursive(tempDir);
    }
  }

  /** 场景 C：连续两次转职/觉醒，RoleSkill_% 多次结转不重复膨胀，且每轮均清零旧职业协议表孤儿。 */
  private static void runScenarioCDoublePromotionCarryover() throws Exception {
    Path tempDir = Files.createTempDirectory("l089-roleskill-scenario-c-");
    try (Database db = openFixtureDb(tempDir)) {
      learnSkill(db, "WarStrike", 1);
      learnSkill(db, "RoleSkill_Dash", 1);
      touchProtocolSkills(db, "WarStrike", "RoleSkill_Dash");

      CarryoverResult first = promote(db, "Q_PROMO_BZK", true);
      requireEq(1, first.carriedRows(), "Scenario C 1st carriedRows");
      requireEq(3, first.carriedSp(), "Scenario C 1st carriedSp");
      requireEq(17, readSp(db), "Scenario C 1st promo SP");

      // 转职后继续学新职业技能 BzkSlash(4 SP) 并升级 RoleSkill_Dash lv1->lv2(3 SP)
      learnSkill(db, "BzkSlash", 1);
      learnSkill(db, "RoleSkill_Dash", 2);
      touchProtocolSkills(db, "BzkSlash", "RoleSkill_Dash");
      requireEq(10, readSp(db), "Scenario C pre-2nd-promo SP");

      CarryoverResult second = promote(db, "Q_PROMO_BZK_EX", true);
      requireEq(2, second.carriedRows(), "Scenario C 2nd carriedRows (0->1, 1->2)");
      requireEq(6, second.carriedSp(), "Scenario C 2nd carriedSp (no inflation)");
      requireEq(14, readSp(db), "Scenario C 2nd promo SP (BzkSlash 4 SP refunded)");
      requireEq(0, countProtocolSkill(db, "BzkSlash"), "Scenario C BzkSlash orphan purged");
      int orphansAfterPromo = countProtocolOrphans(db);
      requireEq(0, orphansAfterPromo, "Scenario C total orphans == 0");
      assertSpConservation(db, "Scenario C post-2nd-promo");

      executeSingleReset(db);
      requireEq(LEGAL_SP_CAP, readSp(db), "Scenario C post-reset SP == 20");
      requireEq(0, readSkillLevel(db, "RoleSkill_Dash"), "Scenario C RoleSkill_Dash == 0");
      assertSpConservation(db, "Scenario C post-reset");
      System.out.printf(
          "[Scenario C - Double Promotion] carriedRows=%d carriedSp=%d finalSp=%d orphansAfterPromo=%d%n",
          second.carriedRows(), second.carriedSp(), readSp(db), orphansAfterPromo);
    } finally {
      deleteRecursive(tempDir);
    }
  }

  /** 场景 D：无 RoleSkill_% 消费的空操作 + 异常回滚阴性对照（重复结转/等级矛盾完整回滚外层事务）。 */
  private static void runScenarioDNoOpAndRollbackNegativeControls() throws Exception {
    // D1: 无 RoleSkill_% 消费，仅学 WarStrike 并转职 -> 结转空操作，但仍清理 protocol 孤儿
    Path noOpDir = Files.createTempDirectory("l089-roleskill-scenario-d1-");
    try (Database db = openFixtureDb(noOpDir)) {
      learnSkill(db, "WarStrike", 1);
      touchProtocolSkills(db, "WarStrike");
      CarryoverResult res = promote(db, "Q_PROMO_BZK", true);
      requireEq(0, res.carriedRows(), "Scenario D1 carriedRows == 0");
      requireEq(0, res.carriedSp(), "Scenario D1 carriedSp == 0");
      requireEq(1, res.purgedProtocolOrphans(), "Scenario D1 still purges WarStrike orphan");
      requireEq(0, countProtocolSkill(db, "WarStrike"), "Scenario D1 WarStrike orphan == 0");
      requireEq(LEGAL_SP_CAP, readSp(db), "Scenario D1 SP == 20");
    } finally {
      deleteRecursive(noOpDir);
    }

    // D2: 结转阶段抛异常（模拟篡改 character_skill.level 与流水末级矛盾 & 重复结转）-> 外层事务完整回滚
    Path rollbackDir = Files.createTempDirectory("l089-roleskill-scenario-d2-");
    try (Database db = openFixtureDb(rollbackDir)) {
      learnSkill(db, "WarStrike", 1);
      learnSkill(db, "RoleSkill_Dash", 1);
      touchProtocolSkills(db, "WarStrike", "RoleSkill_Dash");
      int spendingBefore = countSpendingRows(db);
      int classChangesBefore = countClassChanges(db);

      boolean rollbackTriggered = false;
      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        List<CarryoverRow> snapshot =
            L089_RoleSkillSpCarryoverGuard.snapshotUnsettledRoleSkillSpending(conn, CHARACTER_ID);
        QuestRulesDao.Rule rule = QuestRulesDao.find(conn, "Q_PROMO_BZK");
        CharacterPromotionDao.grant(conn, CHARACTER_ID, rule);
        // 人为制造 character_skill.level 与结转流水末级矛盾，触发守恒异常
        try (PreparedStatement tamper = conn.prepareStatement(
            "UPDATE character_skill SET level=99 WHERE character_id=? AND skill_id='RoleSkill_Dash'")) {
          tamper.setLong(1, CHARACTER_ID);
          tamper.executeUpdate();
        }
        L089_RoleSkillSpCarryoverGuard.carryoverAndPurgeOrphans(conn, CHARACTER_ID, snapshot);
        tx.commit();
      } catch (IllegalStateException expected) {
        rollbackTriggered = true;
      }
      requireTrue(rollbackTriggered, "Scenario D2 mismatch must throw IllegalStateException");
      requireEq(classChangesBefore, countClassChanges(db), "Scenario D2 character_class_change rolled back");
      requireEq(spendingBefore, countSpendingRows(db), "Scenario D2 character_skill_spending rolled back");
      requireEq(1, readCharacterClassId(db), "Scenario D2 class_id still WARRIOR(1)");
      requireEq(12, readSp(db), "Scenario D2 SP still 12");

      // D3: 同一事务内重复调用 carryoverAndPurgeOrphans 必须抛 IllegalStateException 并回滚
      boolean duplicateRejected = false;
      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        List<CarryoverRow> snapshot =
            L089_RoleSkillSpCarryoverGuard.snapshotUnsettledRoleSkillSpending(conn, CHARACTER_ID);
        QuestRulesDao.Rule rule = QuestRulesDao.find(conn, "Q_PROMO_BZK");
        CharacterPromotionDao.grant(conn, CHARACTER_ID, rule);
        L089_RoleSkillSpCarryoverGuard.carryoverAndPurgeOrphans(conn, CHARACTER_ID, snapshot);
        L089_RoleSkillSpCarryoverGuard.carryoverAndPurgeOrphans(conn, CHARACTER_ID, snapshot);
        tx.commit();
      } catch (IllegalStateException expected) {
        duplicateRejected = true;
      }
      requireTrue(duplicateRejected, "Scenario D3 duplicate carryover must throw IllegalStateException");
      requireEq(classChangesBefore, countClassChanges(db), "Scenario D3 class_change rolled back");
      requireEq(spendingBefore, countSpendingRows(db), "Scenario D3 spending rolled back");
      System.out.println(
          "[Scenario D - NoOp & Rollback Controls] noOpOrphanPurged=1 mismatchRollback=ATOMIC "
              + "duplicateCarryoverRollback=ATOMIC");
    } finally {
      deleteRecursive(rollbackDir);
    }
  }

  /** 场景 E：32 线程转职/洗点混战（16 路带胶囊转职 + 16 路洗点石并发竞争），零双退、零负 SP、零孤儿残留。 */
  private static void runScenarioEMixed32ThreadPromoAndResetRace() throws Exception {
    Path tempDir = Files.createTempDirectory("l089-roleskill-scenario-e-");
    try (Database db = openFixtureDb(tempDir)) {
      learnSkill(db, "WarStrike", 1);
      learnSkill(db, "RoleSkill_Dash", 1);
      touchProtocolSkills(db, "WarStrike", "RoleSkill_Dash");

      ExecutorService pool = Executors.newFixedThreadPool(THREADS);
      CyclicBarrier barrier = new CyclicBarrier(THREADS);
      AtomicInteger promoOk = new AtomicInteger();
      AtomicInteger resetOk = new AtomicInteger();
      AtomicInteger rejected = new AtomicInteger();
      AtomicInteger busy = new AtomicInteger();
      AtomicInteger errors = new AtomicInteger();
      List<Future<?>> futures = new ArrayList<>(THREADS);
      try {
        for (int i = 0; i < THREADS; i++) {
          final boolean isPromo = (i % 2 == 0);
          futures.add(pool.submit(() -> {
            try {
              barrier.await();
              if (isPromo) {
                promote(db, "Q_PROMO_BZK", true);
                promoOk.incrementAndGet();
              } else {
                executeSingleReset(db);
                resetOk.incrementAndGet();
              }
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

      int finalSp = readSp(db);
      requireEq(1, promoOk.get(), "Scenario E exactly 1 promotion succeeds");
      requireEq(1, resetOk.get(), "Scenario E exactly 1 reset succeeds");
      requireEq(THREADS - 2, rejected.get(), "Scenario E remaining 30 rejected");
      requireEq(0, busy.get(), "Scenario E zero SQLITE_BUSY");
      requireEq(0, errors.get(), "Scenario E zero unexpected errors");
      requireEq(4, readCharacterClassId(db), "Scenario E promoted to BERSERKER(4)");
      requireEq(LEGAL_SP_CAP, finalSp, "Scenario E finalSp == 20 (zero double refund / negative SP)");
      requireEq(0, readSkillLevel(db, "RoleSkill_Dash"), "Scenario E RoleSkill_Dash == 0");
      requireEq(0, countProtocolSkill(db, "WarStrike"), "Scenario E orphanProtocolWarStrike == 0");
      assertSpConservation(db, "Scenario E post-mixed-race");
      System.out.printf(
          "[Scenario E - 32-Thread Mixed Promo+Reset] promoOk=%d resetOk=%d rejected=%d "
              + "busy=%d errors=%d finalSp=%d spDrift=%d orphanProtocolWarStrike=%d%n",
          promoOk.get(), resetOk.get(), rejected.get(), busy.get(), errors.get(),
          finalSp, finalSp - LEGAL_SP_CAP, countProtocolSkill(db, "WarStrike"));
    } finally {
      deleteRecursive(tempDir);
    }
  }

  private static CarryoverResult promote(Database db, String questId, boolean guarded)
      throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      List<CarryoverRow> snapshot = guarded
          ? L089_RoleSkillSpCarryoverGuard.snapshotUnsettledRoleSkillSpending(conn, CHARACTER_ID)
          : List.of();
      QuestRulesDao.Rule rule = QuestRulesDao.find(conn, questId);
      CharacterPromotionDao.grant(conn, CHARACTER_ID, rule);
      CarryoverResult result = guarded
          ? L089_RoleSkillSpCarryoverGuard.carryoverAndPurgeOrphans(conn, CHARACTER_ID, snapshot)
          : null;
      tx.commit();
      return result;
    }
  }

  private static void learnSkill(Database db, String skillId, int targetLevel) {
    SkillLearningDao dao = new SkillLearningDao(db);
    SkillActionCodec.Request request = new SkillActionCodec.Request(
        0, List.of(new SkillActionCodec.Target(SkillInstanceDao.hash(skillId), targetLevel, 0)));
    dao.learn(CHARACTER_ID, request);
  }

  private static void touchProtocolSkills(Database db, String... skillIds) throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      for (String skillId : skillIds) {
        int level = Math.max(1, readSkillLevelOnConn(conn, skillId));
        SkillInstanceDao.value(conn, CHARACTER_ID, skillId, level);
      }
      tx.commit();
    }
  }

  private static RaceSummary runConcurrentReset(Database db) throws Exception {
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
            executeSingleReset(db);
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

  private static void executeSingleReset(Database db) throws Exception {
    Session session = new Session("l089-roleskill-session", null, Stage.GAME);
    session.characterId((int) CHARACTER_ID);
    session.villageEntry(true);
    session.combatPlayerHp(100.0);
    ConsumableUseCodec.Request req = new ConsumableUseCodec.Request(RESET_TAB, RESET_SLOT);
    Method applyIfReset = reflectApplyIfReset();
    try (Connection conn = db.open()) {
      try {
        Object result = applyIfReset.invoke(null, conn, session, req);
        if (result == null) {
          throw new IllegalArgumentException("No reset stone");
        }
      } catch (InvocationTargetException wrapped) {
        Throwable cause = wrapped.getCause();
        if (cause instanceof Exception ex) {
          throw ex;
        }
        if (cause instanceof Error err) {
          throw err;
        }
        throw wrapped;
      }
    }
  }

  private static Method reflectApplyIfReset() throws Exception {
    Class<?> cls = Class.forName("org.jfzr.feature.SkillResetSync");
    Method m = cls.getDeclaredMethod(
        "applyIfReset", Connection.class, Session.class, ConsumableUseCodec.Request.class);
    m.setAccessible(true);
    return m;
  }

  private static Database openFixtureDb(Path tempDir) throws Exception {
    Path dbFile = tempDir.resolve("l089_roleskill_race.db");
    Database db = new Database(dbFile.toString());
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      createSchema(st);
      seedData(st);
    }
    SkillGrowthMigration.apply(db);
    return db;
  }

  private static void createSchema(Statement st) throws SQLException {
    st.execute("CREATE TABLE game_character("
        + "id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, class_id INTEGER, "
        + "level INTEGER, exp INTEGER, updated_at TEXT)");
    st.execute("CREATE TABLE ClassInfo("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, ActionListId TEXT, "
        + "IsCreateableClass TEXT, DefaultSkills TEXT)");
    st.execute("CREATE TABLE character_progression("
        + "character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL, "
        + "updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    st.execute("CREATE TABLE SkillPointInfo(row_id INTEGER PRIMARY KEY, Id TEXT)");
    st.execute("CREATE TABLE SkillPointPerLevelInfo("
        + "row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, "
        + "LevelRange TEXT, GainSkillPoint INTEGER)");
    st.execute("CREATE TABLE Skill("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, Name_cn TEXT, OwnerClassType TEXT, "
        + "UsableClassTypeList TEXT, "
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
        + "quest_id TEXT, old_class TEXT NOT NULL, new_class TEXT NOT NULL, "
        + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    st.execute("CREATE TRIGGER skill_reset_on_promotion AFTER INSERT ON character_class_change "
        + "BEGIN INSERT INTO character_skill_reset_mark "
        + "SELECT NEW.character_id, coalesce(max(id),0) FROM character_skill_spending "
        + "WHERE character_id=NEW.character_id "
        + "ON CONFLICT(character_id) DO UPDATE SET last_id=excluded.last_id; END");
    st.execute("CREATE TABLE character_item_quick_slot("
        + "character_id INTEGER NOT NULL, skill_tab INTEGER NOT NULL DEFAULT 0, "
        + "slot INTEGER NOT NULL, item_id TEXT NOT NULL, "
        + "PRIMARY KEY(character_id, skill_tab, slot))");
    st.execute("CREATE TABLE promotion_default_quick_slot("
        + "class_id TEXT NOT NULL, slot INTEGER NOT NULL, skill_id TEXT NOT NULL, "
        + "source TEXT NOT NULL, PRIMARY KEY(class_id, slot))");
    st.execute("CREATE TABLE character_promotion_skill_backup("
        + "character_id INTEGER, quest_id TEXT, skill_id TEXT, level INTEGER, "
        + "source TEXT, slot_order INTEGER)");
    st.execute("CREATE TABLE character_promotion_sp_backup("
        + "character_id INTEGER, quest_id TEXT, before_sp INTEGER, after_sp INTEGER)");
    st.execute("CREATE TABLE quest_rule_definition("
        + "quest_id TEXT PRIMARY KEY, category TEXT, level INTEGER, definition_xml TEXT)");
    st.execute("CREATE TABLE character_quest("
        + "character_id INTEGER, quest_id TEXT, state TEXT)");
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
    st.execute("INSERT INTO SkillPointInfo VALUES(1,'WARRIOR'),(2,'BERSERKER'),(3,'BERSERKER_EX')");
    st.execute("INSERT INTO SkillPointPerLevelInfo VALUES"
        + "(1,'SkillPointInfo','1','(2,70)',1),"
        + "(2,'SkillPointInfo','2','(2,70)',1),"
        + "(3,'SkillPointInfo','3','(2,70)',1)");
    st.execute("INSERT INTO ClassInfo VALUES"
        + "(1,'WARRIOR','1','WARRIOR','true',''),"
        + "(2,'BERSERKER','4','WARRIOR','false','BzkDefault'),"
        + "(3,'BERSERKER_EX','14','WARRIOR','false','BzkExDefault')");
    st.execute("INSERT INTO game_character VALUES(2001, 1, 'L089RoleSkillTester', 1, 15, 0, '')");
    st.execute("INSERT INTO character_progression(character_id, skill_points) VALUES(2001, 20)");
    st.execute("INSERT INTO Skill VALUES"
        + "(1,'WarStrike','战士重斩','WARRIOR','WARRIOR',5,1,1,0,5,'','false','false','false','false',0,0,'false','ACTIVE',0,'false'),"
        + "(2,'RoleSkill_Dash','通用冲刺','WARRIOR','WARRIOR|BERSERKER|BERSERKER_EX',5,1,1,0,3,'','false','false','false','false',0,0,'false','ACTIVE',0,'false'),"
        + "(3,'BzkDefault','狂战默认技','BERSERKER','BERSERKER',5,1,1,0,1,'','false','false','false','false',0,0,'false','ACTIVE',0,'false'),"
        + "(4,'BzkSlash','狂战斩击','BERSERKER','BERSERKER',5,1,1,0,4,'','false','false','false','false',0,0,'false','ACTIVE',0,'false'),"
        + "(5,'BzkExDefault','狂战觉醒技','BERSERKER_EX','BERSERKER_EX',5,1,1,0,1,'','false','false','false','false',0,0,'false','ACTIVE',0,'false')");
    st.execute("INSERT INTO promotion_default_quick_slot VALUES"
        + "('BERSERKER',1,'BzkDefault','test'),"
        + "('BERSERKER_EX',1,'BzkExDefault','test')");
    String promo1 = "<item><AcceptCondition><Classes><item value=\"WARRIOR\"/></Classes></AcceptCondition>"
        + "<CompleteReward><ChangeClass value=\"BERSERKER\"/></CompleteReward></item>";
    String promo2 = "<item><AcceptCondition><Classes><item value=\"BERSERKER\"/></Classes></AcceptCondition>"
        + "<CompleteReward><ChangeClass value=\"BERSERKER_EX\"/></CompleteReward></item>";
    st.execute("INSERT INTO quest_rule_definition VALUES('Q_PROMO_BZK','CLASS',15,'" + promo1 + "')");
    st.execute("INSERT INTO quest_rule_definition VALUES('Q_PROMO_BZK_EX','CLASS',15,'" + promo2 + "')");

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
        + "5001, 2001, 2, 0, 101, 'Item_ResetSkill', " + INITIAL_STONES + ", '', 0, '0')");
  }

  private static void assertSpConservation(Database db, String label) throws Exception {
    try (Connection conn = db.open()) {
      int available = CharacterProgressionDao.state(conn, CHARACTER_ID).skillPoints();
      int unsettledSpent = readActiveSpentSp(conn);
      requireEq(LEGAL_SP_CAP, available + unsettledSpent, label + " (available + spent == cap)");
    }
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
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readSkillLevel(Database db, String skillId) throws SQLException {
    try (Connection conn = db.open()) {
      return readSkillLevelOnConn(conn, skillId);
    }
  }

  private static int readSkillLevelOnConn(Connection conn, String skillId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT level FROM character_skill WHERE character_id=? AND skill_id=?")) {
      ps.setLong(1, CHARACTER_ID);
      ps.setString(2, skillId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countProtocolSkill(Database db, String skillId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM character_protocol_skill WHERE character_id=? AND skill_id=?")) {
      ps.setLong(1, CHARACTER_ID);
      ps.setString(2, skillId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countProtocolOrphans(Database db) throws SQLException {
    String sql = "SELECT COUNT(*) FROM character_protocol_skill WHERE character_id=? "
        + "AND skill_id NOT IN (SELECT skill_id FROM character_skill WHERE character_id=?)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, CHARACTER_ID);
      ps.setLong(2, CHARACTER_ID);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countSpendingRows(Database db) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM character_skill_spending WHERE character_id=?")) {
      ps.setLong(1, CHARACTER_ID);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countClassChanges(Database db) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM character_class_change WHERE character_id=?")) {
      ps.setLong(1, CHARACTER_ID);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readCharacterClassId(Database db) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT class_id FROM game_character WHERE id=?")) {
      ps.setLong(1, CHARACTER_ID);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static int readStoneCount(Database db) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=?")) {
      ps.setLong(1, CHARACTER_ID);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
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
