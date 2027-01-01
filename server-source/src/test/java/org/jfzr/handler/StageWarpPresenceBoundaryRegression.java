// 【模块职责】验证 StageWarpPresence 的内存态权威存储、重复去重、交叠离门、跨图清理与高频交替防抖。
// 【上游入口与下游输出】无头隔离测试直接驱动 StageWarpPresence，核对零 SQLite 写入与会话态边界。
// 【线程模型与不变量】所有测试在临时目录运行并在结束时清理内存状态与临时文件，不触碰真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整防抖窗口或会话态去重策略后运行本类核对全部边界。

package org.jfzr.handler;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.handler.StageSectorRouter.WarpGateState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageWarpPresenceBoundaryRegression {
  private static int checks;

  private StageWarpPresenceBoundaryRegression() {}

  private static void check(boolean condition, String label) {
    checks++;
    if (!condition) {
      throw new AssertionError("StageWarpPresenceBoundaryRegression failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("stage-warp-presence-regression-");
    Path dbPath = tempDir.resolve("warp_presence.db");
    Path secondDbPath = tempDir.resolve("warp_presence_second.db");
    try (Database db = new Database(dbPath.toString());
        Database secondDb = new Database(secondDbPath.toString())) {
      testDuplicateReplaySuppressed(db);
      testCrossSectorSwitchAndZeroDbIo(db);
      testOverlappingGateExitOrder(db);
      testReconnectSessionIsolationAndGuards(db);
      testSceneSwitchAndClearCharacter(db);
      testIndependentSessionsAndNullDatabase(secondDb);
      testHighFrequencyAlternatingFlipDebounced(db);
    } finally {
      deleteTree(tempDir);
    }
    System.out.println("STAGE_WARP_PRESENCE_BOUNDARY_OK checks=" + checks);
  }

  private static void testDuplicateReplaySuppressed(Database db) throws Exception {
    Session session = newSession("dedup", 101, "Ep01Village01", "Sector01");
    try {
      WarpGateState init =
          state(101L, "Ep01Village01", "Sector01", "InitGate", true, "EFF_INIT", 100L);
      check(StageWarpPresence.store(db, session, init), "initial store succeeds in memory");
      check(!tableExists(db, "character_location_effect_state"),
          "initial store must not create character_location_effect_state table");
      check(StageWarpPresence.transitionCount(101L) == 1L, "initial store records 1 transition");

      WarpGateState enter1 =
          state(101L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF_01", 200L);
      WarpGateState enter2 =
          state(101L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF_01", 201L);
      check(StageWarpPresence.store(db, session, enter1), "first stepIn=true succeeds");
      check(StageWarpPresence.store(db, session, enter2), "duplicate stepIn=true returns true");
      check(StageWarpPresence.transitionCount(101L) == 2L,
          "2 identical stepIn=true packets trigger only 1 state transition");
      WarpGateState active = StageWarpPresence.active(101L, "Ep01Village01", "Sector01");
      check(active != null && "WarpGate01".equals(active.gateId()),
          "active state points to WarpGate01 after duplicate enter");

      long exitAt = 200L + StageWarpPresence.MIN_FLIP_INTERVAL_MS;
      WarpGateState exit1 =
          state(101L, "Ep01Village01", "Sector01", "WarpGate01", false, "EFF_01", exitAt);
      WarpGateState exit2 =
          state(101L, "Ep01Village01", "Sector01", "WarpGate01", false, "EFF_01", exitAt + 1L);
      check(StageWarpPresence.store(db, session, exit1), "first stepIn=false succeeds");
      check(StageWarpPresence.store(db, session, exit2), "duplicate stepIn=false returns true");
      check(StageWarpPresence.transitionCount(101L) == 3L,
          "2 identical stepIn=false packets trigger only 1 state transition");
      check(StageWarpPresence.active(101L, "Ep01Village01", "Sector01") == null,
          "active state cleared after stepIn=false");

      long reenterAt = exitAt + StageWarpPresence.MIN_FLIP_INTERVAL_MS;
      WarpGateState reenter =
          state(101L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF_01", reenterAt);
      check(StageWarpPresence.store(db, session, reenter), "re-enter after exit succeeds");
      check(StageWarpPresence.transitionCount(101L) == 4L,
          "re-entering same gate after exit increments transition count");
      check(!tableExists(db, "character_location_effect_state"),
          "no SQLite table created across duplicate and re-enter flow");
    } finally {
      StageWarpPresence.clearCharacter(db, session);
    }
  }

  private static void testCrossSectorSwitchAndZeroDbIo(Database db) throws Exception {
    Session session = newSession("sector-switch", 102, "Ep01Village01", "Sector01");
    installLegacyTableWithWriteCounter(db);
    try {
      executeSql(db,
          "CREATE TRIGGER fail_any_legacy_insert BEFORE INSERT ON character_location_effect_state "
              + "BEGIN SELECT RAISE(ABORT, 'must not write SQLite'); END");

      WarpGateState sector1 =
          state(102L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF_S1", 500L);
      check(StageWarpPresence.store(db, session, sector1),
          "Sector01 stored in memory even when legacy table aborts writes");
      WarpGateState active1 = StageWarpPresence.active(102L, "Ep01Village01", "Sector01");
      check(active1 != null && "WarpGate01".equals(active1.gateId()),
          "Sector01 active before switch");

      session.combatSector("Sector02");
      check(StageWarpPresence.active(102L, "Ep01Village01", "Sector01") == null,
          "Sector01 active automatically invalidated once session moves to Sector02");

      WarpGateState sector2 =
          state(102L, "Ep01Village01", "Sector02", "WarpGate02", false, "EFF_S2", 505L);
      check(StageWarpPresence.store(db, session, sector2),
          "cross-sector flip bypasses old sector debounce window");

      WarpGateState sector2Enter =
          state(102L, "Ep01Village01", "Sector02", "WarpGate02", true, "EFF_S2",
              505L + StageWarpPresence.MIN_FLIP_INTERVAL_MS);
      check(StageWarpPresence.store(db, session, sector2Enter),
          "Sector02 enter succeeds after cooldown");
      WarpGateState active2 = StageWarpPresence.active(102L, "Ep01Village01", "Sector02");
      check(active2 != null && "WarpGate02".equals(active2.gateId()),
          "ACTIVE switches to Sector02");
      check(queryInt(db, "SELECT count FROM warp_write_counter WHERE id=1") == 0,
          "cross-sector transitions perform 0 SQLite writes");
    } finally {
      executeSql(db, "DROP TRIGGER IF EXISTS fail_any_legacy_insert");
      StageWarpPresence.clearCharacter(db, session);
      dropLegacyTableAndWriteCounter(db);
    }
  }

  private static void testOverlappingGateExitOrder(Database db) throws Exception {
    Session session = newSession("order", 103, "Ep01Village01", "Sector01");
    try {
      check(StageWarpPresence.store(db, session,
          state(103L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF1", 700L)),
          "enter gate 1");
      check(StageWarpPresence.store(db, session,
          state(103L, "Ep01Village01", "Sector01", "WarpGate02", true, "EFF2", 701L)),
          "enter gate 2 immediately without false flip debounce");
      long beforeStaleLeave = StageWarpPresence.transitionCount(103L);

      long leaveGate1At = 701L + StageWarpPresence.MIN_FLIP_INTERVAL_MS;
      check(StageWarpPresence.store(db, session,
          state(103L, "Ep01Village01", "Sector01", "WarpGate01", false, "EFF1", leaveGate1At)),
          "leave gate 1");
      check(StageWarpPresence.store(db, session,
          state(103L, "Ep01Village01", "Sector01", "WarpGate01", false, "EFF1", leaveGate1At + 1L)),
          "replay leave gate 1");
      check(StageWarpPresence.transitionCount(103L) == beforeStaleLeave + 1L,
          "replayed stale leave gate 1 only transitions once");
      WarpGateState active = StageWarpPresence.active(103L, "Ep01Village01", "Sector01");
      check(active != null && "WarpGate02".equals(active.gateId()),
          "leaving gate 1 must not erase active gate 2");

      check(StageWarpPresence.store(db, session,
          state(103L, "Ep01Village01", "Sector01", "WarpGate02", false, "EFF2", leaveGate1At + 2L)),
          "leave gate 2");
      check(StageWarpPresence.active(103L, "Ep01Village01", "Sector01") == null,
          "no active gate after leaving gate 2");

      long reenterAt = leaveGate1At + 2L + StageWarpPresence.MIN_FLIP_INTERVAL_MS;
      check(StageWarpPresence.store(db, session,
          state(103L, "Ep01Village01", "Sector01", "WarpGate02", true, "EFF2", reenterAt)),
          "re-enter gate 2");
      StageWarpPresence.forget(session);
      check(StageWarpPresence.active(103L, "Ep01Village01", "Sector01") == null,
          "forget releases active gate");
      check(StageWarpPresence.transitionCount(103L) == 0L,
          "forget releases character presence entry");
    } finally {
      StageWarpPresence.clearCharacter(db, session);
    }
  }

  private static void testReconnectSessionIsolationAndGuards(Database db) throws Exception {
    Session oldSession = newSession("reconnect-old", 104, "Ep01Village01", "Sector01");
    Session newSession = newSession("reconnect-new", 104, "Ep01Village01", "Sector01");
    try {
      check(!StageWarpPresence.store(db, null,
          state(104L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF1", 800L)),
          "null session rejected");
      check(!StageWarpPresence.store(db, oldSession, null), "null state rejected");

      check(StageWarpPresence.store(db, oldSession,
          state(104L, "Ep01Village01", "Sector01", "WarpGate02", true, "EFF2", 800L)),
          "old session enters gate 2");
      check(StageWarpPresence.store(db, newSession,
          state(104L, "Ep01Village01", "Sector01", "WarpGate01", false, "EFF1", 805L)),
          "reconnected session is not blocked by old session debounce");
      check(StageWarpPresence.store(db, newSession,
          state(104L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF1",
              805L + StageWarpPresence.MIN_FLIP_INTERVAL_MS)),
          "reconnected session activates gate 1");

      StageWarpPresence.forget(oldSession);
      StageWarpPresence.clearCharacter(db, oldSession);
      WarpGateState active = StageWarpPresence.active(104L, "Ep01Village01", "Sector01");
      check(active != null && "WarpGate01".equals(active.gateId()),
          "closing old session must not erase reconnected session active gate");
    } finally {
      StageWarpPresence.clearCharacter(db, newSession);
      StageWarpPresence.clearCharacter(db, oldSession);
    }
  }

  private static void testSceneSwitchAndClearCharacter(Database db) throws Exception {
    Session session = newSession("scene-switch", 105, "Ep01Village01", "Sector01");
    installLegacyTableWithWriteCounter(db);
    try {
      executeSql(db,
          "CREATE TRIGGER fail_any_legacy_delete BEFORE DELETE ON character_location_effect_state "
              + "BEGIN SELECT RAISE(ABORT, 'clearCharacter must not delete SQLite'); END");

      check(StageWarpPresence.store(db, session,
          state(105L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF1", 900L)),
          "initial stage store");

      session.currentStage("Ep02Village02");
      session.combatSector("Sector01");
      check(StageWarpPresence.active(105L, "Ep01Village01", "Sector01") == null,
          "old stage inactive after stage switch");
      check(StageWarpPresence.store(db, session,
          state(105L, "Ep02Village02", "Sector01", "OtherStageGate", true, "EFF2", 901L)),
          "switch to Ep02");
      WarpGateState ep02Active = StageWarpPresence.active(105L, "Ep02Village02", "Sector01");
      check(ep02Active != null && "OtherStageGate".equals(ep02Active.gateId()),
          "Ep02 active gate set");

      session.currentStage("Ep01Village01");
      session.combatSector("Sector01");
      long beforeReturn = StageWarpPresence.transitionCount(105L);
      check(StageWarpPresence.store(db, session,
          state(105L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF1", 902L)),
          "return to Ep01 not falsely deduplicated");
      check(StageWarpPresence.transitionCount(105L) == beforeReturn + 1L,
          "return to Ep01 records new transition");

      StageWarpPresence.clearCharacter(db, session);
      check(StageWarpPresence.active(105L, "Ep01Village01", "Sector01") == null,
          "clearCharacter clears in-memory state");
      check(queryInt(db, "SELECT count FROM warp_write_counter WHERE id=1") == 0,
          "scene switch and clearCharacter trigger 0 SQLite writes");
    } finally {
      executeSql(db, "DROP TRIGGER IF EXISTS fail_any_legacy_delete");
      StageWarpPresence.clearCharacter(db, session);
      dropLegacyTableAndWriteCounter(db);
    }
  }

  private static void testIndependentSessionsAndNullDatabase(Database secondDb) throws Exception {
    Session sessionA = newSession("char-a", 106, "Ep01Village01", "Sector01");
    Session sessionB = newSession("char-b", 107, "Ep01Village01", "Sector01");
    try {
      check(StageWarpPresence.store(null, sessionA,
          state(106L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF1", 3000L)),
          "null database still stores in memory");
      check(StageWarpPresence.store(secondDb, sessionB,
          state(107L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF1", 3000L)),
          "second character stores independently");
      check(!StageWarpPresence.store(null, sessionA,
          state(106L, "Ep01Village01", "Sector01", "WarpGate01", false, "EFF1", 3010L)),
          "char A rapid flip is debounced");
      check(StageWarpPresence.store(secondDb, sessionB,
          state(107L, "Ep01Village01", "Sector01", "WarpGate01", false, "EFF1",
              3000L + StageWarpPresence.MIN_FLIP_INTERVAL_MS)),
          "char B cooldown is independent of char A");
      check(!tableExists(secondDb, "character_location_effect_state"),
          "secondDb never creates character_location_effect_state");
    } finally {
      StageWarpPresence.clearCharacter(null, sessionA);
      StageWarpPresence.clearCharacter(secondDb, sessionB);
    }
  }

  private static void testHighFrequencyAlternatingFlipDebounced(Database db) throws Exception {
    Session session = newSession("flap-flood", 108, "Ep01Village01", "Sector01");
    installLegacyTableWithWriteCounter(db);
    try {
      int broadcastAllowed = 0;
      int suppressed = 0;
      long baseTs = 5000L;
      for (int i = 0; i < 20; i++) {
        boolean stepIn = (i % 2) == 0;
        long ts = baseTs + (i * 5L);
        boolean ok = StageWarpPresence.store(
            db, session, state(108L, "Ep01Village01", "Sector01", "WarpGate01", stepIn, "EFF", ts));
        if (ok) {
          broadcastAllowed++;
        } else {
          suppressed++;
        }
      }
      check(broadcastAllowed == 1,
          "20 alternating true/false packets in 100ms allow only 1 initial broadcast");
      check(suppressed == 19,
          "19 rapid alternating packets in 100ms are absorbed by debounce");
      check(StageWarpPresence.transitionCount(108L) == 1L,
          "high-frequency alternation mutates state only once");
      WarpGateState active = StageWarpPresence.active(108L, "Ep01Village01", "Sector01");
      check(active != null && active.stepIn() && "WarpGate01".equals(active.gateId()),
          "active state remains locked on initial stepIn=true during flood");
      check(queryInt(db, "SELECT count FROM warp_write_counter WHERE id=1") == 0,
          "20 alternating packets trigger 0 SQLite writes");

      long boundaryBefore = baseTs + StageWarpPresence.MIN_FLIP_INTERVAL_MS - 1L;
      check(!StageWarpPresence.store(db, session,
          state(108L, "Ep01Village01", "Sector01", "WarpGate01", false, "EFF", boundaryBefore)),
          "flip at MIN_FLIP_INTERVAL_MS - 1 is still debounced");

      long boundaryExact = baseTs + StageWarpPresence.MIN_FLIP_INTERVAL_MS;
      check(StageWarpPresence.store(db, session,
          state(108L, "Ep01Village01", "Sector01", "WarpGate01", false, "EFF", boundaryExact)),
          "flip at exact MIN_FLIP_INTERVAL_MS is accepted");
      check(StageWarpPresence.active(108L, "Ep01Village01", "Sector01") == null,
          "active state cleared once cooldown elapsed");
      check(StageWarpPresence.transitionCount(108L) == 2L,
          "post-cooldown exit increments transition count to 2");

      check(!StageWarpPresence.store(db, session,
          state(108L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF", boundaryExact + 10L)),
          "immediate bounce-back after accepted exit is debounced");
      check(StageWarpPresence.active(108L, "Ep01Village01", "Sector01") == null,
          "active state stays null during post-exit debounce");

      long reenterTs = boundaryExact + StageWarpPresence.MIN_FLIP_INTERVAL_MS;
      check(StageWarpPresence.store(db, session,
          state(108L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF", reenterTs)),
          "re-enter succeeds after full cooldown");
      check(StageWarpPresence.transitionCount(108L) == 3L,
          "re-enter increments transition count to 3");

      check(StageWarpPresence.store(db, session,
          state(108L, "Ep01Village01", "Sector01", "WarpGate01", false, "EFF", 1000L)),
          "backward clock jump does not permanently wedge warp presence");
      check(queryInt(db, "SELECT count FROM warp_write_counter WHERE id=1") == 0,
          "entire high-frequency debounce suite triggers 0 SQLite writes");
    } finally {
      StageWarpPresence.clearCharacter(db, session);
      dropLegacyTableAndWriteCounter(db);
    }
  }

  private static Session newSession(String id, int characterId, String stage, String sector) {
    Session session = new Session(id, new EmbeddedChannel(), Stage.GAME);
    session.characterId(characterId);
    session.currentStage(stage);
    session.combatSector(sector);
    return session;
  }

  private static WarpGateState state(
      long characterId, String stage, String sector, String gate, boolean stepIn, String effect, long ts) {
    return new WarpGateState(characterId, stage, sector, gate, stepIn, effect, ts);
  }

  private static void installLegacyTableWithWriteCounter(Database db) throws Exception {
    executeSql(db,
        "CREATE TABLE IF NOT EXISTS character_location_effect_state("
            + "character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, sector_id TEXT NOT NULL,"
            + "gate_id TEXT NOT NULL, step_in INTEGER NOT NULL, location_effect TEXT NOT NULL,"
            + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, stage_id, sector_id, gate_id))");
    executeSql(db, "CREATE TABLE IF NOT EXISTS warp_write_counter(id INTEGER PRIMARY KEY, count INTEGER NOT NULL)");
    executeSql(db, "INSERT OR REPLACE INTO warp_write_counter(id, count) VALUES(1, 0)");
    executeSql(db, "DROP TRIGGER IF EXISTS trg_warp_count_ins");
    executeSql(db, "DROP TRIGGER IF EXISTS trg_warp_count_upd");
    executeSql(db, "DROP TRIGGER IF EXISTS trg_warp_count_del");
    executeSql(db,
        "CREATE TRIGGER trg_warp_count_ins AFTER INSERT ON character_location_effect_state "
            + "BEGIN UPDATE warp_write_counter SET count = count + 1 WHERE id=1; END");
    executeSql(db,
        "CREATE TRIGGER trg_warp_count_upd AFTER UPDATE ON character_location_effect_state "
            + "BEGIN UPDATE warp_write_counter SET count = count + 1 WHERE id=1; END");
    executeSql(db,
        "CREATE TRIGGER trg_warp_count_del AFTER DELETE ON character_location_effect_state "
            + "BEGIN UPDATE warp_write_counter SET count = count + 1 WHERE id=1; END");
  }

  private static void dropLegacyTableAndWriteCounter(Database db) throws Exception {
    executeSql(db, "DROP TRIGGER IF EXISTS trg_warp_count_ins");
    executeSql(db, "DROP TRIGGER IF EXISTS trg_warp_count_upd");
    executeSql(db, "DROP TRIGGER IF EXISTS trg_warp_count_del");
    executeSql(db, "DROP TABLE IF EXISTS warp_write_counter");
    executeSql(db, "DROP TABLE IF EXISTS character_location_effect_state");
  }

  private static boolean tableExists(Database db, String table) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='" + table + "'")) {
      return rs.next();
    }
  }

  private static void executeSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static int queryInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
