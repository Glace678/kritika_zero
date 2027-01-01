// 【模块职责】验证 L025ChaosTowerSettlementGuard 的 0x3BBF 模式互斥守卫与混沌之塔 20 层终层入榜适配。
// 【上游入口与下游输出】构造独立临时 SQLite 库与模拟 Session，验证防二次结算拦截、难度 fail-closed 与优胜写入。
// 【线程模型与不变量】单 JVM 隔离临时目录，测试结束清理临时库，不改动任何共享核心文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L025ChaosTowerSettlementGuard 逻辑后同步运行本测试与 L025ChaosTowerRankServiceTest。

package org.jfzr.expansion.l025;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import org.jfzr.balance.RunMetrics;
import org.jfzr.combat.ChaosTower;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l025.L025ChaosTowerRankService.ChaosTowerRankEntry;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L025ChaosTowerSettlementGuardTest {
  private static int assertions;

  private L025ChaosTowerSettlementGuardTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L025ChaosTowerSettlementGuardTest failed: " + label);
    }
  }

  private static Session newSession(int characterId, String currentStage, int difficulty) {
    Session session = new Session("l025-guard-test-" + characterId, new EmbeddedChannel(), Stage.GAME);
    session.characterId(characterId);
    session.currentStage(currentStage);
    session.dungeonDifficulty(difficulty);
    return session;
  }

  private static void verifyIsChaosTowerStage() {
    check(L025ChaosTowerSettlementGuard.isChaosTowerStage(ChaosTower.ID),
        "exact ChaosTower_Rank matched");
    check(L025ChaosTowerSettlementGuard.isChaosTowerStage("chaostower_rank"),
        "lowercase chaostower_rank matched");
    check(L025ChaosTowerSettlementGuard.isChaosTowerStage("  CHAOSTOWER_RANK  "),
        "trimmed uppercase CHAOSTOWER_RANK matched");
    check(!L025ChaosTowerSettlementGuard.isChaosTowerStage(null), "null stage not tower");
    check(!L025ChaosTowerSettlementGuard.isChaosTowerStage(""), "empty stage not tower");
    check(!L025ChaosTowerSettlementGuard.isChaosTowerStage("   "), "blank stage not tower");
    check(!L025ChaosTowerSettlementGuard.isChaosTowerStage("Ep01Stage01"), "normal stage not tower");
    check(!L025ChaosTowerSettlementGuard.isChaosTowerStage("Arena_01"), "arena stage not tower");
    check(!L025ChaosTowerSettlementGuard.isChaosTowerStage("MonsterWave_01"), "wave stage not tower");
    check(!L025ChaosTowerSettlementGuard.isChaosTowerStage("ChaosTower_Rank_Extra"),
        "prefix-only stage not tower");
  }

  private static void verifyAllowStageClearPacket() {
    // 1. Direct ChaosTower_Rank stageId rejected even with null or non-tower session
    check(!L025ChaosTowerSettlementGuard.allowStageClearPacket(null, ChaosTower.ID),
        "null session + ChaosTower_Rank rejected");
    check(!L025ChaosTowerSettlementGuard.allowStageClearPacket(null, "  chaostower_rank "),
        "null session + case-variant ChaosTower_Rank rejected");

    Session towerSession = newSession(101, ChaosTower.ID, 4);
    check(!L025ChaosTowerSettlementGuard.allowStageClearPacket(towerSession, ChaosTower.ID),
        "tower session + ChaosTower_Rank rejected");
    // Spoofed normal stageId while session is still in ChaosTower_Rank must also be rejected
    check(!L025ChaosTowerSettlementGuard.allowStageClearPacket(towerSession, "Ep01Stage01"),
        "tower session + spoofed normal stageId rejected");
    check(!L025ChaosTowerSettlementGuard.allowStageClearPacket(towerSession, null),
        "tower session + null stageId rejected");

    // 2. Normal dungeon, arena, monster wave, and null session with normal stage allowed
    Session normalSession = newSession(102, "Ep01Stage01", 1);
    check(L025ChaosTowerSettlementGuard.allowStageClearPacket(normalSession, "Ep01Stage01"),
        "normal dungeon allowed");

    Session arenaSession = newSession(103, "Arena_Normal", 4);
    check(L025ChaosTowerSettlementGuard.allowStageClearPacket(arenaSession, "Arena_Normal"),
        "arena stage allowed");

    Session waveSession = newSession(104, "MonsterWave_Stage01", 2);
    check(L025ChaosTowerSettlementGuard.allowStageClearPacket(waveSession, "MonsterWave_Stage01"),
        "monster wave allowed");

    check(L025ChaosTowerSettlementGuard.allowStageClearPacket(null, "Ep02Stage03"),
        "null session + normal stage allowed");
  }

  private static void verifyResolveRankDifficulty() {
    Session s4 = newSession(201, ChaosTower.ID, 4);
    Session s109 = newSession(202, ChaosTower.ID, 109);
    Session sBad = newSession(203, ChaosTower.ID, 99);

    check(L025ChaosTowerSettlementGuard.resolveRankDifficulty(4, sBad) == 4,
        "valid explicit tier 4 preferred");
    check(L025ChaosTowerSettlementGuard.resolveRankDifficulty(109, s4) == 109,
        "valid explicit tier 109 preferred over session 4");
    check(L025ChaosTowerSettlementGuard.resolveRankDifficulty(1009, null) == 1009,
        "valid explicit tier 1009 with null session");
    check(L025ChaosTowerSettlementGuard.resolveRankDifficulty(0, s109) == 109,
        "invalid tier 0 falls back to valid session 109");
    check(L025ChaosTowerSettlementGuard.resolveRankDifficulty(1, s4) == 4,
        "invalid tier 1 falls back to valid session 4");
    check(L025ChaosTowerSettlementGuard.resolveRankDifficulty(0, sBad) == -1,
        "both invalid returns -1 (fail-closed)");
    check(L025ChaosTowerSettlementGuard.resolveRankDifficulty(1, sBad) == -1,
        "tier=1 + session=99 returns -1");
    check(L025ChaosTowerSettlementGuard.resolveRankDifficulty(2, null) == -1,
        "tier=2 + null session returns -1");
    check(L025ChaosTowerSettlementGuard.resolveRankDifficulty(99, sBad) == -1,
        "tier=99 + session=99 returns -1");
  }

  private static void verifyRecordTowerTerminalClear(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("l025_settlement_guard.db");
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE game_character ("
                + "id INTEGER PRIMARY KEY, "
                + "name TEXT NOT NULL, "
                + "class_id INTEGER NOT NULL DEFAULT 0, "
                + "level INTEGER NOT NULL DEFAULT 1)");
        st.execute(
            "INSERT INTO game_character (id, name, class_id, level) VALUES "
                + "(701, 'TowerLegend', 9, 70)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session towerSession = newSession(701, ChaosTower.ID, 109);
      RunMetrics.Snapshot metrics1 = new RunMetrics.Snapshot(50, 3, 0, 12_000L, "S", "S");
      RunMetrics.Snapshot metricsWorse = new RunMetrics.Snapshot(40, 5, 1, 9_000L, "A", "A");
      RunMetrics.Snapshot metricsBetter = new RunMetrics.Snapshot(60, 1, 0, 15_000L, "SS", "SS");

      // 1. Reject invalid difficulties (0, 1, 2, 99) when session difficulty is also invalid
      Session badDiffSession = newSession(701, ChaosTower.ID, 2);
      check(!L025ChaosTowerSettlementGuard.recordTowerTerminalClear(
          db, dao, badDiffSession, 0, 70, 60_000L, metrics1), "reject difficulty=0");
      check(!L025ChaosTowerSettlementGuard.recordTowerTerminalClear(
          db, dao, badDiffSession, 1, 70, 60_000L, metrics1), "reject difficulty=1");
      check(!L025ChaosTowerSettlementGuard.recordTowerTerminalClear(
          db, dao, badDiffSession, 2, 70, 60_000L, metrics1), "reject difficulty=2");
      check(!L025ChaosTowerSettlementGuard.recordTowerTerminalClear(
          db, dao, badDiffSession, 99, 70, 60_000L, metrics1), "reject difficulty=99");

      // 2. Reject sub-second elapsedMs (< 1000ms) and non-tower session / invalid charId
      check(!L025ChaosTowerSettlementGuard.recordTowerTerminalClear(
          db, dao, towerSession, 109, 70, 0L, metrics1), "reject elapsedMs=0");
      check(!L025ChaosTowerSettlementGuard.recordTowerTerminalClear(
          db, dao, towerSession, 109, 70, 999L, metrics1), "reject elapsedMs=999");
      check(!L025ChaosTowerSettlementGuard.recordTowerTerminalClear(
          db, dao, towerSession, 109, 70, -500L, metrics1), "reject negative elapsedMs");

      Session normalSession = newSession(701, "Ep01Stage01", 109);
      check(!L025ChaosTowerSettlementGuard.recordTowerTerminalClear(
          db, dao, normalSession, 109, 70, 45_000L, metrics1), "reject non-tower session");
      Session badCharSession = newSession(0, ChaosTower.ID, 109);
      check(!L025ChaosTowerSettlementGuard.recordTowerTerminalClear(
          db, dao, badCharSession, 109, 70, 45_000L, metrics1), "reject charId=0");
      check(!L025ChaosTowerSettlementGuard.recordTowerTerminalClear(
          db, dao, null, 109, 70, 45_000L, metrics1), "reject null session");

      // 3. Valid terminal clear forces clearFloor=20 and reads game_character profile
      check(L025ChaosTowerSettlementGuard.recordTowerTerminalClear(
          db, dao, towerSession, 109, 60, 45_000L, metrics1), "valid terminal clear accepted");
      ChaosTowerRankEntry entry1 = L025ChaosTowerRankService.queryMyRank(dao, 109, 701);
      check(entry1 != null
          && entry1.clearFloor() == L025ChaosTowerRankService.MAX_CLEAR_FLOOR
          && entry1.clearFloor() == 20
          && "TowerLegend".equals(entry1.playerName())
          && entry1.classType() == 9
          && entry1.level() == 70
          && entry1.scorePoint() == 12_000
          && entry1.clearTimeMs() == 45_000L,
          "terminal clear recorded floor=20 with game_character profile");

      // 4. Worse repeat clear rejected; better clear overwrites
      check(!L025ChaosTowerSettlementGuard.recordTowerTerminalClear(
          db, dao, towerSession, 109, 70, 30_000L, metricsWorse), "worse score clear rejected");
      check(L025ChaosTowerSettlementGuard.recordTowerTerminalClear(
          db, dao, towerSession, 109, 70, 40_000L, metricsBetter), "better score clear accepted");
      ChaosTowerRankEntry entry2 = L025ChaosTowerRankService.queryMyRank(dao, 109, 701);
      check(entry2 != null && entry2.clearFloor() == 20 && entry2.scorePoint() == 15_000
          && entry2.clearTimeMs() == 40_000L, "better clear retained");

      // 5. Null dao with non-null db works (creates P12WaveStateDao internally) and null metrics OK
      check(L025ChaosTowerSettlementGuard.recordTowerTerminalClear(
          db, null, towerSession, 4, 70, 50_000L, null), "null dao + null metrics diff=4 accepted");
      ChaosTowerRankEntry entry4 = L025ChaosTowerRankService.queryMyRank(dao, 4, 701);
      check(entry4 != null && entry4.clearFloor() == 20 && entry4.scorePoint() == 0
          && entry4.clearTimeMs() == 50_000L, "diff=4 isolated with floor=20");
    }

    // 6. Closed DB exception is caught and isolated (does not throw to break TowerSettlement)
    Database closedDb = new Database(tempDir.resolve("l025_closed.db").toString());
    P12WaveStateDao closedDao = new P12WaveStateDao(closedDb);
    closedDb.close();
    Session towerSession = newSession(701, ChaosTower.ID, 4);
    check(!L025ChaosTowerSettlementGuard.recordTowerTerminalClear(
        closedDb, closedDao, towerSession, 4, 70, 30_000L, null),
        "closed DB exception isolated and returns false");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l025-chaos-settlement-guard-");
    try {
      verifyIsChaosTowerStage();
      verifyAllowStageClearPacket();
      verifyResolveRankDifficulty();
      verifyRecordTowerTerminalClear(tempDir);
      System.out.println(
          "{\"l025ChaosTowerSettlementGuardAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      try (var stream = Files.walk(tempDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
          try {
            Files.deleteIfExists(path);
          } catch (Exception ignored) {
            // Best-effort cleanup of temp test directory
          }
        });
      }
    }
  }
}
