// 【模块职责】红队压测 0xE5F2 技能页副本/死亡态热切漏洞，验证 L059_DungeonSkillTabGateGuard 拦截率与清理回调。
// 【上游入口与下游输出】创建隔离临时 SQLite 与 EmbeddedChannel，覆盖基线复现、边界矩阵、存活血量一致性与城镇合法回归。
// 【线程模型与不变量】所有读写均在临时目录隔离执行，退出前关闭批写引擎、数据库连接并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后单独编译运行本类 main，退出码为 0 表示全部断言通过。
package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import java.util.UUID;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.SkillBlessingBook;
import org.jfzr.combat.SkillBlessings;
import org.jfzr.combat.SkillCast;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12ProgressionMiscService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.SkillTabSnapshotStore;
import org.jfzr.feature.SpecialAttackStateService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.redteam.guards.L059_DungeonSkillTabGateGuard;
import org.jfzr.redteam.guards.L059_DungeonSkillTabGateGuard.CleanupResult;
import org.jfzr.redteam.guards.L059_DungeonSkillTabGateGuard.DecisionReason;
import org.jfzr.redteam.guards.L059_DungeonSkillTabGateGuard.GateDecision;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Red-team adversarial & regression suite for {@link L059_DungeonSkillTabGateGuard}.
 */
public final class L059_SkillTabHotswapFuzzTest {
  private static final long ACCOUNT_ID = 5901L;
  private static final int CHAR_ID = 59001;
  private static final String STAGE_ID = "Stage_01";
  private static final String BLESSING_SKILL = "Tab0BlessingSkill";
  private static final String STAT_KEY = "ElementalEnchantFireLevel";
  private static final double STAT_BASE = 10.0;
  private static final double STAT_DELTA = 25.0;

  private L059_SkillTabHotswapFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l059-skill-tab-fuzz-");
    Database db = openTestDatabase(tempDir.resolve("l059_skill_tab.db"));
    try {
      seedBaseSchemaAndCharacter(db);
      testBaselineDungeonDeathHotswapAndGuardBlock(db);
      testBoundaryRejectionMatrix();
      testLivingHpParityWithSkillResetSync();
      testLegitimateTownSwitchAndDerivedCleanup(db, tempDir);
      testCleanupEdgeCases(db);
      testRandomizedAdversarialFuzz();
      System.out.println("L059_SkillTabHotswapFuzzTest PASS");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      deleteRecursive(tempDir);
    }
  }

  private static Database openTestDatabase(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  private static void seedBaseSchemaAndCharacter(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS StageInfo("
              + "Id TEXT, StageType TEXT, IsPractice TEXT, Practice_Enable TEXT)");
      st.execute("INSERT INTO account(id, login) VALUES (" + ACCOUNT_ID + ", 'l059_auditor')");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, delete_at)"
              + " VALUES (" + CHAR_ID + ", " + ACCOUNT_ID + ", 0, 'L059Blade', 4, 70, NULL)");
      st.execute(
          "INSERT INTO StageInfo VALUES('" + STAGE_ID + "', 'STAGE', 'false', 'false')");
    }
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.upsertProgressionState(CHAR_ID, P12ProgressionMiscService.STATE_EXTEND_SKILL_TAB, "UNLOCKED", 1);
    dao.flush();
  }

  private static void resetTabFixtureToTab0(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    dao.runAtomic(
        true,
        conn -> {
          try (Statement st = conn.createStatement()) {
            st.execute("DELETE FROM character_skill WHERE character_id = " + CHAR_ID);
            st.execute(
                "DELETE FROM " + SkillTabSnapshotStore.TABLE_NAME
                    + " WHERE character_id = " + CHAR_ID);
            st.execute(
                "INSERT INTO character_skill(character_id, skill_id, level, source, slot_order) "
                    + "VALUES (" + CHAR_ID + ", 'Tab0SkillA', 5, 'learned', 1), "
                    + "(" + CHAR_ID + ", '" + BLESSING_SKILL + "', 1, 'learned', 2)");
            st.execute(
                "INSERT INTO " + SkillTabSnapshotStore.TABLE_NAME
                    + "(character_id, skill_tab_index, skill_id, level, source, slot_order, updated_at) "
                    + "VALUES (" + CHAR_ID + ", 1, 'Tab1SkillB', 10, 'learned', 1, '2027-01-01 00:00:00')");
          }
          return null;
        });
    dao.upsertProgressionState(CHAR_ID, P12ProgressionMiscService.STATE_SKILL_TAB_INDEX, "TAB", 0);
    dao.flush();
  }

  private static void testBaselineDungeonDeathHotswapAndGuardBlock(Database db) throws Exception {
    resetTabFixtureToTab0(db);
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    Session deadDungeon = newSession(CHAR_ID, ACCOUNT_ID, false, STAGE_ID, "run-stage-01-dead", 0.0);

    // 1) Baseline c76e293b7 exploit reproduction: unguarded 0xE5F2 succeeds in Stage_01 at HP=0.0
    Map<String, Object> rawOverrides = new LinkedHashMap<>();
    P12ProgressionMiscService.handleWave4(
        dao, CHAR_ID, deadDungeon, "ActorSystem", changeTabPacket(1), rawOverrides);
    dao.flush();
    int baselineTab = readTabIndex(dao, CHAR_ID);
    Map<String, Integer> baselineSkills = readActiveSkills(db, CHAR_ID);
    assertEquals(1, baselineTab, "baseline c76e293b7 reproduces unguarded tab swap to 1");
    assertEquals(10, baselineSkills.getOrDefault("Tab1SkillB", -1),
        "baseline c76e293b7 reproduces Tab1SkillB:lv10 hot-swap in dungeon death state");

    // 2) Reset fixture and execute through L059_DungeonSkillTabGateGuard -> 100% blocked
    resetTabFixtureToTab0(db);
    GateDecision decision = L059_DungeonSkillTabGateGuard.evaluateSwitch(deadDungeon, 1);
    assertFalse(decision.allowed(), "guard must reject dungeon death-state 0xE5F2");
    assertEquals(DecisionReason.REJECT_NOT_IN_VILLAGE, decision.reason(),
        "non-village dungeon state must return REJECT_NOT_IN_VILLAGE");
    assertThrowsBusinessRejection(
        () -> invokeGuardedSwitch(dao, deadDungeon, 1),
        "guarded dungeon death-state switch must throw BusinessRejectionException");
    dao.flush();
    assertEquals(0, readTabIndex(dao, CHAR_ID), "guarded rejection must keep skill_tab_index=0");
    Map<String, Integer> guardedSkills = readActiveSkills(db, CHAR_ID);
    assertEquals(5, guardedSkills.getOrDefault("Tab0SkillA", -1),
        "guarded rejection must preserve Tab0SkillA");
    assertFalse(guardedSkills.containsKey("Tab1SkillB"),
        "guarded rejection must not leak Tab1SkillB into character_skill");
  }

  private static void testBoundaryRejectionMatrix() {
    assertReason(null, 0, DecisionReason.REJECT_UNBOUND_SESSION, "null session");
    assertReason(newSession(0, ACCOUNT_ID, true, "", "", -1.0), 0,
        DecisionReason.REJECT_UNBOUND_SESSION, "characterId=0");
    assertReason(newSession(-7, ACCOUNT_ID, true, "", "", 100.0), 1,
        DecisionReason.REJECT_UNBOUND_SESSION, "characterId=-7");

    Session healthyTown = newSession(CHAR_ID, ACCOUNT_ID, true, "", "", 500.0);
    int[] badTabs = {-1, 2, 8, 9, 65535, Integer.MIN_VALUE, Integer.MAX_VALUE};
    for (int badTab : badTabs) {
      assertReason(healthyTown, badTab, DecisionReason.REJECT_UNSUPPORTED_TAB, "tab=" + badTab);
    }

    Session nonVillageLiving = newSession(CHAR_ID, ACCOUNT_ID, false, STAGE_ID, "", 1000.0);
    assertReason(nonVillageLiving, 1, DecisionReason.REJECT_NOT_IN_VILLAGE, "villageEntry=false");

    Session activeRunInTown = newSession(CHAR_ID, ACCOUNT_ID, true, "", "run-active-01", 1000.0);
    assertReason(activeRunInTown, 1, DecisionReason.REJECT_ACTIVE_DUNGEON, "dungeonRunId non-blank");

    double[] nonLivingHps = {
      0.0, -0.0, -0.0001, -0.9999, -1.0001, -2.0, -Double.MIN_VALUE,
      Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY
    };
    for (double badHp : nonLivingHps) {
      Session deadTown = newSession(CHAR_ID, ACCOUNT_ID, true, "", "", badHp);
      assertReason(deadTown, 1, DecisionReason.REJECT_NOT_LIVING, "hp=" + badHp);
    }
  }

  private static void testLivingHpParityWithSkillResetSync() throws Exception {
    Class<?> resetSyncClass = Class.forName("org.jfzr.feature.SkillResetSync");
    Method refMethod = resetSyncClass.getDeclaredMethod("hasLivingHp", double.class);
    refMethod.setAccessible(true);
    double[] samples = {
      -1.0, 0.0, -0.0, 0.0001, 1.0, 1000.0, Double.MIN_VALUE, Double.MAX_VALUE,
      -Double.MIN_VALUE, -0.5, -1.0001, -2.0, Double.NaN,
      Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY
    };
    for (double hp : samples) {
      boolean expected = (Boolean) refMethod.invoke(null, hp);
      boolean actual = L059_DungeonSkillTabGateGuard.hasLivingHp(hp);
      assertEquals(expected, actual, "hasLivingHp parity mismatch for hp=" + hp);
    }
  }

  private static void testLegitimateTownSwitchAndDerivedCleanup(Database db, Path tempDir)
      throws Exception {
    resetTabFixtureToTab0(db);
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));

    // Sentinel -1.0 (freshly logged-in town character) and blank dungeonRunId must pass 100%
    for (String runId : new String[] {null, "", "   "}) {
      Session freshTown = newSession(CHAR_ID, ACCOUNT_ID, true, "", runId, -1.0);
      assertTrue(L059_DungeonSkillTabGateGuard.evaluateSwitch(freshTown, 0).allowed(),
          "fresh town sentinel hp=-1.0 tab 0 must pass");
      assertTrue(L059_DungeonSkillTabGateGuard.evaluateSwitch(freshTown, 1).allowed(),
          "fresh town sentinel hp=-1.0 tab 1 must pass");
    }

    // Activate both SkillBlessings and SpecialAttackStateService, then perform guarded town switch
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session blessingActor = newDungeonBlessingActor(channel);
      StageCombatState combatRoom = blessingActor.stageRoom().combat();
      SkillBlessings blessings = new SkillBlessings(combatRoom, blessingActor);
      SkillBlessingBook book = buildSyntheticBlessingBook(db, tempDir, 0.03, 5.0);
      List<Packet> sent = new ArrayList<>();
      SkillCast.Contact contact = new SkillCast.Contact(1.0, "NONE", "STRIKE", BLESSING_SKILL, 1L, 0);
      blessings.paid(db, tempDir, blessingActor, contact, book, System.nanoTime(), sent::add);
      pumpChannel(channel, 90L);
      assertEquals(STAT_BASE + STAT_DELTA, blessings.panel(blessingActor, System.nanoTime()).get(STAT_KEY),
          "pre-switch blessing must boost panel stat");
      assertEquals(1, readActiveBlessingCount(CHAR_ID), "blessing must be active before tab switch");

      long nowMs = System.currentTimeMillis();
      seedActiveSpecialAttackSession(dao, CHAR_ID, nowMs);
      assertEquals(SpecialAttackStateService.State.ACTIVATED,
          SpecialAttackStateService.loadSnapshot(dao, CHAR_ID, nowMs).state(),
          "special attack session must be ACTIVATED before tab switch");

      sent.clear();
      Session livingTown = newSession(CHAR_ID, ACCOUNT_ID, true, "", "", 1000.0);
      CleanupResult cleanup = invokeGuardedSwitch(dao, livingTown, 1);
      dao.flush();

      assertEquals(1, readTabIndex(dao, CHAR_ID), "legitimate town switch must persist tab 1");
      assertEquals(10, readActiveSkills(db, CHAR_ID).getOrDefault("Tab1SkillB", -1),
          "legitimate town switch must activate Tab1SkillB:lv10");
      assertTrue(cleanup.blessingsCleared(), "cleanup must report blessingsCleared=true");
      assertTrue(cleanup.specialAttackSessionReset(), "cleanup must reset active special attack");
      assertEquals(0, readActiveBlessingCount(CHAR_ID), "active blessings must be cleared after switch");
      assertEquals(STAT_BASE, blessings.panel(blessingActor, System.nanoTime()).get(STAT_KEY),
          "panel must revert to base stat after switch cleanup");
      assertTrue(sent.size() == 2 && sent.get(0).opcode() == 0x77F7 && sent.get(1).opcode() == 8730,
          "cleanup must emit detach badge (0x77F7) and base panel (0x221A)");
      double published =
          StatusBundleCodec.parse(sent.get(1).body()).values().get(StatusBundleCodec.statusKey(STAT_KEY));
      assertEquals(STAT_BASE, published, "published panel stat must revert to base");
      assertEquals(SpecialAttackStateService.State.IDLE,
          SpecialAttackStateService.loadSnapshot(dao, CHAR_ID, nowMs + 10L).state(),
          "special attack session must reset to IDLE after switch cleanup");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testCleanupEdgeCases(Database db) {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    CleanupResult invalidChar =
        L059_DungeonSkillTabGateGuard.cleanupDerivedCombatState(dao, 0, System.currentTimeMillis());
    assertFalse(invalidChar.blessingsCleared(), "characterId <= 0 must be a safe no-op");
    assertFalse(invalidChar.specialAttackSessionReset(), "characterId <= 0 must not reset session");

    CleanupResult nullDao =
        L059_DungeonSkillTabGateGuard.cleanupDerivedCombatState(null, CHAR_ID, System.currentTimeMillis());
    assertTrue(nullDao.blessingsCleared(), "null dao still clears blessings safely");
    assertFalse(nullDao.specialAttackSessionReset(), "null dao skips special attack DB reset");

    CleanupResult idleAgain = L059_DungeonSkillTabGateGuard.cleanupDerivedCombatState(dao, CHAR_ID);
    assertTrue(idleAgain.blessingsCleared(), "idempotent cleanup succeeds");
    assertFalse(idleAgain.specialAttackSessionReset(), "already IDLE session returns false");
  }

  private static void testRandomizedAdversarialFuzz() {
    Random rng = new Random(20270101L);
    double[] hpPool = {-1.0, 0.0, -0.0, -2.0, -0.5, 1.0, 500.0, Double.NaN,
        Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
    String[] runPool = {null, "", "  ", "run-alpha", "Stage_01"};
    int[] tabPool = {-1, 0, 1, 2, 8, 9, 65535};
    int allowedCount = 0;
    int rejectedCount = 0;
    for (int i = 0; i < 2000; i++) {
      int charId = rng.nextInt(10) == 0 ? 0 : CHAR_ID;
      boolean inVillage = rng.nextBoolean();
      String runId = runPool[rng.nextInt(runPool.length)];
      double hp = hpPool[rng.nextInt(hpPool.length)];
      int tab = tabPool[rng.nextInt(tabPool.length)];
      Session s = newSession(charId, ACCOUNT_ID, inVillage, inVillage ? "" : STAGE_ID, runId, hp);
      GateDecision d = L059_DungeonSkillTabGateGuard.evaluateSwitch(s, tab);
      boolean expectedAllow =
          charId > 0
              && (tab == 0 || tab == 1)
              && inVillage
              && (runId == null || runId.isBlank())
              && (Double.isFinite(hp) && (hp > 0.0 || hp == -1.0));
      assertEquals(expectedAllow, d.allowed(), "fuzz mismatch at iter=" + i);
      if (d.allowed()) {
        allowedCount++;
      } else {
        rejectedCount++;
      }
    }
    assertTrue(allowedCount > 0 && rejectedCount > 0, "fuzz must exercise both allow and reject paths");
  }

  private static CleanupResult invokeGuardedSwitch(
      P12WaveStateDao dao, Session session, int targetTab) {
    L059_DungeonSkillTabGateGuard.requireSwitchAllowed(session, targetTab);
    Map<String, Object> overrides = new LinkedHashMap<>();
    P12ProgressionMiscService.handleWave4(
        dao, session.characterId(), session, "ActorSystem", changeTabPacket(targetTab), overrides);
    if (Integer.valueOf(1).equals(overrides.get("Result"))) {
      throw new BusinessRejectionException("underlying changeSkillTab rejected");
    }
    return L059_DungeonSkillTabGateGuard.cleanupDerivedCombatState(
        dao, session.characterId(), System.currentTimeMillis());
  }

  private static Session newSession(
      int charId, long accountId, boolean villageEntry, String stage, String runId, double hp) {
    Session session = new Session("l059-test-" + UUID.randomUUID(), null, Stage.GAME);
    session.account("l059_auditor");
    session.accountId(accountId);
    session.characterId(charId);
    session.villageEntry(villageEntry);
    session.currentStage(stage);
    session.dungeonRunId(runId);
    session.combatPlayerHp(hp);
    return session;
  }

  private static Session newDungeonBlessingActor(EmbeddedChannel channel) {
    Session actor = new Session("l059-blessing-actor", channel, Stage.GAME);
    actor.account("l059_auditor");
    actor.accountId(ACCOUNT_ID);
    actor.characterId(CHAR_ID);
    actor.playerSerial(45901);
    actor.currentStage(STAGE_ID);
    actor.dungeonRunId(UUID.randomUUID().toString());
    actor.dungeonDifficulty(0);
    actor.villageEntry(false);
    actor.actorStatusValues(Map.of(STAT_KEY, STAT_BASE, "MaxHp", 1000.0));
    actor.combatPlayerHp(1000.0);
    return actor;
  }

  private static SkillBlessingBook buildSyntheticBlessingBook(
      Database db, Path root, double delaySec, double durationSec) throws Exception {
    Class<?> rowClass = Class.forName("org.jfzr.combat.SkillBlessingBook$Row");
    Constructor<?> rowCtor = rowClass.getDeclaredConstructors()[0];
    rowCtor.setAccessible(true);
    Object row =
        rowCtor.newInstance(
            BLESSING_SKILL, "Skill.xml", "GIGONGSA", "Act1", 1, 1, 10, 4, "Hero", "Act1",
            delaySec, durationSec, "BuffL059", "Buff.xml", "icon.dds", "Test", "DeltaTest",
            STAT_KEY, STAT_DELTA);
    Class<?> entryClass = Class.forName("org.jfzr.combat.SkillBlessingBook$Entry");
    Constructor<?> entryCtor = entryClass.getDeclaredConstructors()[0];
    entryCtor.setAccessible(true);
    Object entry = entryCtor.newInstance(row, Map.of(STAT_KEY, STAT_DELTA));
    Constructor<SkillBlessingBook> bookCtor =
        SkillBlessingBook.class.getDeclaredConstructor(Database.class, Path.class, Map.class);
    bookCtor.setAccessible(true);
    return bookCtor.newInstance(db, root.toAbsolutePath().normalize(), Map.of(BLESSING_SKILL, entry));
  }

  private static void seedActiveSpecialAttackSession(
      P12WaveStateDao dao, int characterId, long nowMs) {
    SpecialAttackStateService.chargeGauge(dao, characterId, 500, nowMs);
    dao.runAtomic(
        true,
        conn -> {
          String sql =
              "UPDATE p12_special_attack_session "
                  + "SET state='ACTIVATED', activated_at_ms=?, expires_at_ms=?, updated_at=? "
                  + "WHERE character_id=?";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, nowMs);
            ps.setLong(2, nowMs + 15_000L);
            ps.setLong(3, nowMs);
            ps.setInt(4, characterId);
            ps.executeUpdate();
          }
          return null;
        });
  }

  private static int readActiveBlessingCount(int characterId) throws Exception {
    Method activeCount = SkillBlessings.class.getDeclaredMethod("activeCount", int.class);
    activeCount.setAccessible(true);
    return (Integer) activeCount.invoke(null, characterId);
  }

  private static Packet changeTabPacket(int tabIndex) {
    byte[] payload = new PacketWriter().u16(tabIndex).toByteArray();
    return new Packet(P12ProgressionMiscService.OP_CHANGE_SKILL_TAB, payload);
  }

  private static int readTabIndex(P12WaveStateDao dao, int characterId) {
    return dao.loadProgressionLevel(characterId, P12ProgressionMiscService.STATE_SKILL_TAB_INDEX, 0);
  }

  private static Map<String, Integer> readActiveSkills(Database db, int characterId) throws Exception {
    Map<String, Integer> skills = new LinkedHashMap<>();
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT skill_id, level FROM character_skill WHERE character_id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          skills.put(rs.getString(1), rs.getInt(2));
        }
      }
    }
    return skills;
  }

  private static void pumpChannel(EmbeddedChannel channel, long waitMillis) throws Exception {
    long deadline = System.nanoTime() + waitMillis * 1_000_000L;
    while (System.nanoTime() < deadline) {
      channel.runPendingTasks();
      channel.runScheduledPendingTasks();
      Thread.sleep(10L);
    }
    channel.runPendingTasks();
    channel.runScheduledPendingTasks();
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }

  private static void assertReason(
      Session session, int tabIndex, DecisionReason expected, String label) {
    GateDecision decision = L059_DungeonSkillTabGateGuard.evaluateSwitch(session, tabIndex);
    assertFalse(decision.allowed(), label + " must be rejected");
    assertEquals(expected, decision.reason(), label + " reason mismatch");
  }

  private static void assertThrowsBusinessRejection(Runnable action, String label) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + label);
  }

  private static void assertTrue(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError(msg);
    }
  }

  private static void assertFalse(boolean cond, String msg) {
    if (cond) {
      throw new AssertionError(msg);
    }
  }

  private static void assertEquals(Object expected, Object actual, String msg) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(msg + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}
