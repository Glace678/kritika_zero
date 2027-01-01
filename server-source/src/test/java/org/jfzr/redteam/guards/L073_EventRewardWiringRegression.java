/* 【模块职责】端到端验证 0x1B0B 驻村领奖、0x3458 小游戏领奖与 0xEB76 狩猎通关的 L073 守卫接线、满额回滚与复式账本闭环。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中驱动三条现网路由，核验伪造参数拒绝、满金回滚与 economy_double_entry_journal 借贷平衡。
 * 【线程模型与不变量】所有用例独占临时数据库并在退出前关闭批引擎与清理临时目录；不污染全局时钟或会话状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更三条活动/狩猎发金链路后运行 java -ea org.jfzr.redteam.guards.L073_EventRewardWiringRegression。
 */

package org.jfzr.redteam.guards;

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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12MinigameEventService;
import org.jfzr.feature.P12SocialActivityEventService;
import org.jfzr.feature.P12WaveHandlers;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.world.stage.UniversalStageCatalog;

/** L073 三条发金链路（0x1B0B / 0x3458 / 0xEB76）端到端接线验收回归。 */
public final class L073_EventRewardWiringRegression {
  private static int assertions;

  private L073_EventRewardWiringRegression() {}

  public static void main(String[] args) throws Exception {
    verifyParkingVillage0x1B0BEndToEnd();
    verifyGenericMinigame0x3458EndToEnd();
    verifyNpcHunting0xEB76EndToEnd();
    System.out.println(
        "{\"l073WiringAssertions\":" + assertions + ",\"status\":\"PASS\"}");
  }

  private static void verifyParkingVillage0x1B0BEndToEnd() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l073-1b0b-");
    Path dbPath = dir.resolve("parking.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedEventWorld(db, 1001, 10_000L);
        seedEventWorld(db, 1002, Integer.MAX_VALUE - 100L);
        P12WaveStateDao dao = new P12WaveStateDao(db);
        P12EventConfigStore.configureWindow(
            dao, P12SocialActivityEventService.EVENT_KEY_PARKING_VILLAGE, true, 0L, 0L);

        Session hero = offlineSession("l073-1b0b-hero", 1001, 2001L);
        long now = System.currentTimeMillis();

        // 0s elapsed with forged stayMinutes=60 -> rejected
        P12SocialActivityEventService.recordVillageEntry(1001, now);
        Map<String, Object> r0 = invokeWave(
            dao, hero, P12EventSessionService.OP_EVENT_PARKING_VILLAGE, u32(60));
        check(asInt(r0, "Result") == 1, "0x1B0B 0s stay with forged 60 rejected");
        check(readGold(db, 1001) == 10_000L, "0x1B0B 0s stay leaves gold unchanged");
        check(countTableRows(db, "p12_parking_village_claim") == 0, "0x1B0B 0s stay writes 0 claim rows");
        check(countJournalRows(db, "character:1001", P12EventSessionService.OP_EVENT_PARKING_VILLAGE) == 0,
            "0x1B0B 0s stay writes 0 journal rows");

        // 59s elapsed with forged stayMinutes=60 -> rejected
        P12SocialActivityEventService.recordVillageEntry(1001, System.currentTimeMillis() - 59_000L);
        Map<String, Object> r59 = invokeWave(
            dao, hero, P12EventSessionService.OP_EVENT_PARKING_VILLAGE, u32(60));
        check(asInt(r59, "Result") == 1, "0x1B0B 59s stay with forged 60 rejected");
        check(readGold(db, 1001) == 10_000L, "0x1B0B 59s stay leaves gold unchanged");

        // >= 60s elapsed -> approved, +600 gold, 2 balanced journal rows
        P12SocialActivityEventService.recordVillageEntry(1001, System.currentTimeMillis() - 65_000L);
        Map<String, Object> rOk = invokeWave(
            dao, hero, P12EventSessionService.OP_EVENT_PARKING_VILLAGE, u32(0));
        check(asInt(rOk, "Result") == 0, "0x1B0B >=60s authoritative stay succeeds");
        check(readGold(db, 1001) == 10_600L, "0x1B0B grants +600 gold");
        check(countJournalRows(db, "character:1001", P12EventSessionService.OP_EVENT_PARKING_VILLAGE) == 2,
            "0x1B0B writes 2 double-entry journal rows");
        check(sumJournalDelta(db, "character:1001", P12EventSessionService.OP_EVENT_PARKING_VILLAGE) == 0L,
            "0x1B0B journal net delta is 0");

        // Wallet near Integer.MAX_VALUE -> full rollback
        Session capped = offlineSession("l073-1b0b-cap", 1002, 2002L);
        P12SocialActivityEventService.recordVillageEntry(1002, System.currentTimeMillis() - 65_000L);
        Map<String, Object> rCap = invokeWave(
            dao, capped, P12EventSessionService.OP_EVENT_PARKING_VILLAGE, u32(60));
        check(asInt(rCap, "Result") == 1, "0x1B0B wallet ceiling overflow rejected");
        check(readGold(db, 1002) == Integer.MAX_VALUE - 100L, "0x1B0B overflow preserves wallet");
        check(countJournalRows(db, "character:1002", P12EventSessionService.OP_EVENT_PARKING_VILLAGE) == 0,
            "0x1B0B overflow leaves 0 journal rows");
      } finally {
        P12SocialActivityEventService.clearVillageEntry(1001);
        P12SocialActivityEventService.clearVillageEntry(1002);
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyGenericMinigame0x3458EndToEnd() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l073-3458-");
    Path dbPath = dir.resolve("minigame.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedEventWorld(db, 2001, 10_000L);
        seedEventWorld(db, 2002, Integer.MAX_VALUE - 100L);
        P12WaveStateDao dao = new P12WaveStateDao(db);
        P12EventConfigStore.configureWindow(
            dao, P12MinigameEventService.EVENT_KEY_GENERIC_MINIGAME, true, 0L, 0L);

        Session hero = offlineSession("l073-3458-hero", 2001, 3001L);
        Session otherSession = offlineSession("l073-3458-other", 2001, 3001L);
        long t0 = System.currentTimeMillis();

        // Start play at t0
        setMinigameClock(t0);
        Map<String, Object> play = invokeWave(
            dao, hero, P12EventSessionService.OP_EVENT_MINIGAME_PLAY, u32(1));
        check(asInt(play, "Result") == 0, "0xBFD4 starts generic minigame");
        long goldAfterPlay = readGold(db, 2001);

        // 0ms instant submission with score=100000 -> rejected
        Map<String, Object> instant = invokeWave(
            dao, hero, P12EventSessionService.OP_EVENT_MINIGAME_REWARD, u32(100_000));
        check(asInt(instant, "Result") == 1, "0x3458 0ms score=100000 rejected");
        check(readGold(db, 2001) == goldAfterPlay, "0x3458 instant reject preserves gold");
        check(countTableRows(db, "p12_minigame_reward_claim") == 0, "0x3458 instant reject writes 0 claims");

        // Elapsed 2s but score=100000 exceeds rate cap -> rejected
        setMinigameClock(t0 + 2_000L);
        Map<String, Object> speedHack = invokeWave(
            dao, hero, P12EventSessionService.OP_EVENT_MINIGAME_REWARD, u32(100_000));
        check(asInt(speedHack, "Result") == 1, "0x3458 score exceeding rate cap rejected");

        // Cross-session without valid clear token -> rejected
        setMinigameClock(t0 + 4_000L);
        Map<String, Object> crossSess = invokeWave(
            dao, otherSession, P12EventSessionService.OP_EVENT_MINIGAME_REWARD, u32(500));
        check(asInt(crossSess, "Result") == 1, "0x3458 cross-session without clear token rejected");
        check(countTableRows(db, "p12_minigame_reward_claim") == 0, "0x3458 cross-session rolled back claim");

        // Legitimate elapsed + valid score + owning session -> +600 gold + 2 balanced journal rows
        Map<String, Object> ok = invokeWave(
            dao, hero, P12EventSessionService.OP_EVENT_MINIGAME_REWARD, u32(500));
        check(asInt(ok, "Result") == 0, "0x3458 legitimate reward succeeds");
        check(readGold(db, 2001) == goldAfterPlay + P12MinigameEventService.GENERIC_GOLD_REWARD,
            "0x3458 grants +600 gold");
        check(countJournalRows(db, "character:2001", P12EventSessionService.OP_EVENT_MINIGAME_REWARD) == 2,
            "0x3458 writes 2 double-entry journal rows");
        check(sumJournalDelta(db, "character:2001", P12EventSessionService.OP_EVENT_MINIGAME_REWARD) == 0L,
            "0x3458 journal net delta is 0");

        // Replay -> rejected
        Map<String, Object> replay = invokeWave(
            dao, hero, P12EventSessionService.OP_EVENT_MINIGAME_REWARD, u32(500));
        check(asInt(replay, "Result") == 1, "0x3458 replay rejected");
      } finally {
        resetMinigameClock();
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyNpcHunting0xEB76EndToEnd() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l073-eb76-");
    Path dbPath = dir.resolve("hunting.db");
    EmbeddedChannel chNoCombat = new EmbeddedChannel();
    EmbeddedChannel chOverflow = new EmbeddedChannel();
    EmbeddedChannel chValid = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedEventWorld(db, 3001, 10_000L);
        seedEventWorld(db, 3002, Integer.MAX_VALUE - 100L);
        seedEventWorld(db, 3003, 10_000L);
        P12WaveStateDao dao = new P12WaveStateDao(db);
        StageEventLimitStore.configureStageLimitRule(dao, "Event_L073Trial", 5, 20, true, 25);

        Instant base = Instant.parse("2026-12-30T10:00:00Z");
        StageEventLimitStore.useClock(Clock.fixed(base, ZoneOffset.UTC));
        byte[] stageBody = RoleListBuilder.wstr("Event_L073Trial");

        // 1) Online without combat instance -> soft-rejected, then STATE_FAILED after MAX_ONLINE_SOFT_REJECTS
        Session s1 = onlineSession("l073-eb76-s1", chNoCombat, 3001, 4001L);
        check(Boolean.TRUE.equals(dispatchOnline(db, s1, P12CombatStageService.OP_START_EVENT_STAGE, stageBody, 1)
            .get("IsValidationPass")), "0x81A0 opens hunting session for s1");
        s1.currentStage("Event_L073Trial");
        StageEventLimitStore.useClock(Clock.fixed(base.plusSeconds(10), ZoneOffset.UTC));
        for (int i = 0; i <= StageEventLimitStore.MAX_ONLINE_SOFT_REJECTS; i++) {
          Map<String, Object> rej = dispatchOnline(
              db, s1, P12CombatStageService.OP_NPC_HUNTING_END, u32(0), 2 + i);
          check(asInt(rej, "EndType") == 1, "0xEB76 online without combat instance rejected #" + i);
        }
        check("FAILED".equals(readHuntingState(db, 3001)),
            "0xEB76 transitions to STATE_FAILED after exceeding MAX_ONLINE_SOFT_REJECTS");
        check(countHuntingRewardRows(db, 3001) == 0, "0xEB76 rejected writes 0 hunting reward rows");
        check(countJournalRows(db, "character:3001", P12CombatStageService.OP_NPC_HUNTING_END) == 0,
            "0xEB76 rejected writes 0 journal rows");

        // 2) Wallet near Integer.MAX_VALUE with valid combat -> full rollback, no silent gold loss
        StageEventLimitStore.useClock(Clock.fixed(base, ZoneOffset.UTC));
        Session s2 = onlineSession("l073-eb76-s2", chOverflow, 3002, 4002L);
        check(Boolean.TRUE.equals(dispatchOnline(db, s2, P12CombatStageService.OP_START_EVENT_STAGE, stageBody, 1)
            .get("IsValidationPass")), "0x81A0 opens hunting session for s2");
        attachSettledBossCombat(s2, "Event_L073Trial", "run-3002", 30029);
        StageEventLimitStore.useClock(Clock.fixed(base.plusSeconds(10), ZoneOffset.UTC));
        Map<String, Object> overflowRes = dispatchOnline(
            db, s2, P12CombatStageService.OP_NPC_HUNTING_END, u32(0), 2);
        check(asInt(overflowRes, "EndType") == 1, "0xEB76 wallet ceiling overflow returns EndType=1");
        check(readGold(db, 3002) == Integer.MAX_VALUE - 100L, "0xEB76 overflow preserves wallet");
        check(countHuntingRewardRows(db, 3002) == 0, "0xEB76 overflow rolls back g12_npc_hunting_reward_ledger");
        check("ACTIVE".equals(readHuntingState(db, 3002)), "0xEB76 overflow preserves ACTIVE hunting session");
        check(countJournalRows(db, "character:3002", P12CombatStageService.OP_NPC_HUNTING_END) == 0,
            "0xEB76 overflow leaves 0 journal rows");

        // 3) Legitimate clear with combat proof & sufficient wallet -> tier 3 (+15000 gold) + 2 balanced journal rows
        StageEventLimitStore.useClock(Clock.fixed(base, ZoneOffset.UTC));
        Session s3 = onlineSession("l073-eb76-s3", chValid, 3003, 4003L);
        check(Boolean.TRUE.equals(dispatchOnline(db, s3, P12CombatStageService.OP_START_EVENT_STAGE, stageBody, 1)
            .get("IsValidationPass")), "0x81A0 opens hunting session for s3");
        attachSettledBossCombat(s3, "Event_L073Trial", "run-3003", 30039);
        StageEventLimitStore.useClock(Clock.fixed(base.plusSeconds(10), ZoneOffset.UTC));
        Map<String, Object> validRes = dispatchOnline(
            db, s3, P12CombatStageService.OP_NPC_HUNTING_END, u32(0), 2);
        check(asInt(validRes, "EndType") == 0, "0xEB76 legitimate clear returns EndType=0");
        long expectedGold = 10_000L + StageEventLimitStore.BASE_HUNTING_CLEAR_GOLD * 3L;
        check(readGold(db, 3003) == expectedGold, "0xEB76 grants BASE_HUNTING_CLEAR_GOLD * tier");
        check(countHuntingRewardRows(db, 3003) == 1, "0xEB76 writes 1 hunting reward row");
        check(countJournalRows(db, "character:3003", P12CombatStageService.OP_NPC_HUNTING_END) == 2,
            "0xEB76 writes 2 double-entry journal rows");
        check(sumJournalDelta(db, "character:3003", P12CombatStageService.OP_NPC_HUNTING_END) == 0L,
            "0xEB76 journal net delta is 0");
      } finally {
        StageEventLimitStore.resetClock();
        chNoCombat.finishAndReleaseAll();
        chOverflow.finishAndReleaseAll();
        chValid.finishAndReleaseAll();
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static void seedEventWorld(Database db, int charId, long gold) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
              + "enhance_level INTEGER NOT NULL DEFAULT 0, durability REAL NOT NULL DEFAULT 100, "
              + "grade TEXT NOT NULL DEFAULT 'NORMAL', option_choice TEXT NOT NULL DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
      st.execute("INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES ('GeneralInfo_CN.xml', 1, 24, 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL)");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES ('MATERIAL', 2, 'ROLE')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
              + "MaxStackCount INTEGER NOT NULL, MaxPossessionLimit INTEGER NOT NULL, "
              + "Grade TEXT NOT NULL, EquipInfo_MaxDurability REAL NOT NULL)");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo VALUES (1, 'Event_Bind_EnhanceStone', 'MATERIAL', 999, 999, 'NORMAL', 100)");
      long accId = charId + 1000L;
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR IGNORE INTO account(id, login) VALUES (?, ?)")) {
        ps.setLong(1, accId);
        ps.setString(2, "Acc" + charId);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO game_character(id, account_id, slot_index, name, level, exp, gold, dia, updated_at) "
              + "VALUES (?, ?, 0, ?, 60, 0, ?, 0, datetime('now'))")) {
        ps.setInt(1, charId);
        ps.setLong(2, accId);
        ps.setString(3, "Hero" + charId);
        ps.setLong(4, gold);
        ps.executeUpdate();
      }
    }
  }

  private static Session offlineSession(String id, int charId, long accId) {
    Session s = new Session(id, null, null);
    s.characterId(charId);
    s.accountId(accId);
    s.account("Acc" + charId);
    s.playerSerial(charId * 10);
    return s;
  }

  private static Session onlineSession(String id, EmbeddedChannel ch, int charId, long accId) {
    Session s = new Session(id, ch, null);
    s.characterId(charId);
    s.accountId(accId);
    s.account("Acc" + charId);
    s.playerSerial(charId * 10);
    return s;
  }

  private static Map<String, Object> invokeWave(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    return P12WaveHandlers.applyBusinessLogic(
        dao, session, P12BinaryWireCodec.route(opcode), new Packet(opcode, body));
  }

  private static Map<String, Object> dispatchOnline(
      Database db, Session session, int opcode, byte[] payload, int seq) {
    byte[] wrapped = wrapNativeEnvelope(opcode, payload, seq);
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, session, new Packet(opcode, wrapped), sink::add);
    check(sink.size() == 1, "expected 1 reply for op=0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int seq) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = (byte) (seq & 0xFF);
    byte[] frame = new PacketWriter()
        .u16(FrameCodec.HEADER_LEN + body.length)
        .u16(FrameCodec.HASH_NETSTREAM)
        .u16(opcode)
        .bytes(payload)
        .u8(seq & 0xFF)
        .toByteArray();
    int crc = 0;
    for (byte b : frame) {
      crc ^= (b & 0xFF) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static void attachSettledBossCombat(
      Session session, String stageId, String runId, int bossSerial) throws Exception {
    session.currentStage(stageId);
    session.dungeonRunId(runId);
    session.dungeonRunStartedAtMillis(System.currentTimeMillis() - 15_000L);
    var combat = session.stageRoom().combat();
    combat.resetSectorClear();
    session.combatSector("SectorBoss");
    session.combatBossSector(true);
    Path xmlRoot = Files.createTempDirectory("jfzr-l073-xml-");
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
      cleanupDir(xmlRoot);
    }
    synchronized (combat) {
      combat.setBossSerial(bossSerial);
      check(combat.onMonsterDeath(session, bossSerial) && combat.settlementDone(),
          "boss death publishes settlementDone for L073 test");
    }
  }

  private static void setMinigameClock(long nowMs) throws Exception {
    var m = P12MinigameEventService.class.getDeclaredMethod(
        "setGenericClockForTest", java.util.function.LongSupplier.class);
    m.setAccessible(true);
    m.invoke(null, (java.util.function.LongSupplier) () -> nowMs);
  }

  private static void resetMinigameClock() throws Exception {
    var m = P12MinigameEventService.class.getDeclaredMethod(
        "setGenericClockForTest", java.util.function.LongSupplier.class);
    m.setAccessible(true);
    m.invoke(null, (Object) null);
    var c = P12MinigameEventService.class.getDeclaredMethod("clearGenericClearTokensForTest");
    c.setAccessible(true);
    c.invoke(null);
  }

  private static byte[] u32(int v) {
    return new PacketWriter().u32(v).toByteArray();
  }

  private static int asInt(Map<String, Object> m, String k) {
    return ((Number) m.get(k)).intValue();
  }

  private static long readGold(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int countTableRows(Database db, String table) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0;
        }
      }
    }
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static int countHuntingRewardRows(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM g12_npc_hunting_reward_ledger WHERE character_id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String readHuntingState(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT state FROM g12_npc_hunting_session WHERE character_id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static int countJournalRows(Database db, String sinkAccount, int opcode) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='economy_double_entry_journal'")) {
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0;
        }
      }
    }
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM economy_double_entry_journal "
                + "WHERE sink_account = ? AND reason_opcode = ?")) {
      ps.setString(1, sinkAccount);
      ps.setInt(2, opcode);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long sumJournalDelta(Database db, String sinkAccount, int opcode) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal "
                + "WHERE sink_account = ? AND reason_opcode = ?")) {
      ps.setString(1, sinkAccount);
      ps.setInt(2, opcode);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void cleanupDir(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
        }
      });
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L073_EventRewardWiringRegression failed: " + label);
    }
  }
}
