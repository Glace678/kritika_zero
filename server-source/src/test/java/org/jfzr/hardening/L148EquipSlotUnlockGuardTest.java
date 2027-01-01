/* 【模块职责】验证 EquipSlotUnlockService 在线权威入口的城镇与存活校验及跨角色会话拦截。
 * 【上游入口与下游输出】通过 P12WaveRouter 与直接服务入口驱动临时 SQLite 库与外部成本表，断言异常态 Result=1 且零扣费，合法态正常解锁。
 * 【线程模型与不变量】每次运行独占临时目录、数据库与 EmbeddedChannel 并在 finally 清理与恢复系统属性。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 EquipSlotUnlockService 入口门禁后以 java -ea org.jfzr.hardening.L148EquipSlotUnlockGuardTest 复测。
 */

package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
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
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.EquipSlotUnlockService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L148EquipSlotUnlockGuardTest {
  private static final int CHAR_ID = 9201;
  private static final int OTHER_CHAR_ID = 9202;
  private static final long INITIAL_GOLD = 200000L;
  private static final long BELT_GOLD_COST = 50000L;
  private static final long BELTACC_GOLD_COST = 30000L;
  private static final String BELT_TICKET = "Item_Belt_Unlock_Ticket";
  private static final String BELTACC_TICKET = "Item_BeltAcc_Unlock_Ticket";
  private static final int[] CRC16_TABLE = buildCrc16Table();
  private static int assertions;

  private L148EquipSlotUnlockGuardTest() {}

  public static void main(String[] args) throws Exception {
    String prevStockSync = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    String prevResourceDir = System.getProperty(EquipSlotUnlockService.RESOURCE_DIR_PROP);
    Path tempDir = Files.createTempDirectory("jfzr-l148-equip-unlock-guard-");
    Path resourceDir = tempDir.resolve("Resource");
    Path dbPath = tempDir.resolve("l148-equip-unlock-guard.db");
    try {
      writeCostFixture(resourceDir);
      System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
      System.setProperty(EquipSlotUnlockService.RESOURCE_DIR_PROP, resourceDir.toString());
      runSuite(dbPath);
      System.out.println(
          "{\"l148EquipSlotUnlockGuardAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      restoreProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prevStockSync);
      restoreProperty(EquipSlotUnlockService.RESOURCE_DIR_PROP, prevResourceDir);
      deleteRecursively(tempDir);
    }
  }

  private static void runSuite(Path dbPath) throws Exception {
    EmbeddedChannel ownerChannel = new EmbeddedChannel();
    EmbeddedChannel otherChannel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString());
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      try {
        seedDatabase(db);
        P12WaveStateDao dao = new P12WaveStateDao(db, engine);
        verifyOnlineDungeonStateRejected(db, engine, dao, ownerChannel);
        verifyOnlineDeadStateRejected(db, engine, dao, ownerChannel);
        verifyCrossCharacterOnlineSessionRejected(db, dao, otherChannel);
        verifyOnlineTownAliveUnlockSucceeds(db, engine, ownerChannel);
        verifyOfflineSessionCompatibilityPreserved(db, engine);
        check(engine.errors() == 0, "SqliteWriteBatchEngine must record zero errors");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      ownerChannel.finishAndReleaseAll();
      otherChannel.finishAndReleaseAll();
    }
  }

  private static void verifyOnlineDungeonStateRejected(
      Database db, SqliteWriteBatchEngine engine, P12WaveStateDao dao, EmbeddedChannel channel)
      throws Exception {
    Session dungeonSession = makeLiveSession(CHAR_ID, "GuardOwner", channel, false, 100.0);
    byte[] envelope = wrapNativeEnvelope(encodeUnlockBody(0, 20), 1);

    int routed = dispatchUnlock(db, engine, dungeonSession, envelope);
    check(routed == 1, "Online dungeon state (villageEntry=false, hp=100.0) router dispatch returns Result=1");

    int direct = invokeDirectUnlock(dao, CHAR_ID, dungeonSession, envelope);
    check(direct == 1, "Online dungeon state (villageEntry=false, hp=100.0) direct call returns Result=1");

    assertBeltUntouched(db, "online dungeon state");
  }

  private static void verifyOnlineDeadStateRejected(
      Database db, SqliteWriteBatchEngine engine, P12WaveStateDao dao, EmbeddedChannel channel)
      throws Exception {
    Session deadZeroSession = makeLiveSession(CHAR_ID, "GuardOwner", channel, true, 0.0);
    byte[] envelopeZero = wrapNativeEnvelope(encodeUnlockBody(0, 20), 2);
    check(
        dispatchUnlock(db, engine, deadZeroSession, envelopeZero) == 1,
        "Online dead state (villageEntry=true, hp=0.0) router dispatch returns Result=1");
    check(
        invokeDirectUnlock(dao, CHAR_ID, deadZeroSession, envelopeZero) == 1,
        "Online dead state (villageEntry=true, hp=0.0) direct call returns Result=1");

    Session deadNegSession = makeLiveSession(CHAR_ID, "GuardOwner", channel, true, -1.0);
    byte[] envelopeNeg = wrapNativeEnvelope(encodeUnlockBody(0, 20), 3);
    check(
        dispatchUnlock(db, engine, deadNegSession, envelopeNeg) == 1,
        "Online negative HP state (villageEntry=true, hp=-1.0) router dispatch returns Result=1");

    assertBeltUntouched(db, "online dead state");
  }

  private static void verifyCrossCharacterOnlineSessionRejected(
      Database db, P12WaveStateDao dao, EmbeddedChannel otherChannel) throws Exception {
    Session otherTownAlive = makeLiveSession(OTHER_CHAR_ID, "GuardOther", otherChannel, true, 100.0);
    byte[] envelope = wrapNativeEnvelope(encodeUnlockBody(0, 20), 4);
    int direct = invokeDirectUnlock(dao, CHAR_ID, otherTownAlive, envelope);
    check(direct == 1, "Cross-character online town-alive session must return Result=1");
    assertBeltUntouched(db, "cross-character online session");
  }

  private static void verifyOnlineTownAliveUnlockSucceeds(
      Database db, SqliteWriteBatchEngine engine, EmbeddedChannel channel) throws Exception {
    Session townAlive = makeLiveSession(CHAR_ID, "GuardOwner", channel, true, 100.0);
    byte[] envelope = wrapNativeEnvelope(encodeUnlockBody(0, 20), 5);
    int result = dispatchUnlock(db, engine, townAlive, envelope);
    check(result == 0, "Online town-alive state (villageEntry=true, hp=100.0) must succeed with Result=0");
    check(
        readGold(db, CHAR_ID) == INITIAL_GOLD - BELT_GOLD_COST,
        "Online town-alive unlock must deduct 50000 gold");
    check(
        readItemStack(db, CHAR_ID, BELT_TICKET) == 1,
        "Online town-alive unlock must deduct 2 BELT tickets (3 -> 1)");
    check(countUnlocks(db, CHAR_ID, "BELT") == 1, "Online town-alive unlock must insert BELT unlock row");
    check(countAudits(db, CHAR_ID, "BELT") == 1, "Online town-alive unlock must insert BELT audit row");
  }

  private static void verifyOfflineSessionCompatibilityPreserved(
      Database db, SqliteWriteBatchEngine engine) throws Exception {
    Session offlineSession = new Session("l148-offline-" + CHAR_ID, null, null);
    offlineSession.characterId(CHAR_ID);
    offlineSession.account("GuardOwner");
    int result = dispatchUnlock(db, engine, offlineSession, encodeUnlockBody(0, 21));
    check(result == 0, "Offline session (channel=null) preserves compatibility and unlocks BELTACC");
    check(
        readGold(db, CHAR_ID) == INITIAL_GOLD - BELT_GOLD_COST - BELTACC_GOLD_COST,
        "Offline BELTACC unlock must deduct 30000 gold");
    check(
        readItemStack(db, CHAR_ID, BELTACC_TICKET) == 1,
        "Offline BELTACC unlock must deduct 1 ticket (2 -> 1)");
    check(countUnlocks(db, CHAR_ID, "BELTACC") == 1, "Offline unlock must insert BELTACC unlock row");
  }

  private static void assertBeltUntouched(Database db, String context) throws Exception {
    check(readGold(db, CHAR_ID) == INITIAL_GOLD, context + ": gold unchanged");
    check(readItemStack(db, CHAR_ID, BELT_TICKET) == 3, context + ": BELT tickets unchanged");
    check(countUnlocks(db, CHAR_ID, "BELT") == 0, context + ": zero BELT unlock rows");
    check(countAudits(db, CHAR_ID, "BELT") == 0, context + ": zero BELT audit rows");
  }

  private static int dispatchUnlock(
      Database db, SqliteWriteBatchEngine engine, Session session, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled =
        P12WaveRouter.dispatch(
            db,
            engine,
            session,
            new Packet(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, body),
            sink::add);
    check(handled && sink.size() == 1, "0x5722 must dispatch with 1 reply");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT),
            sink.get(0).body());
    Object result = decoded.get("Result");
    check(result instanceof Number, "0xF35E reply must contain numeric Result");
    return ((Number) result).intValue();
  }

  private static int invokeDirectUnlock(
      P12WaveStateDao dao, int characterId, Session session, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    EquipSlotUnlockService.handleUnlockEquipSlot(
        dao,
        characterId,
        session,
        new Packet(P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT, body),
        overrides);
    Object result = overrides.get("Result");
    check(result instanceof Number, "Direct handleUnlockEquipSlot must set numeric Result");
    return ((Number) result).intValue();
  }

  private static Session makeLiveSession(
      int characterId,
      String accountName,
      EmbeddedChannel channel,
      boolean villageEntry,
      double combatPlayerHp) {
    Session session = new Session("l148-live-" + characterId, channel, Stage.GAME);
    session.characterId(characterId);
    session.account(accountName);
    session.villageEntry(villageEntry);
    session.combatPlayerHp(combatPlayerHp);
    return session;
  }

  private static byte[] encodeUnlockBody(int tab, int slot) {
    return new PacketWriter().u32(1).u16(2).u32(tab).u16(slot).toByteArray();
  }

  private static byte[] wrapNativeEnvelope(byte[] payload, int sequenceByte) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = (byte) (sequenceByte & 0xFF);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int opcode = P12InventoryTransformService.OP_UNLOCK_EQUIP_SLOT;
    int crc =
        crcStep(
            crcStep(
                crcStep(
                    crcStep(crcStep(crcStep(0, total), total >>> 8), stream),
                    stream >>> 8),
                opcode),
            opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static int crcStep(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CRC16_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] buildCrc16Table() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = value;
    }
    return table;
  }

  private static void seedDatabase(Database db) throws Exception {
    executeSqlResource(db, "/schema.sql");
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS equipment_slot_map("
            + "slot TEXT PRIMARY KEY,equip_tab TEXT NOT NULL,tab_index INTEGER NOT NULL,"
            + "slot_index INTEGER NOT NULL,inventory_tab TEXT NOT NULL,"
            + "enabled INTEGER NOT NULL DEFAULT 0,required_unlock TEXT,UNIQUE(tab_index,slot_index))",
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
            + "item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,"
            + "grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,"
            + "equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,"
            + "tab INTEGER NOT NULL DEFAULT 0)");
    executeSqlResource(db, "/equipment_slot_defaults.sql");
    executeSqlResource(db, "/quest_auxiliary_defaults.sql");
    execSql(
        db,
        "INSERT INTO account(id,login) VALUES(9201,'GuardOwner'),(9202,'GuardOther')",
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia) "
            + "VALUES(" + CHAR_ID + ",9201,0,'GuardOwnerHero',1,60," + INITIAL_GOLD + ",0),"
            + "(" + OTHER_CHAR_ID + ",9202,0,'GuardOtherHero',1,60," + INITIAL_GOLD + ",0)",
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab) "
            + "VALUES(3001," + CHAR_ID + ",10,10,9601,'" + BELT_TICKET + "',10,3,0,0),"
            + "(3002," + CHAR_ID + ",11,11,9602,'" + BELTACC_TICKET + "',11,2,0,0)");
  }

  private static void writeCostFixture(Path resourceDir) throws Exception {
    Files.createDirectories(resourceDir);
    String unlockCosts =
        "# required_unlock\trequired_level\tticket_item_id\tticket_count\tgold_cost\n"
            + "required_unlock\trequired_level\tticket_item_id\tticket_count\tgold_cost\n"
            + "BELT\t40\t" + BELT_TICKET + "\t2\t" + BELT_GOLD_COST + "\n"
            + "BELTACC\t40\t" + BELTACC_TICKET + "\t1\t" + BELTACC_GOLD_COST + "\n";
    Files.writeString(
        resourceDir.resolve(EquipSlotUnlockService.COST_TABLE_FILE),
        unlockCosts,
        StandardCharsets.UTF_8);
  }

  private static long readGold(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int readItemStack(Database db, int characterId, String itemId) throws Exception {
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND equipped = 0";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countUnlocks(Database db, int charId, String part) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM character_quest_equip_unlock "
                    + "WHERE character_id = ? AND equip_part = ?")) {
      ps.setInt(1, charId);
      ps.setString(2, part);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countAudits(Database db, int charId, String part) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement checkTable =
            conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='p12_equip_slot_unlock_audit'")) {
      try (ResultSet rs = checkTable.executeQuery()) {
        if (!rs.next()) {
          return 0;
        }
      }
      try (PreparedStatement ps =
          conn.prepareStatement(
              "SELECT COUNT(*) FROM p12_equip_slot_unlock_audit "
                  + "WHERE character_id = ? AND equip_part = ?")) {
        ps.setInt(1, charId);
        ps.setString(2, part);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    }
  }

  private static void execSql(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static void executeSqlResource(Database db, String resourcePath) throws Exception {
    String script;
    try (InputStream stream = L148EquipSlotUnlockGuardTest.class.getResourceAsStream(resourcePath)) {
      if (stream == null) {
        throw new IllegalStateException("Missing SQL resource: " + resourcePath);
      }
      script = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
    }
    StringBuilder buffer = new StringBuilder();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String line : script.split("\n")) {
        String trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("--")) {
          continue;
        }
        buffer.append(line).append('\n');
        if (trimmed.endsWith(";")) {
          st.execute(buffer.toString());
          buffer.setLength(0);
        }
      }
      if (!buffer.toString().isBlank()) {
        st.execute(buffer.toString());
      }
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L148EquipSlotUnlockGuardTest failed: " + label);
    }
  }
}
