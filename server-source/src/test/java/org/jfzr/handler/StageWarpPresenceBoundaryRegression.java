// 【模块职责】验证 StageWarpPresence 的重复踏门去重、一次性建表缓存与 WriteTxn 原子回滚。
// 【上游入口与下游输出】无头隔离临时 SQLite 库直接驱动 StageWarpPresence，不依赖外部 Resource 目录。
// 【线程模型与不变量】所有测试在临时目录运行并在结束时清理内存状态与临时文件，不触碰真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整踏门落库或去重策略后运行本类核对写次数、回滚与边界。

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
      testCrossSectorFailureRollsBackPrune(db);
      testOverlappingGateExitOrder(db);
      testFailedWriteAllowsRetry(db);
      testSceneSwitchAndCharacterRowCap(db);
      testIndependentDatabaseInstancesEnsureTable(secondDb);
    } finally {
      deleteTree(tempDir);
    }
    System.out.println("STAGE_WARP_PRESENCE_BOUNDARY_OK checks=" + checks);
  }

  private static void testDuplicateReplaySuppressed(Database db) throws Exception {
    Session session = newSession("dedup", 101, "Ep01Village01", "Sector01");
    try {
      WarpGateState init = state(101L, "Ep01Village01", "Sector01", "InitGate", true, "EFF_INIT", 100L);
      check(StageWarpPresence.store(db, session, init), "initial write creates table");
      installWriteCounter(db);

      WarpGateState enter1 = state(101L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF_01", 200L);
      WarpGateState enter2 = state(101L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF_01", 201L);
      check(StageWarpPresence.store(db, session, enter1), "first stepIn=true succeeds");
      check(StageWarpPresence.store(db, session, enter2), "duplicate stepIn=true returns true");
      check(queryInt(db, "SELECT count FROM warp_write_counter WHERE id=1") == 1,
          "2 identical stepIn=true packets trigger only 1 DB write");

      WarpGateState exit1 = state(101L, "Ep01Village01", "Sector01", "WarpGate01", false, "EFF_01", 300L);
      WarpGateState exit2 = state(101L, "Ep01Village01", "Sector01", "WarpGate01", false, "EFF_01", 301L);
      check(StageWarpPresence.store(db, session, exit1), "first stepIn=false succeeds");
      check(StageWarpPresence.store(db, session, exit2), "duplicate stepIn=false returns true");
      check(queryInt(db, "SELECT count FROM warp_write_counter WHERE id=1") == 2,
          "2 identical stepIn=false packets trigger only 1 DB write");

      WarpGateState reenter = state(101L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF_01", 400L);
      check(StageWarpPresence.store(db, session, reenter), "re-enter after exit succeeds");
      check(queryInt(db, "SELECT count FROM warp_write_counter WHERE id=1") == 3,
          "re-entering same gate after exit writes to DB again");
    } finally {
      StageWarpPresence.clearCharacter(db, session);
      dropWriteCounter(db);
    }
  }

  private static void testCrossSectorFailureRollsBackPrune(Database db) throws Exception {
    Session session = newSession("txn", 102, "Ep01Village01", "Sector01");
    try {
      WarpGateState sector1 = state(102L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF_S1", 500L);
      check(StageWarpPresence.store(db, session, sector1), "Sector01 persisted");
      check(queryInt(db,
          "SELECT COUNT(*) FROM character_location_effect_state WHERE character_id=102 AND sector_id='Sector01'") == 1,
          "Sector01 row exists before switch");

      executeSql(db,
          "CREATE TRIGGER fail_sector02_insert BEFORE INSERT ON character_location_effect_state "
              + "WHEN new.character_id=102 AND new.sector_id='Sector02' "
              + "BEGIN SELECT RAISE(ABORT, 'injected Sector02 failure'); END");

      session.combatSector("Sector02");
      WarpGateState sector2 = state(102L, "Ep01Village01", "Sector02", "WarpGate02", true, "EFF_S2", 600L);
      check(!StageWarpPresence.store(db, session, sector2), "failed Sector02 store returns false");
      check(StageWarpPresence.active(102L, "Ep01Village01", "Sector02") == null,
          "ACTIVE not switched to Sector02 after failed write");
      check(queryInt(db,
          "SELECT COUNT(*) FROM character_location_effect_state WHERE character_id=102 AND sector_id='Sector01'") == 1,
          "Sector01 row preserved after WriteTxn rollback");
      check(queryInt(db,
          "SELECT COUNT(*) FROM character_location_effect_state WHERE character_id=102") == 1,
          "total persisted rows remain 1 after rollback");

      executeSql(db, "DROP TRIGGER fail_sector02_insert");
      check(StageWarpPresence.store(db, session, sector2), "Sector02 retry succeeds after trigger dropped");
      check(StageWarpPresence.active(102L, "Ep01Village01", "Sector02") != null,
          "ACTIVE switches to Sector02 on successful retry");
      check(queryInt(db,
          "SELECT COUNT(*) FROM character_location_effect_state WHERE character_id=102 AND sector_id='Sector01'") == 0,
          "Sector01 row pruned once Sector02 commits");
      check(queryInt(db,
          "SELECT COUNT(*) FROM character_location_effect_state WHERE character_id=102 AND sector_id='Sector02'") == 1,
          "Sector02 row persisted after commit");
    } finally {
      executeSql(db, "DROP TRIGGER IF EXISTS fail_sector02_insert");
      StageWarpPresence.clearCharacter(db, session);
    }
  }

  private static void testOverlappingGateExitOrder(Database db) throws Exception {
    Session session = newSession("order", 103, "Ep01Village01", "Sector01");
    try {
      check(StageWarpPresence.store(db, session,
          state(103L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF1", 700L)), "enter gate 1");
      check(StageWarpPresence.store(db, session,
          state(103L, "Ep01Village01", "Sector01", "WarpGate02", true, "EFF2", 701L)), "enter gate 2");
      installWriteCounter(db);

      check(StageWarpPresence.store(db, session,
          state(103L, "Ep01Village01", "Sector01", "WarpGate01", false, "EFF1", 702L)), "leave gate 1");
      check(StageWarpPresence.store(db, session,
          state(103L, "Ep01Village01", "Sector01", "WarpGate01", false, "EFF1", 703L)), "replay leave gate 1");
      check(queryInt(db, "SELECT count FROM warp_write_counter WHERE id=1") == 1,
          "replayed stale leave gate 1 only writes once");
      WarpGateState active = StageWarpPresence.active(103L, "Ep01Village01", "Sector01");
      check(active != null && "WarpGate02".equals(active.gateId()),
          "leaving gate 1 must not erase active gate 2");

      check(StageWarpPresence.store(db, session,
          state(103L, "Ep01Village01", "Sector01", "WarpGate02", false, "EFF2", 704L)), "leave gate 2");
      check(StageWarpPresence.active(103L, "Ep01Village01", "Sector01") == null,
          "no active gate after leaving gate 2");

      check(StageWarpPresence.store(db, session,
          state(103L, "Ep01Village01", "Sector01", "WarpGate02", true, "EFF2", 705L)), "re-enter gate 2");
      StageWarpPresence.forget(session);
      check(StageWarpPresence.active(103L, "Ep01Village01", "Sector01") == null,
          "forget releases active gate");
    } finally {
      StageWarpPresence.clearCharacter(db, session);
      dropWriteCounter(db);
    }
  }

  private static void testFailedWriteAllowsRetry(Database db) throws Exception {
    Session session = newSession("retry", 104, "Ep01Village01", "Sector01");
    try {
      check(StageWarpPresence.store(db, session,
          state(104L, "Ep01Village01", "Sector01", "WarpGate02", true, "EFF2", 800L)), "start at gate 2");
      executeSql(db,
          "CREATE TRIGGER block_gate01 BEFORE INSERT ON character_location_effect_state "
              + "WHEN new.character_id=104 AND new.gate_id='WarpGate01' AND new.step_in=1 "
              + "BEGIN SELECT RAISE(ABORT, 'blocked'); END");

      check(!StageWarpPresence.store(db, session,
          state(104L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF1", 801L)),
          "blocked gate 1 returns false");
      WarpGateState active = StageWarpPresence.active(104L, "Ep01Village01", "Sector01");
      check(active != null && "WarpGate02".equals(active.gateId()),
          "failed write keeps gate 2 active");

      executeSql(db, "DROP TRIGGER block_gate01");
      check(StageWarpPresence.store(db, session,
          state(104L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF1", 802L)),
          "retry succeeds without false dedup");
      active = StageWarpPresence.active(104L, "Ep01Village01", "Sector01");
      check(active != null && "WarpGate01".equals(active.gateId()),
          "successful retry activates gate 1");
      check(queryInt(db,
          "SELECT step_in FROM character_location_effect_state WHERE character_id=104 AND gate_id='WarpGate01'") == 1,
          "retry persisted step_in=1");
    } finally {
      executeSql(db, "DROP TRIGGER IF EXISTS block_gate01");
      StageWarpPresence.clearCharacter(db, session);
    }
  }

  private static void testSceneSwitchAndCharacterRowCap(Database db) throws Exception {
    Session session = newSession("cap", 105, "Ep01Village01", "Sector01");
    try {
      check(StageWarpPresence.store(db, session,
          state(105L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF1", 900L)), "initial stage write");

      session.currentStage("Ep02Village02");
      session.combatSector("Sector01");
      check(StageWarpPresence.store(db, session,
          state(105L, "Ep02Village02", "Sector01", "OtherStageGate", true, "EFF2", 901L)), "switch to Ep02");
      check(queryInt(db,
          "SELECT COUNT(*) FROM character_location_effect_state WHERE character_id=105 AND stage_id='Ep01Village01'") == 0,
          "old stage pruned on switch");

      session.currentStage("Ep01Village01");
      session.combatSector("Sector01");
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        for (int i = 0; i < 20; i++) {
          st.execute("INSERT OR REPLACE INTO character_location_effect_state VALUES("
              + "105,'Ep01Village01','Sector01','SyntheticGate" + i + "',1,'EFF'," + (1000L + i) + ")");
        }
      }
      check(StageWarpPresence.store(db, session,
          state(105L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF1", 2000L)),
          "return to Ep01 not falsely deduplicated");
      check(queryInt(db,
          "SELECT COUNT(*) FROM character_location_effect_state WHERE character_id=105") <= 16,
          "character rows capped at <= 16");
    } finally {
      StageWarpPresence.clearCharacter(db, session);
    }
  }

  private static void testIndependentDatabaseInstancesEnsureTable(Database secondDb) throws Exception {
    Session session = newSession("second-db", 106, "Ep01Village01", "Sector01");
    try {
      check(StageWarpPresence.store(secondDb, session,
          state(106L, "Ep01Village01", "Sector01", "WarpGate01", true, "EFF1", 3000L)),
          "second Database instance creates table independently");
      check(queryInt(secondDb,
          "SELECT COUNT(*) FROM character_location_effect_state WHERE character_id=106") == 1,
          "second Database persisted row");
    } finally {
      StageWarpPresence.clearCharacter(secondDb, session);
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

  private static void installWriteCounter(Database db) throws Exception {
    executeSql(db, "CREATE TABLE IF NOT EXISTS warp_write_counter(id INTEGER PRIMARY KEY, count INTEGER NOT NULL)");
    executeSql(db, "INSERT OR REPLACE INTO warp_write_counter(id, count) VALUES(1, 0)");
    executeSql(db, "DROP TRIGGER IF EXISTS trg_warp_count_ins");
    executeSql(db, "DROP TRIGGER IF EXISTS trg_warp_count_upd");
    executeSql(db,
        "CREATE TRIGGER trg_warp_count_ins AFTER INSERT ON character_location_effect_state "
            + "BEGIN UPDATE warp_write_counter SET count = count + 1 WHERE id=1; END");
    executeSql(db,
        "CREATE TRIGGER trg_warp_count_upd AFTER UPDATE ON character_location_effect_state "
            + "BEGIN UPDATE warp_write_counter SET count = count + 1 WHERE id=1; END");
  }

  private static void dropWriteCounter(Database db) throws Exception {
    executeSql(db, "DROP TRIGGER IF EXISTS trg_warp_count_ins");
    executeSql(db, "DROP TRIGGER IF EXISTS trg_warp_count_upd");
    executeSql(db, "DROP TABLE IF EXISTS warp_write_counter");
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
