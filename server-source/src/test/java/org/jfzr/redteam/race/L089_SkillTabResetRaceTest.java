/* 【模块职责】32 线程双技能页 SP 守恒与快照清理实弹回归套件，覆盖基线漏洞复现、胶囊防护验证、32 线程并发压测与正常业务保真。
 * 【上游入口与下游输出】直接通过 JDK 21 main 运行；在独立临时 SQLite 中驱动 SkillLearningDao、SkillResetSync、CharacterPromotionDao、P12ProgressionMiscService 与 L089_SkillTabConservationGuard。
 * 【线程模型与不变量】16 路高频切页与 16 路并发洗点/学技/转职经 CyclicBarrier 同步起跑，验证 0 未捕获异常、0 SQLite 死锁、SP 偏差恒为 0 且无幽灵高等级技能。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止修改存量源码可见性；测试退出前关闭 P12 批写引擎并清理临时目录。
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
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.data.SkillGrowthMigration;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.data.dao.SkillLearningDao;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.SkillActionCodec;
import org.jfzr.redteam.guards.L089_SkillTabConservationGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L089_SkillTabResetRaceTest {
  private static final long ACCOUNT_ID = 9001L;
  private static final int WARRIOR_CLASS_ID = 1;
  private static final int BERSERKER_CLASS_ID = 4;
  private static final int LEGAL_SP_CAP = 20;
  private static final int WAR_INIT_COST_PER_LEVEL = 2;
  private static final int WAR_STRIKE_COST_PER_LEVEL = 1;
  private static final int BZK_DEFAULT_COST_PER_LEVEL = 2;
  private static final int RESET_TAB = 2;
  private static final int RESET_SLOT = 0;
  private static final int THREADS = 32;

  private L089_SkillTabResetRaceTest() {}

  public static void main(String[] args) throws Exception {
    System.out.println("=== L089 Dual Skill Tab SP Conservation & 32-Thread Race Suite ===");
    runGroup1BaselineUnwiredReproduction();
    runGroup2GuardedSingleThreadVerification();
    runGroup3Guarded32ThreadChaosRace();
    runGroup4NormalBusinessFidelity();
    System.out.println("PASS L089_SkillTabResetRaceTest: ALL 4 GROUPS VERIFIED.");
  }

  /** Group 1: 基线未接线复现 — 稳定复现 Scenario A (+8 SP), Scenario B (BRICKED), Scenario C (tabAfterPromo=1). */
  private static void runGroup1BaselineUnwiredReproduction() throws Exception {
    Path tempDir = Files.createTempDirectory("l089-tab-g1-");
    Database db = openFixtureDb(tempDir);
    try {
      // Scenario A: 升级初始技能 WarInit 1->5 (-8 SP) -> 切 Tab 1 -> 切 Tab 0 -> 洗点 (+8 SP) -> 切 Tab 1 复活 5 级
      long charA = 101L;
      seedWarriorCharacter(db, charA, "BaseA", 15, LEGAL_SP_CAP, 5);
      learnSkillUnwired(db, charA, "WarInit", 5);
      requireEq(12, readSp(db, charA), "Baseline A SP after WarInit 1->5");

      switchTabUnwired(db, (int) charA, 1);
      switchTabUnwired(db, (int) charA, 0);
      resetSkillUnwired(db, charA);
      requireEq(LEGAL_SP_CAP, readSp(db, charA), "Baseline A SP after reset");
      requireEq(1, readSkillLevel(db, charA, "WarInit"), "Baseline A Tab 0 WarInit after reset");

      switchTabUnwired(db, (int) charA, 1);
      int resurrectedWarInit = readSkillLevel(db, charA, "WarInit");
      int effectiveSpA = readSp(db, charA) + (resurrectedWarInit - 1) * WAR_INIT_COST_PER_LEVEL;
      int spInflation = effectiveSpA - LEGAL_SP_CAP;
      requireEq(5, resurrectedWarInit, "Baseline A must reproduce resurrected WarInit=5 on Tab 1");
      requireEq(8, spInflation, "Baseline A must reproduce spInflation=+8");

      // Scenario B: Tab 0 升级 WarInit(1->5) + WarStrike(0->2) -> 切 Tab 1 -> 洗点抛 Skill changed outside paid history
      long charB = 102L;
      seedWarriorCharacter(db, charB, "BaseB", 15, LEGAL_SP_CAP, 5);
      learnSkillUnwired(db, charB, "WarInit", 5);
      learnSkillUnwired(db, charB, "WarStrike", 2);
      switchTabUnwired(db, (int) charB, 1);
      boolean bricked = false;
      try {
        resetSkillUnwired(db, charB);
      } catch (IllegalArgumentException expected) {
        if (expected.getMessage() != null
            && expected.getMessage().contains("Skill changed outside paid history")) {
          bricked = true;
        }
      }
      requireTrue(bricked, "Baseline B must reproduce BRICKED=true on Tab 1 reset");

      // Scenario C: Tab 1 完成转职 -> skill_tab_index 仍为 1 (STALE_DESYNC=true)
      long charC = 103L;
      seedWarriorCharacter(db, charC, "BaseC", 15, LEGAL_SP_CAP, 5);
      switchTabUnwired(db, (int) charC, 1);
      promoteUnwired(db, charC);
      int tabAfterPromo = readSkillTabIndex(db, charC);
      boolean staleDesync = tabAfterPromo == 1;
      requireEq(1, tabAfterPromo, "Baseline C must reproduce tabAfterPromo=1");
      requireTrue(staleDesync, "Baseline C must reproduce STALE_DESYNC=true");

      System.out.printf(
          "[GROUP 1 - BASELINE UNWIRED] spInflation=+%d BRICKED=%s tabAfterPromo=%d STALE_DESYNC=%s%n",
          spInflation, bricked, tabAfterPromo, staleDesync);
    } finally {
      shutdownAndClean(db, tempDir);
    }
  }

  /** Group 2: 胶囊防护单线程验证 — 阻断 SP 膨胀、Tab 1 洗点 100% 成功、转职归零且可立即学新职业技能。 */
  private static void runGroup2GuardedSingleThreadVerification() throws Exception {
    Path tempDir = Files.createTempDirectory("l089-tab-g2-");
    Database db = openFixtureDb(tempDir);
    try {
      // Scenario A Guarded
      long charA = 201L;
      seedWarriorCharacter(db, charA, "GuardA", 15, LEGAL_SP_CAP, 5);
      learnSkillUnwired(db, charA, "WarInit", 5);
      switchTabGuarded(db, (int) charA, 1);
      requireEq(1, readSkillLevel(db, charA, "WarInit"), "Guarded A Tab 1 WarInit must revert to 1");
      requireEq(1, readSnapshotMaxLevel(db, charA, 1), "Guarded A Tab 1 snapshot level <= 1");

      switchTabGuarded(db, (int) charA, 0);
      requireEq(5, readSkillLevel(db, charA, "WarInit"), "Guarded A Tab 0 WarInit restored to 5");
      resetSkillGuarded(db, charA);
      requireEq(0, countSnapshots(db, charA), "Guarded A snapshots purged after reset");
      requireEq(0, readSkillTabIndex(db, charA), "Guarded A tab index reset to 0");

      switchTabGuarded(db, (int) charA, 1);
      int tab1WarInit = readSkillLevel(db, charA, "WarInit");
      int spInflation = (readSp(db, charA) + (tab1WarInit - 1) * WAR_INIT_COST_PER_LEVEL) - LEGAL_SP_CAP;
      requireEq(1, tab1WarInit, "Guarded A Tab 1 WarInit remains 1 after reset + switch");
      requireEq(0, spInflation, "Guarded A spInflation must be 0");

      // Scenario B Guarded: Tab 1 洗点 100% 成功
      long charB = 202L;
      seedWarriorCharacter(db, charB, "GuardB", 15, LEGAL_SP_CAP, 5);
      learnSkillUnwired(db, charB, "WarInit", 5);
      learnSkillUnwired(db, charB, "WarStrike", 2);
      switchTabGuarded(db, (int) charB, 1);
      requireEq(1, readSkillTabIndex(db, charB), "Guarded B on Tab 1 before reset");

      resetSkillGuarded(db, charB);
      boolean tab1ResetOk =
          readSp(db, charB) == LEGAL_SP_CAP
              && readSkillTabIndex(db, charB) == 0
              && countSnapshots(db, charB) == 0
              && readSkillLevel(db, charB, "WarInit") == 1
              && readSkillLevel(db, charB, "WarStrike") == 0;
      requireTrue(tab1ResetOk, "Guarded B Tab 1 reset must succeed with full SP conservation");

      // Scenario C Guarded: Tab 1 转职后 tabAfterPromo == 0 且可直接学习狂战士技能
      long charC = 203L;
      seedWarriorCharacter(db, charC, "GuardC", 15, LEGAL_SP_CAP, 5);
      switchTabGuarded(db, (int) charC, 1);
      promoteGuarded(db, charC);
      int tabAfterPromo = readSkillTabIndex(db, charC);
      int snapAfterPromo = countSnapshots(db, charC);
      requireEq(0, tabAfterPromo, "Guarded C tabAfterPromo must be 0");
      requireEq(0, snapAfterPromo, "Guarded C snapshots after promotion must be 0");

      learnSkillUnwired(db, charC, "BzkDefault", 3);
      requireEq(3, readSkillLevel(db, charC, "BzkDefault"), "Guarded C post-promo learn must succeed");

      System.out.printf(
          "[GROUP 2 - GUARDED SINGLE-THREAD] spInflation=%d tab1ResetOk=%s tabAfterPromo=%d snapshotsAfterPromo=%d%n",
          spInflation, tab1ResetOk, tabAfterPromo, snapAfterPromo);
    } finally {
      shutdownAndClean(db, tempDir);
    }
  }

  /** Group 3: 32 线程 CyclicBarrier 混战压测 — 16 切页 + 16 洗点/学技/转职，校验零误差与零幽灵等级。 */
  private static void runGroup3Guarded32ThreadChaosRace() throws Exception {
    Path tempDir = Files.createTempDirectory("l089-tab-g3-");
    Database db = openFixtureDb(tempDir);
    try {
      long battleChar = 301L;
      long promoChar = 302L;
      seedWarriorCharacter(db, battleChar, "Race32A", 15, LEGAL_SP_CAP, 60);
      seedWarriorCharacter(db, promoChar, "Race32P", 15, LEGAL_SP_CAP, 20);

      ExecutorService pool = Executors.newFixedThreadPool(THREADS);
      CyclicBarrier barrier = new CyclicBarrier(THREADS);
      ConcurrentLinkedQueue<Throwable> unexpectedErrors = new ConcurrentLinkedQueue<>();
      AtomicInteger sqliteDeadlocks = new AtomicInteger();
      AtomicInteger tabSwitches = new AtomicInteger();
      AtomicInteger learnsOk = new AtomicInteger();
      AtomicInteger resetsOk = new AtomicInteger();
      AtomicInteger promosOk = new AtomicInteger();
      List<Future<?>> futures = new ArrayList<>(THREADS);

      for (int i = 0; i < THREADS; i++) {
        final int idx = i;
        futures.add(pool.submit(() -> {
          try {
            barrier.await(15, TimeUnit.SECONDS);
            if (idx < 16) {
              runTabToggleWorker(db, idx, battleChar, promoChar, tabSwitches);
            } else if (idx < 24) {
              runLearnWorker(db, idx, battleChar, learnsOk);
            } else if (idx < 30) {
              runResetWorker(db, battleChar, resetsOk);
            } else {
              runPromoWorker(db, promoChar, promosOk);
            }
          } catch (Throwable failure) {
            if (isSqliteBusy(failure)) {
              sqliteDeadlocks.incrementAndGet();
            } else {
              unexpectedErrors.add(failure);
            }
          }
        }));
      }

      for (Future<?> f : futures) {
        f.get(90, TimeUnit.SECONDS);
      }
      pool.shutdown();
      requireTrue(pool.awaitTermination(15, TimeUnit.SECONDS), "Group 3 pool shutdown");
      requireEq(0, sqliteDeadlocks.get(), "Group 3 sqliteDeadlocks must be 0");
      requireEq(0, unexpectedErrors.size(), "Group 3 unexpectedErrors: " + unexpectedErrors);
      requireEq(1, promosOk.get(), "Group 3 exactly 1 promotion must succeed");

      // 校验 battleChar SP 守恒：无论当前处于 Tab 0 或 Tab 1，(可用 SP + 已学合法技能消耗 SP) == LEGAL_SP_CAP
      int spInflationBeforeFinalReset = computeSpInflation(db, battleChar, LEGAL_SP_CAP);
      requireEq(0, spInflationBeforeFinalReset, "Group 3 battleChar SP conservation before final reset");

      // 若仍有已学付费技能则执行一次最终洗点，验证两页快照均无幽灵高等级技能
      boolean finalResetCommitted = false;
      try {
        resetSkillGuarded(db, battleChar);
        finalResetCommitted = true;
      } catch (IllegalArgumentException noPaidLevels) {
        // Already at clean base state (reset rejected & rolled back cleanly).
      }
      requireEq(LEGAL_SP_CAP, readSp(db, battleChar), "Group 3 battleChar final SP == LEGAL_SP_CAP");
      if (finalResetCommitted) {
        requireEq(0, countSnapshots(db, battleChar), "Group 3 battleChar snapshots == 0 after reset");
      }
      switchTabGuarded(db, (int) battleChar, 1);
      int ghostLevelTab1 = readMaxNonPassiveSkillLevel(db, battleChar);
      int ghostSnapshotLevel = Math.max(
          readSnapshotMaxLevel(db, battleChar, 0),
          readSnapshotMaxLevel(db, battleChar, 1));
      requireTrue(ghostLevelTab1 <= 1, "Group 3 Tab 1 ghost level <= 1, got " + ghostLevelTab1);
      requireTrue(ghostSnapshotLevel <= 1, "Group 3 ghostSnapshotLevel <= 1, got " + ghostSnapshotLevel);

      // 校验 promoChar 转职后无残留、SP 守恒
      requireEq(BERSERKER_CLASS_ID, readClassId(db, promoChar), "Group 3 promoChar class == BERSERKER");
      requireEq(0, readSkillLevel(db, promoChar, "WarInit"), "Group 3 promoChar no old WarInit");

      System.out.printf(
          "[GROUP 3 - 32-THREAD RACE] switches=%d learns=%d resets=%d promos=%d spInflation=%d "
              + "ghostSnapshotLevel=%d sqliteDeadlocks=%d unexpectedErrors=%d%n",
          tabSwitches.get(), learnsOk.get(), resetsOk.get(), promosOk.get(),
          spInflationBeforeFinalReset, ghostSnapshotLevel, sqliteDeadlocks.get(),
          unexpectedErrors.size());
    } finally {
      shutdownAndClean(db, tempDir);
    }
  }

  /** Group 4: 正常业务保真 — 未升级基础/转职/系统技能保留，extend_skill_tab 权限不受影响。 */
  private static void runGroup4NormalBusinessFidelity() throws Exception {
    Path tempDir = Files.createTempDirectory("l089-tab-g4-");
    Database db = openFixtureDb(tempDir);
    try {
      long charId = 401L;
      seedWarriorCharacter(db, charId, "NormalD", 15, LEGAL_SP_CAP, 5);
      // 注入未升级的自动成长与系统技能
      try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        try (Statement st = conn.createStatement()) {
          st.execute(
              "INSERT OR REPLACE INTO character_skill(character_id,skill_id,level,source,slot_order)"
                  + " VALUES(401,'RoleSkill_Dash',1,'initial',9),"
                  + "(401,'WarPassive',8,'skill-auto-growth',NULL)");
        }
        tx.commit();
      }

      // 切页 0 -> 1：未升级基础/系统/自动成长技能必须全部保留
      switchTabGuarded(db, (int) charId, 1);
      requireEq(1, readSkillLevel(db, charId, "WarInit"), "Group 4 WarInit(lv1) preserved");
      requireEq(1, readSkillLevel(db, charId, "RoleSkill_Dash"), "Group 4 RoleSkill_Dash preserved");
      requireEq(8, readSkillLevel(db, charId, "WarPassive"), "Group 4 WarPassive(lv8) preserved");
      requireTrue(readExtendUnlocked(db, (int) charId), "Group 4 extend_skill_tab still unlocked");

      // 洗点后 extend_skill_tab 必须保持解锁
      switchTabGuarded(db, (int) charId, 0);
      learnSkillUnwired(db, charId, "WarStrike", 1);
      resetSkillGuarded(db, charId);
      requireTrue(readExtendUnlocked(db, (int) charId), "Group 4 extend_skill_tab preserved after reset");

      // 转职后 promotion:* 基础技能与 RoleSkill_* 在切页后必须保留，且 extend_skill_tab 保持解锁
      switchTabGuarded(db, (int) charId, 1);
      promoteGuarded(db, charId);
      requireEq(0, readSkillTabIndex(db, charId), "Group 4 tab reset to 0 on promo");
      requireTrue(readExtendUnlocked(db, (int) charId), "Group 4 extend_skill_tab preserved after promo");

      switchTabGuarded(db, (int) charId, 1);
      requireEq(1, readSkillLevel(db, charId, "BzkDefault"), "Group 4 promotion skill BzkDefault preserved");
      requireEq(1, readSkillLevel(db, charId, "RoleSkill_Dash"), "Group 4 RoleSkill_Dash preserved after promo");

      System.out.println(
          "[GROUP 4 - NORMAL FIDELITY] baseSkillsPreserved=true promotionSkillPreserved=true "
              + "extendSkillTabPreserved=true");
    } finally {
      shutdownAndClean(db, tempDir);
    }
  }

  private static void runTabToggleWorker(
      Database db, int idx, long battleChar, long promoChar, AtomicInteger tabSwitches)
      throws Exception {
    for (int round = 0; round < 10; round++) {
      int target = ((idx + round) % 2 == 0) ? 1 : 0;
      switchTabGuarded(db, (int) battleChar, target);
      tabSwitches.incrementAndGet();
      if (round % 3 == 0) {
        switchTabGuarded(db, (int) promoChar, target);
        tabSwitches.incrementAndGet();
      }
    }
  }

  private static void runLearnWorker(
      Database db, int idx, long battleChar, AtomicInteger learnsOk) throws Exception {
    Method learnInTx = reflectLearnInTransaction();
    for (int round = 0; round < 8; round++) {
      String skillId = ((idx + round) % 2 == 0) ? "WarInit" : "WarStrike";
      int targetLevel = (skillId.equals("WarInit")) ? (2 + (round % 4)) : (1 + (round % 3));
      SkillActionCodec.Request req = new SkillActionCodec.Request(
          0, List.of(new SkillActionCodec.Target(SkillInstanceDao.hash(skillId), targetLevel, 0)));
      try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        if (readSkillTabIndexInConn(conn, battleChar) != 0) {
          continue;
        }
        try {
          learnInTx.invoke(null, conn, battleChar, req);
        } catch (InvocationTargetException wrapped) {
          rethrowCause(wrapped);
        }
        tx.commit();
        learnsOk.incrementAndGet();
      } catch (SkillLearningDao.Rejected expectedReject) {
        // Expected when level already reached or SP insufficient.
      }
    }
  }

  private static void runResetWorker(Database db, long battleChar, AtomicInteger resetsOk)
      throws Exception {
    for (int round = 0; round < 6; round++) {
      try {
        resetSkillGuarded(db, battleChar);
        resetsOk.incrementAndGet();
      } catch (IllegalArgumentException expectedReject) {
        // Expected when no paid levels are currently pending reset.
      }
    }
  }

  private static void runPromoWorker(Database db, long promoChar, AtomicInteger promosOk)
      throws Exception {
    try {
      promoteGuarded(db, promoChar);
      promosOk.incrementAndGet();
    } catch (IllegalArgumentException | IllegalStateException expectedReject) {
      // Second concurrent promotion thread must be rejected cleanly.
    }
  }

  private static void switchTabUnwired(Database db, int characterId, int targetTab) {
    Session session = newSession(characterId);
    byte[] payload = new PacketWriter().u16(targetTab).toByteArray();
    P12WaveRouter.dispatch(
        db, session, new Packet(P12ProgressionMiscService.OP_CHANGE_SKILL_TAB, payload), p -> {});
    new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db)).flush();
  }

  private static void switchTabGuarded(Database db, int characterId, int targetTab)
      throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      int currentTab = readSkillTabIndexInConn(conn, characterId) == 1 ? 1 : 0;
      if (currentTab != targetTab) {
        L089_SkillTabConservationGuard.swapOnTabChangeSafe(conn, characterId, currentTab, targetTab);
      }
      upsertSkillTabIndex(conn, characterId, targetTab, System.currentTimeMillis());
      tx.commit();
    }
  }

  private static void learnSkillUnwired(Database db, long characterId, String skillId, int level) {
    SkillLearningDao dao = new SkillLearningDao(db);
    SkillActionCodec.Request req = new SkillActionCodec.Request(
        0, List.of(new SkillActionCodec.Target(SkillInstanceDao.hash(skillId), level, 0)));
    dao.learn(characterId, req);
  }

  private static void resetSkillUnwired(Database db, long characterId) throws Exception {
    Session session = newSession((int) characterId);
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

  private static void resetSkillGuarded(Database db, long characterId) throws Exception {
    Session session = newSession((int) characterId);
    ConsumableUseCodec.Request req = new ConsumableUseCodec.Request(RESET_TAB, RESET_SLOT);
    String inputSql = reflectSkillResetInputSql();
    Method resetMethod = reflectResetMethod();
    try (Connection conn = db.open();
        PreparedStatement item = conn.prepareStatement(inputSql)) {
      item.setLong(1, characterId);
      item.setInt(2, req.tab());
      item.setInt(3, req.slot());
      try (WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        L089_SkillTabConservationGuard.prepareAndPurgeOnReset(conn, characterId);
        try {
          resetMethod.invoke(null, conn, item, session, req);
        } catch (InvocationTargetException wrapped) {
          rethrowCause(wrapped);
        }
        tx.commit();
      }
    }
  }

  private static void promoteUnwired(Database db, long characterId) throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      QuestRulesDao.Rule rule = QuestRulesDao.find(conn, "Q_PROMO_BZK");
      CharacterPromotionDao.grant(conn, characterId, rule);
      tx.commit();
    }
  }

  private static void promoteGuarded(Database db, long characterId) throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      QuestRulesDao.Rule rule = QuestRulesDao.find(conn, "Q_PROMO_BZK");
      CharacterPromotionDao.grant(conn, characterId, rule);
      L089_SkillTabConservationGuard.clearSnapshotsAndResetTabIndex(
          conn, characterId, System.currentTimeMillis());
      tx.commit();
    }
  }

  private static int computeSpInflation(Database db, long characterId, int legalCap)
      throws Exception {
    try (Connection conn = db.open()) {
      int availableSp = CharacterProgressionDao.state(conn, characterId).skillPoints();
      int spentLedger = readActiveSpentSp(conn, characterId);
      int currentTab = readSkillTabIndexInConn(conn, characterId);
      int tab0PaidCost = computeTabPaidSpCost(conn, characterId, currentTab == 0, 0);
      int tab1PaidCost = computeTabPaidSpCost(conn, characterId, currentTab == 1, 1);
      int maxEffective = availableSp + Math.max(spentLedger, Math.max(tab0PaidCost, tab1PaidCost));
      return maxEffective - legalCap;
    }
  }

  private static int computeTabPaidSpCost(
      Connection conn, long characterId, boolean isActiveTab, int tabIndex) throws SQLException {
    String sql = isActiveTab
        ? "SELECT skill_id, level FROM character_skill WHERE character_id = ?"
        : "SELECT skill_id, level FROM p12_character_skill_tab_snapshot "
            + "WHERE character_id = ? AND skill_tab_index = ?";
    int total = 0;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      if (!isActiveTab) {
        ps.setInt(2, tabIndex);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String id = rs.getString(1);
          int level = rs.getInt(2);
          if ("WarInit".equals(id) && level > 1) {
            total += (level - 1) * WAR_INIT_COST_PER_LEVEL;
          } else if ("WarStrike".equals(id) && level > 0) {
            total += level * WAR_STRIKE_COST_PER_LEVEL;
          } else if ("BzkDefault".equals(id) && level > 1) {
            total += (level - 1) * BZK_DEFAULT_COST_PER_LEVEL;
          }
        }
      }
    }
    return total;
  }

  private static Database openFixtureDb(Path tempDir) throws Exception {
    Path dbFile = tempDir.resolve("l089_skill_tab_race.db");
    Database db = new Database(dbFile.toString());
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      createSchema(st);
      seedStaticCatalog(st);
    }
    SkillGrowthMigration.apply(db);
    // 确保 P12 批写表结构就绪（p12_progression_state / p12_character_skill_tab_snapshot）
    new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db)).runAtomic(true, conn -> null);
    return db;
  }

  private static void createSchema(Statement st) throws SQLException {
    String[] ddls = {
      "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT)",
      "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, slot_index INTEGER DEFAULT 0,"
          + " name TEXT, class_id INTEGER, level INTEGER, exp INTEGER DEFAULT 0, delete_at TEXT,"
          + " updated_at TEXT DEFAULT CURRENT_TIMESTAMP)",
      "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, ActionListId TEXT,"
          + " IsCreateableClass TEXT, DefaultSkills TEXT)",
      "CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL,"
          + " updated_at TEXT DEFAULT CURRENT_TIMESTAMP)",
      "CREATE TABLE Skill(row_id INTEGER PRIMARY KEY, Id TEXT, Name_cn TEXT, OwnerClassType TEXT,"
          + " UsableClassTypeList TEXT, SkillType TEXT, SkillDetailInfo_SpToLearn INTEGER,"
          + " SkillDetailInfo_MinLevelToLearn INTEGER, SkillDetailInfo_LearnInterval INTEGER,"
          + " SkillDetailInfo_MaxLevel INTEGER, SkillDetailInfo_AutoLearnSkillLevel INTEGER,"
          + " SkillDetailInfo_LimitedLevel INTEGER, IncompatibleSkills TEXT, BeAwakenToLearn TEXT,"
          + " IsAwakeningSkill TEXT, IsDeadlySkill TEXT, IsOvercome TEXT,"
          + " SkillDetailInfo_AwakeningPointToLearn INTEGER, SkillDetailInfo_TierAttackPowerToLearn INTEGER,"
          + " IsCatalapisSkill TEXT, UseEventOptionInPvp TEXT)",
      "CREATE TABLE OverrideSkillInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
          + " SkillLevelRange TEXT, SpToLearn TEXT)",
      "CREATE TABLE PrecedingSkill(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT,"
          + " SkillId TEXT, Level INTEGER)",
      "CREATE TABLE EventOptionInfo(row_id INTEGER PRIMARY KEY, Id TEXT, _parent_table TEXT,"
          + " _parent_row_id TEXT, SkillLevelRange TEXT, EventOptionIds TEXT)",
      "CREATE TABLE character_protocol_skill(oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " skill_id TEXT NOT NULL, bonus_point INTEGER DEFAULT 0, bonus_cooldown REAL DEFAULT 0,"
          + " catalapis_consume_count INTEGER DEFAULT 0, overclock_point INTEGER DEFAULT 0,"
          + " UNIQUE(character_id, skill_id))",
      "CREATE TABLE character_skill_event(serial INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " skill_id TEXT NOT NULL, event_id TEXT NOT NULL, UNIQUE(character_id, skill_id, event_id))",
      "CREATE TABLE character_skill(character_id INTEGER NOT NULL, skill_id TEXT NOT NULL, level INTEGER NOT NULL,"
          + " source TEXT, slot_order INTEGER, created_at TEXT DEFAULT CURRENT_TIMESTAMP,"
          + " updated_at TEXT DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, skill_id))",
      "CREATE TABLE character_skill_spending(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " skill_id TEXT NOT NULL, old_level INTEGER NOT NULL, new_level INTEGER NOT NULL,"
          + " sp_cost INTEGER NOT NULL, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
      "CREATE TABLE character_skill_reset_mark(character_id INTEGER PRIMARY KEY, last_id INTEGER NOT NULL)",
      "CREATE TABLE character_item_quick_slot(character_id INTEGER NOT NULL, skill_tab INTEGER NOT NULL DEFAULT 0,"
          + " slot INTEGER NOT NULL, item_id TEXT NOT NULL, PRIMARY KEY(character_id, skill_tab, slot))",
      "CREATE TABLE promotion_default_quick_slot(class_id TEXT NOT NULL, slot INTEGER NOT NULL,"
          + " skill_id TEXT NOT NULL, source TEXT NOT NULL, PRIMARY KEY(class_id, slot))",
      "CREATE TABLE character_promotion_skill_backup(character_id INTEGER, quest_id TEXT, skill_id TEXT,"
          + " level INTEGER, source TEXT, slot_order INTEGER)",
      "CREATE TABLE character_promotion_sp_backup(character_id INTEGER, quest_id TEXT, before_sp INTEGER,"
          + " after_sp INTEGER)",
      "CREATE TABLE character_class_change(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " quest_id TEXT, old_class TEXT, new_class TEXT, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)",
      "CREATE TRIGGER skill_reset_on_promotion AFTER INSERT ON character_class_change "
          + "BEGIN INSERT INTO character_skill_reset_mark "
          + "SELECT NEW.character_id, coalesce(max(id),0) FROM character_skill_spending "
          + "WHERE character_id=NEW.character_id "
          + "ON CONFLICT(character_id) DO UPDATE SET last_id=excluded.last_id; END",
      "CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT, level INTEGER,"
          + " definition_xml TEXT)",
      "CREATE TABLE character_quest(character_id INTEGER, quest_id TEXT, state TEXT)",
      "CREATE TABLE SkillPointInfo(row_id INTEGER PRIMARY KEY, Id TEXT)",
      "CREATE TABLE SkillPointPerLevelInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT,"
          + " _parent_row_id TEXT, LevelRange TEXT, GainSkillPoint INTEGER)",
      "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, UsableInfo_UseEffect TEXT)",
      "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT NOT NULL, scope TEXT NOT NULL)",
      "CREATE TABLE consumable_item_definition(item_id TEXT PRIMARY KEY, definition_xml TEXT)",
      "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " tab INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_row_id INTEGER NOT NULL,"
          + " item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, option_choice TEXT DEFAULT '',"
          + " equipped INTEGER DEFAULT 0, expire_time TEXT DEFAULT '0')",
      "CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)",
      "CREATE TABLE InventoryExtendLevelInfo(src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER,"
          + " CashInventoryNumber INTEGER)"
    };
    for (String ddl : ddls) {
      st.execute(ddl);
    }
  }

  private static void seedStaticCatalog(Statement st) throws SQLException {
    st.execute("INSERT INTO account VALUES(" + ACCOUNT_ID + ", 'L089Owner')");
    st.execute("INSERT INTO SkillPointInfo VALUES(1,'WARRIOR'),(2,'BERSERKER')");
    st.execute(
        "INSERT INTO SkillPointPerLevelInfo VALUES"
            + "(1,'SkillPointInfo','1','(2,70)',1),"
            + "(2,'SkillPointInfo','2','(2,70)',1)");
    st.execute(
        "INSERT INTO ClassInfo VALUES"
            + "(1,'WARRIOR','1','WARRIOR','true','WarInit'),"
            + "(2,'BERSERKER','4','WARRIOR','false','BzkDefault')");
    st.execute(
        "INSERT INTO Skill VALUES"
            + "(1,'WarInit','战士起手','WARRIOR','WARRIOR','ACTIVE',2,1,1,10,0,0,'','false','false','false','false',0,0,'false','true'),"
            + "(2,'WarStrike','战士重斩','WARRIOR','WARRIOR','ACTIVE',1,1,1,10,0,0,'','false','false','false','false',0,0,'false','true'),"
            + "(3,'WarPassive','战士被动','WARRIOR','WARRIOR','PASSIVE',0,1,2,20,10,0,'','false','false','false','false',0,0,'false','true'),"
            + "(4,'BzkDefault','狂战默认技','BERSERKER','BERSERKER','ACTIVE',2,1,1,10,0,0,'','false','false','false','false',0,0,'false','true'),"
            + "(5,'RoleSkill_Dash','通用冲刺','UNKNOWN','','ACTIVE',0,1,1,1,0,0,'','false','false','false','false',0,0,'false','true')");
    st.execute(
        "INSERT INTO promotion_default_quick_slot VALUES"
            + "('WARRIOR',1,'WarInit','test'),('BERSERKER',1,'BzkDefault','test')");
    String promoXml =
        "<item><AcceptCondition><Classes><item value=\"WARRIOR\"/></Classes></AcceptCondition>"
            + "<CompleteReward><ChangeClass value=\"BERSERKER\"/></CompleteReward></item>";
    st.execute("INSERT INTO quest_rule_definition VALUES('Q_PROMO_BZK','CLASS',15,'" + promoXml + "')");
    st.execute("INSERT INTO inventory_tab_map VALUES(2, 'CONSUMABLE', 'ROLE')");
    st.execute("INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml', 1, 32, 0)");
    st.execute("INSERT INTO ItemInfo VALUES(101, 'Item_ResetSkill', 'CONSUMABLE', 'RESET_SKILLS')");
    String stoneXml =
        "<Item><UsableInfo><UseEffect value=\"RESET_SKILLS\"/>"
            + "<Params/><PlayerInfoStates/><DailyUseCountLimit/>"
            + "<CooldownCategory value=\"NONE\"/><CanUseInVillage value=\"true\"/>"
            + "<LimitLevel value=\"(0,0)\"/></UsableInfo></Item>";
    st.execute("INSERT INTO consumable_item_definition VALUES('Item_ResetSkill', '" + stoneXml + "')");
  }

  private static void seedWarriorCharacter(
      Database db, long charId, String name, int level, int sp, int resetStones) throws Exception {
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,delete_at)"
              + " VALUES(?,?,?,?,?,?,0,NULL)")) {
        ps.setLong(1, charId);
        ps.setLong(2, ACCOUNT_ID);
        ps.setInt(3, (int) (charId % 10));
        ps.setString(4, name);
        ps.setInt(5, WARRIOR_CLASS_ID);
        ps.setInt(6, level);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO character_progression(character_id,skill_points) VALUES(?,?)")) {
        ps.setLong(1, charId);
        ps.setInt(2, sp);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO character_skill(character_id,skill_id,level,source,slot_order)"
              + " VALUES(?,'WarInit',1,'Skill.initial',1)")) {
        ps.setLong(1, charId);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO character_inventory(character_id,tab,slot_index,item_row_id,item_id,stack_count)"
              + " VALUES(?,?,?,101,'Item_ResetSkill',?)")) {
        ps.setLong(1, charId);
        ps.setInt(2, RESET_TAB);
        ps.setInt(3, RESET_SLOT);
        ps.setInt(4, resetStones);
        ps.executeUpdate();
      }
      P12ProgressionMiscService.grantExtendSkillTab(conn, (int) charId, System.currentTimeMillis());
      upsertSkillTabIndex(conn, (int) charId, 0, System.currentTimeMillis());
      tx.commit();
    }
  }

  private static void upsertSkillTabIndex(
      Connection conn, int characterId, int tabIndex, long nowMillis) throws SQLException {
    String sql =
        "INSERT INTO p12_progression_state(character_id,state_key,state_value,level_value,updated_at)"
            + " VALUES(?,?,'TAB',?,?) ON CONFLICT(character_id,state_key) DO UPDATE SET"
            + " state_value=excluded.state_value,level_value=excluded.level_value,"
            + " updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, P12ProgressionMiscService.STATE_SKILL_TAB_INDEX);
      ps.setInt(3, tabIndex);
      ps.setLong(4, nowMillis);
      ps.executeUpdate();
    }
  }

  private static Session newSession(int characterId) {
    Session s = new Session("l089-tab-" + characterId, null, Stage.GAME);
    s.characterId(characterId);
    s.accountId(ACCOUNT_ID);
    s.account("L089Owner");
    s.villageEntry(true);
    s.combatPlayerHp(100.0);
    return s;
  }

  private static int readSp(Database db, long characterId) throws Exception {
    try (Connection conn = db.open()) {
      return CharacterProgressionDao.state(conn, characterId).skillPoints();
    }
  }

  private static int readActiveSpentSp(Connection conn, long characterId) throws SQLException {
    String sql =
        "SELECT COALESCE(SUM(sp_cost),0) FROM character_skill_spending WHERE character_id = ? "
            + "AND id > COALESCE((SELECT last_id FROM character_skill_reset_mark WHERE character_id = ?), 0)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readSkillLevel(Database db, long characterId, String skillId)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT level FROM character_skill WHERE character_id = ? AND skill_id = ?")) {
      ps.setLong(1, characterId);
      ps.setString(2, skillId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readMaxNonPassiveSkillLevel(Database db, long characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(MAX(level),0) FROM character_skill "
                + "WHERE character_id = ? AND source <> 'skill-auto-growth'")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readSnapshotMaxLevel(Database db, long characterId, int tabIndex)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(MAX(level),0) FROM p12_character_skill_tab_snapshot "
                + "WHERE character_id = ? AND skill_tab_index = ? AND source <> 'skill-auto-growth'")) {
      ps.setLong(1, characterId);
      ps.setInt(2, tabIndex);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countSnapshots(Database db, long characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM p12_character_skill_tab_snapshot WHERE character_id = ?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int readSkillTabIndex(Database db, long characterId) throws SQLException {
    try (Connection conn = db.open()) {
      return readSkillTabIndexInConn(conn, characterId);
    }
  }

  private static int readSkillTabIndexInConn(Connection conn, long characterId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT level_value FROM p12_progression_state WHERE character_id = ? AND state_key = ?")) {
      ps.setLong(1, characterId);
      ps.setString(2, P12ProgressionMiscService.STATE_SKILL_TAB_INDEX);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static boolean readExtendUnlocked(Database db, int characterId) throws SQLException {
    try (Connection conn = db.open()) {
      return P12ProgressionMiscService.loadSkillTabState(conn, characterId).extendSkillTab();
    }
  }

  private static int readClassId(Database db, long characterId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT class_id FROM game_character WHERE id = ?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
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

  private static void shutdownAndClean(Database db, Path dir) throws Exception {
    try {
      P12WaveRouter.shutdownBatchEngine(db);
    } finally {
      db.close();
      if (Files.exists(dir)) {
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
  }
}
