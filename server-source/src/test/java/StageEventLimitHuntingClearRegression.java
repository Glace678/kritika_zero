// 【模块职责】定向回归验证 StageEventLimitStore 移除无战斗实例放行后门与 dungeonRunId 单局防重约束。
// 【上游入口与下游输出】通过 P12WaveRouter 派发在线 0x81A0/0xEB76 报文并校验落库会话、账本、配额与经验金币。
// 【线程模型与不变量】单 JVM 隔离临时 SQLite 库与 EmbeddedChannel，测试结束恢复时钟并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更狩猎准入、清场授权或 run_id 迁移后必须运行本定向回归。

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.world.stage.UniversalStageCatalog;

public final class StageEventLimitHuntingClearRegression {
  private static int assertions;

  private StageEventLimitHuntingClearRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("StageEventLimit hunting clear regression failed: " + label);
    }
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int sequence) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) sequence;
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return body;
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled, "dispatched op=0x" + Integer.toHexString(opcode));
    check(sink.size() == 1, "single reply for op=0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    return P12BinaryWireCodec.decodeS2c(schema.s2cOpcode(), sink.get(0).body());
  }

  private static int asInt(Map<String, Object> decoded, String key) {
    Object value = decoded.get(key);
    check(value instanceof Number, "expected int field " + key);
    return ((Number) value).intValue();
  }

  private static long readCharacterLong(Database db, int charId, String column) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT " + column + " FROM game_character WHERE id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character row exists for " + charId);
        return rs.getLong(1);
      }
    }
  }

  private static String readSessionState(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT state FROM g12_npc_hunting_session WHERE character_id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static int countLedgerRows(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM g12_npc_hunting_reward_ledger WHERE character_id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static List<String> readLedgerRunIds(Database db, int charId) throws Exception {
    List<String> runIds = new ArrayList<>();
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT run_id FROM g12_npc_hunting_reward_ledger "
                    + "WHERE character_id = ? ORDER BY granted_at ASC, started_at ASC")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          runIds.add(rs.getString(1));
        }
      }
    }
    return runIds;
  }

  private static void markBossSettled(Session session, int bossSerial) throws Exception {
    String stageId = session.currentStage();
    session.combatSector("SectorBoss");
    session.combatBossSector(true);
    Path xmlRoot = Files.createTempDirectory("jfzr-sel-boss-xml-");
    try {
      Path dbDir = xmlRoot.resolve("Common/Database");
      Path stageDir = dbDir.resolve("Stage");
      Files.createDirectories(stageDir);
      Files.writeString(
          stageDir.resolve(stageId + ".xml"),
          "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
              + "<Id value=\"" + stageId + "\"/><StageType value=\"Normal\"/>"
              + "<StartingSectorId value=\"SectorBoss\"/><StartingPosition value=\"(0,0)\"/>"
              + "<Level value=\"1\"/><Sectors><item type=\"Apple::Sdb::Sector\">"
              + "<Id value=\"SectorBoss\"/><SectorPath value=\"/Test/SB\"/>"
              + "<SectorCenterPosition value=\"(0,0,0)\"/><IsBossSector value=\"true\"/>"
              + "</item></Sectors></item></Stage></allm>");
      Files.writeString(
          dbDir.resolve("StageList.xml"),
          "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/"
              + stageId + ".xml\"/></StageList></allm>");
      UniversalStageCatalog catalog = UniversalStageCatalog.load(xmlRoot);
      session.stageRoom().waves().bind(session, catalog, System.nanoTime());
    } finally {
      try (var walk = Files.walk(xmlRoot)) {
        walk.sorted(Comparator.reverseOrder()).forEach(path -> {
          try {
            Files.deleteIfExists(path);
          } catch (Exception ignored) {
          }
        });
      }
    }
    session.stageRoom().combat().setBossSerial(bossSerial);
    session.stageRoom().combat().onMonsterDeath(session, bossSerial);
    check(session.stageRoom().combat().settlementDone(), "boss death marks settlementDone=true");
  }

  private static void resetForNewRun(Session session, String stageKey, String newRunId) {
    session.stageRoom().combat().resetSectorClear();
    session.clearedSectors().clear();
    session.combatHits(0);
    session.combatBossSector(false);
    session.currentStage(stageKey);
    session.dungeonRunId(newRunId);
  }

  private static void verifyOnlineBypassClosedAndRunIdEnforced() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-sel-hunt-clear-");
    Path dbPath = dir.resolve("hunting.db");
    Database db = new Database(dbPath.toString());
    EmbeddedChannel channel = new EmbeddedChannel();
    Instant t0 = Instant.parse("2026-12-29T10:00:00Z");
    StageEventLimitStore.useClock(Clock.fixed(t0, ZoneOffset.UTC));
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS game_character ("
                + "id INTEGER PRIMARY KEY, account_id INTEGER, level INTEGER, "
                + "exp INTEGER NOT NULL DEFAULT 0, gold INTEGER NOT NULL DEFAULT 0)");
        st.execute(
            "INSERT OR REPLACE INTO game_character(id, account_id, level, exp, gold) "
                + "VALUES (501, 9501, 60, 0, 0)");
        st.execute("CREATE TABLE IF NOT EXISTS StageInfo (Id TEXT PRIMARY KEY, StageType TEXT)");
        st.execute("INSERT OR REPLACE INTO StageInfo(Id, StageType) VALUES ('Ep04Stage01', 'STAGE')");
      }
      StageEventLimitStore.configureStageLimitRule(dao, "Event_HuntGuard", 5, 10, true, 1);

      Session online = new Session("sel-online-501", channel, null);
      online.characterId(501);
      online.accountId(9501L);
      online.playerSerial(5010);
      online.account("OnlineGuard");

      byte[] stageBody = RoleListBuilder.wstr("Event_HuntGuard");
      byte[] clearBody = new PacketWriter().u32(0).toByteArray();
      int seq = 1;

      // 断言 1：无 dungeonRunId 且未刷怪时，0x81A0 拒绝且不扣配额；即使 DB 存在活跃会话，满 5s 后 0xEB76(0) 软拒绝，超 2 次归档 FAILED
      online.currentStage("Event_HuntGuard");
      online.dungeonRunId(null);
      Map<String, Object> noRunStart = dispatchAndDecode(
          db,
          online,
          P12CombatStageService.OP_START_EVENT_STAGE,
          wrapNativeEnvelope(P12CombatStageService.OP_START_EVENT_STAGE, stageBody, seq++));
      check(Boolean.FALSE.equals(noRunStart.get("IsValidationPass")),
          "online 0x81A0 without dungeonRunId rejected");
      check(StageEventLimitStore.listAccountLimits(dao, 9501L, t0).dailyUsed().isEmpty(),
          "rejected 0x81A0 without dungeonRunId consumes no quota");

      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "INSERT INTO g12_npc_hunting_session "
                  + "(character_id, stage_key, state, started_at, ended_at, run_id) "
                  + "VALUES (?, ?, 'ACTIVE', ?, 0, '')")) {
        ps.setInt(1, 501);
        ps.setString(2, "Event_HuntGuard");
        ps.setLong(3, t0.toEpochMilli());
        ps.executeUpdate();
      }
      StageEventLimitStore.useClock(
          Clock.fixed(t0.plusMillis(StageEventLimitStore.MIN_NPC_HUNTING_CLEAR_MS), ZoneOffset.UTC));
      for (int attempt = 1; attempt <= StageEventLimitStore.MAX_ONLINE_SOFT_REJECTS; attempt++) {
        Map<String, Object> softReject = dispatchAndDecode(
            db,
            online,
            P12CombatStageService.OP_NPC_HUNTING_END,
            wrapNativeEnvelope(P12CombatStageService.OP_NPC_HUNTING_END, clearBody, seq++));
        check(asInt(softReject, "EndType") == 1,
            "zero-kill without combat instance soft-rejected attempt " + attempt);
        check("ACTIVE".equals(readSessionState(db, 501)),
            "session remains ACTIVE within MAX_ONLINE_SOFT_REJECTS attempt " + attempt);
      }
      Map<String, Object> thirdSoftReject = dispatchAndDecode(
          db,
          online,
          P12CombatStageService.OP_NPC_HUNTING_END,
          wrapNativeEnvelope(P12CombatStageService.OP_NPC_HUNTING_END, clearBody, seq++));
      check(asInt(thirdSoftReject, "EndType") == 1
          && "FAILED".equals(readSessionState(db, 501))
          && readCharacterLong(db, 501, "exp") == 0L
          && readCharacterLong(db, 501, "gold") == 0L
          && dao.loadProgressionLevel(501, "npc_hunting_clears", 0) == 0
          && countLedgerRows(db, 501) == 0,
          "exceeding MAX_ONLINE_SOFT_REJECTS archives session FAILED with zero reward");

      // 断言 2：有效 dungeonRunId 通过 0x81A0，settlementDone=true 且满 5s 后 0xEB76(0) 成功发奖并写入带 run_id 账本
      Instant t1 = t0.plusSeconds(20);
      StageEventLimitStore.useClock(Clock.fixed(t1, ZoneOffset.UTC));
      resetForNewRun(online, "Event_HuntGuard", "run-guard-001");
      Map<String, Object> validStart = dispatchAndDecode(
          db,
          online,
          P12CombatStageService.OP_START_EVENT_STAGE,
          wrapNativeEnvelope(P12CombatStageService.OP_START_EVENT_STAGE, stageBody, seq++));
      check(Boolean.TRUE.equals(validStart.get("IsValidationPass")),
          "online 0x81A0 with valid fresh dungeonRunId succeeds");

      markBossSettled(online, 8501);
      StageEventLimitStore.useClock(
          Clock.fixed(t1.plusMillis(StageEventLimitStore.MIN_NPC_HUNTING_CLEAR_MS), ZoneOffset.UTC));
      Map<String, Object> validClear = dispatchAndDecode(
          db,
          online,
          P12CombatStageService.OP_NPC_HUNTING_END,
          wrapNativeEnvelope(P12CombatStageService.OP_NPC_HUNTING_END, clearBody, seq++));
      long singleExp = StageEventLimitStore.BASE_HUNTING_CLEAR_EXP;
      long singleGold = StageEventLimitStore.BASE_HUNTING_CLEAR_GOLD;
      check(asInt(validClear, "EndType") == 0
          && dao.loadProgressionLevel(501, "npc_hunting_clears", 0) == 1
          && readCharacterLong(db, 501, "exp") == singleExp
          && readCharacterLong(db, 501, "gold") == singleGold
          && countLedgerRows(db, 501) == 1
          && List.of("run-guard-001").equals(readLedgerRunIds(db, 501)),
          "legitimate clear with settlementDone=true grants once and persists run_id");

      // 断言 3：同一 dungeonRunId 在 settlementDone=true 或 !clearedSectors.isEmpty() 原地重发 0x81A0 被拒且不扣配额
      Map<String, Object> replaySettled = dispatchAndDecode(
          db,
          online,
          P12CombatStageService.OP_START_EVENT_STAGE,
          wrapNativeEnvelope(P12CombatStageService.OP_START_EVENT_STAGE, stageBody, seq++));
      check(Boolean.FALSE.equals(replaySettled.get("IsValidationPass")),
          "0x81A0 rejected when combat.settlementDone() is true");

      // 即使换一个新 runId，只要 clearedSectors 非空，原地 0x81A0 也必须被拒绝
      online.stageRoom().combat().resetSectorClear();
      online.dungeonRunId("run-guard-cleared-sector-only");
      online.clearedSectors().add("Sector01");
      Map<String, Object> replayClearedSector = dispatchAndDecode(
          db,
          online,
          P12CombatStageService.OP_START_EVENT_STAGE,
          wrapNativeEnvelope(P12CombatStageService.OP_START_EVENT_STAGE, stageBody, seq++));
      check(Boolean.FALSE.equals(replayClearedSector.get("IsValidationPass")),
          "0x81A0 rejected when clearedSectors is non-empty");

      // 即使清空房间清场态，只要复用已领奖的 run-guard-001，0x81A0 仍被账本查重拒绝
      resetForNewRun(online, "Event_HuntGuard", "run-guard-001");
      Map<String, Object> replayRewardedRun = dispatchAndDecode(
          db,
          online,
          P12CombatStageService.OP_START_EVENT_STAGE,
          wrapNativeEnvelope(P12CombatStageService.OP_START_EVENT_STAGE, stageBody, seq++));
      check(Boolean.FALSE.equals(replayRewardedRun.get("IsValidationPass")),
          "0x81A0 rejected when run_id already exists in reward ledger");

      StageEventLimitStore.AccountStageLimitSnapshot quotaAfterReplays =
          StageEventLimitStore.listAccountLimits(dao, 9501L, t1);
      check(Integer.valueOf(1).equals(quotaAfterReplays.dailyUsed().get("Event_HuntGuard"))
          && Integer.valueOf(1).equals(quotaAfterReplays.weeklyUsed().get("Event_HuntGuard")),
          "rejected in-place 0x81A0 replays do not deduct daily/weekly quota");

      // 断言 4：直接构造新 started_at 活跃会话但复用已领奖 run_id 时，0xEB76(0) 不得重复写账本或再次发奖
      Instant t2 = t1.plusSeconds(40);
      StageEventLimitStore.useClock(Clock.fixed(t2, ZoneOffset.UTC));
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "UPDATE g12_npc_hunting_session "
                  + "SET state = 'ACTIVE', started_at = ?, ended_at = 0, run_id = ? "
                  + "WHERE character_id = ?")) {
        ps.setLong(1, t2.toEpochMilli());
        ps.setString(2, "run-guard-001");
        ps.setInt(3, 501);
        check(ps.executeUpdate() == 1, "injected duplicate-run active session row");
      }
      markBossSettled(online, 8502);
      StageEventLimitStore.useClock(
          Clock.fixed(t2.plusMillis(StageEventLimitStore.MIN_NPC_HUNTING_CLEAR_MS), ZoneOffset.UTC));
      dispatchAndDecode(
          db,
          online,
          P12CombatStageService.OP_NPC_HUNTING_END,
          wrapNativeEnvelope(P12CombatStageService.OP_NPC_HUNTING_END, clearBody, seq++));
      check(readCharacterLong(db, 501, "exp") == singleExp
          && readCharacterLong(db, 501, "gold") == singleGold
          && countLedgerRows(db, 501) == 1
          && dao.loadProgressionLevel(501, "npc_hunting_clears", 0) == 1,
          "partial unique index blocks duplicate ledger write and reward for same run_id");

      // 断言 5：切换新 dungeonRunId 并清空清场态后，0x81A0 -> 5s -> 0xEB76(0)（清区+命中证明）正常通过并按新 run_id 记账发奖
      Instant t3 = t2.plusSeconds(30);
      StageEventLimitStore.useClock(Clock.fixed(t3, ZoneOffset.UTC));
      resetForNewRun(online, "Event_HuntGuard", "run-guard-002");
      Map<String, Object> secondStart = dispatchAndDecode(
          db,
          online,
          P12CombatStageService.OP_START_EVENT_STAGE,
          wrapNativeEnvelope(P12CombatStageService.OP_START_EVENT_STAGE, stageBody, seq++));
      check(Boolean.TRUE.equals(secondStart.get("IsValidationPass")),
          "fresh dungeonRunId run-guard-002 admitted by 0x81A0");

      // 同时验证 run_id 不一致触发硬拒绝并归档 FAILED（用独立 run-guard-mismatch 测试后再开 run-guard-002）
      online.dungeonRunId("run-guard-wrong");
      StageEventLimitStore.useClock(
          Clock.fixed(t3.plusMillis(StageEventLimitStore.MIN_NPC_HUNTING_CLEAR_MS), ZoneOffset.UTC));
      Map<String, Object> mismatchEnd = dispatchAndDecode(
          db,
          online,
          P12CombatStageService.OP_NPC_HUNTING_END,
          wrapNativeEnvelope(P12CombatStageService.OP_NPC_HUNTING_END, clearBody, seq++));
      check(asInt(mismatchEnd, "EndType") == 1 && "FAILED".equals(readSessionState(db, 501)),
          "mismatched dungeonRunId triggers HARD_REJECT_FAIL_SESSION");

      // 重新以干净的 run-guard-002 开局并使用清区 + combatHits > 0 + 无活怪证明通关
      Instant t4 = t3.plusSeconds(30);
      StageEventLimitStore.useClock(Clock.fixed(t4, ZoneOffset.UTC));
      resetForNewRun(online, "Event_HuntGuard", "run-guard-002");
      Map<String, Object> cleanSecondStart = dispatchAndDecode(
          db,
          online,
          P12CombatStageService.OP_START_EVENT_STAGE,
          wrapNativeEnvelope(P12CombatStageService.OP_START_EVENT_STAGE, stageBody, seq++));
      check(Boolean.TRUE.equals(cleanSecondStart.get("IsValidationPass")),
          "run-guard-002 re-admitted after mismatch FAILED archive");

      online.clearedSectors().add("Sector01");
      online.combatHits(3);
      StageEventLimitStore.useClock(
          Clock.fixed(t4.plusMillis(StageEventLimitStore.MIN_NPC_HUNTING_CLEAR_MS), ZoneOffset.UTC));
      Map<String, Object> secondClear = dispatchAndDecode(
          db,
          online,
          P12CombatStageService.OP_NPC_HUNTING_END,
          wrapNativeEnvelope(P12CombatStageService.OP_NPC_HUNTING_END, clearBody, seq++));
      check(asInt(secondClear, "EndType") == 0
          && dao.loadProgressionLevel(501, "npc_hunting_clears", 0) == 2
          && readCharacterLong(db, 501, "exp") == singleExp * 2L
          && readCharacterLong(db, 501, "gold") == singleGold * 2L
          && countLedgerRows(db, 501) == 2
          && List.of("run-guard-001", "run-guard-002").equals(readLedgerRunIds(db, 501)),
          "new dungeonRunId with cleared sector & combatHits succeeds and writes second ledger row");
    } finally {
      StageEventLimitStore.resetClock();
      channel.finishAndReleaseAll();
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyLegacySchemaMigrationIdempotent() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-sel-legacy-migrate-");
    Path dbPath = dir.resolve("legacy.db");
    Database db = new Database(dbPath.toString());
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      // 断言 6：模拟缺少 run_id 列的旧表，验证 ensureSchema 幂等补列并创建部分唯一索引
      st.execute(
          "CREATE TABLE g12_npc_hunting_session ("
              + "character_id INTEGER PRIMARY KEY, "
              + "stage_key TEXT NOT NULL, "
              + "state TEXT NOT NULL, "
              + "started_at INTEGER NOT NULL, "
              + "ended_at INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE g12_npc_hunting_reward_ledger ("
              + "character_id INTEGER NOT NULL, "
              + "stage_key TEXT NOT NULL, "
              + "started_at INTEGER NOT NULL, "
              + "exp_granted INTEGER NOT NULL, "
              + "gold_granted INTEGER NOT NULL, "
              + "granted_at INTEGER NOT NULL, "
              + "PRIMARY KEY (character_id, stage_key, started_at))");
      st.execute(
          "INSERT INTO g12_npc_hunting_session (character_id, stage_key, state, started_at, ended_at) "
              + "VALUES (701, 'Event_Legacy', 'ENDED', 1000, 2000)");
      st.execute(
          "INSERT INTO g12_npc_hunting_reward_ledger "
              + "(character_id, stage_key, started_at, exp_granted, gold_granted, granted_at) "
              + "VALUES (701, 'Event_Legacy', 1000, 2000, 5000, 2000)");

      StageEventLimitStore.ensureSchema(conn);
      StageEventLimitStore.ensureSchema(conn);

      check(hasColumn(conn, "g12_npc_hunting_session", "run_id"),
          "legacy g12_npc_hunting_session migrated with run_id column");
      check(hasColumn(conn, "g12_npc_hunting_reward_ledger", "run_id"),
          "legacy g12_npc_hunting_reward_ledger migrated with run_id column");
      check(hasIndex(conn, "idx_g12_npc_hunting_reward_ledger_run"),
          "partial unique index idx_g12_npc_hunting_reward_ledger_run created");

      // 兼容既有显式列名写入（不传 run_id，如 L084_EventLimitTxnGuard）
      st.execute(
          "INSERT INTO g12_npc_hunting_session (character_id, stage_key, state, started_at, ended_at) "
              + "VALUES (702, 'Event_Legacy', 'ACTIVE', 3000, 0)");
      try (ResultSet rs = st.executeQuery(
          "SELECT run_id FROM g12_npc_hunting_session WHERE character_id = 702")) {
        check(rs.next() && "".equals(rs.getString(1)),
            "legacy explicit-column INSERT defaults run_id to empty string");
      }
      // 离线多条 run_id='' 账本记录仍按原主键兼容共存
      st.execute(
          "INSERT INTO g12_npc_hunting_reward_ledger "
              + "(character_id, stage_key, started_at, exp_granted, gold_granted, granted_at) "
              + "VALUES (701, 'Event_Legacy', 4000, 2000, 5000, 5000)");
      try (ResultSet rs = st.executeQuery(
          "SELECT COUNT(*) FROM g12_npc_hunting_reward_ledger WHERE character_id = 701 AND run_id = ''")) {
        check(rs.next() && rs.getInt(1) == 2,
            "partial unique index allows multiple offline empty-run_id ledger rows");
      }
    } finally {
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static boolean hasColumn(Connection conn, String table, String column) throws Exception {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString(2))) {
          return true;
        }
      }
      return false;
    }
  }

  private static boolean hasIndex(Connection conn, String indexName) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = ? LIMIT 1")) {
      ps.setString(1, indexName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  public static void main(String[] args) throws Exception {
    verifyOnlineBypassClosedAndRunIdEnforced();
    verifyLegacySchemaMigrationIdempotent();
    System.out.println(
        "{\"stageEventLimitHuntingClearAssertions\":" + assertions + ",\"status\":\"PASS\"}");
  }
}
