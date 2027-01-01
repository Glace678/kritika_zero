/* 【模块职责】验证城镇便利四条协议（0xC82A、0xE1A6、0x1926、0x5018）缺表 fail-closed、有表原子闭环、重登复读、异常回滚与宠物分支零回归。
 * 【上游入口与下游输出】直接通过 P12WaveRouter 与 P12WaveHandlers 派发二进制帧，校验 SQLite 权威库存与独立业务表及 S2C 回包/推送解码。
 * 【线程模型与不变量】所有测试在 /tmp 临时库执行并在关闭前显式停止 P12WaveRouter 批引擎；确保共享 WAL 引擎 errors() == 0L。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 P12TownConvenienceService 或 P12InventoryTransformService 后运行本回归与 P12AllWavesRegression。
 */

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.feature.P12WaveHandlers;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.protocol.NpcClassifier;

public final class P12TownConvenienceRegression {
  private static int assertions;

  private P12TownConvenienceRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12TownConvenienceRegression failed: " + label);
    }
  }

  private static Session makeSession(int characterId, int serial, String account) {
    Session session = new Session("town-conv-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(serial);
    session.account(account);
    return session;
  }

  private static byte[] encodeParcelBody(String targetPlayer, int tabIndex, int slotIndex) {
    PacketWriter w = new PacketWriter();
    w.u16(targetPlayer.length() + 1);
    w.bytes(targetPlayer.getBytes(StandardCharsets.UTF_16LE));
    w.u16(0);
    w.u32(tabIndex);
    w.u16(slotIndex);
    return w.toByteArray();
  }

  private static byte[] encodeSlotBody(int tabIndex, int slotIndex) {
    PacketWriter w = new PacketWriter();
    w.u32(tabIndex);
    w.u16(slotIndex);
    return w.toByteArray();
  }

  private static byte[] encodeSlotBody8(int tabIndex, int slotIndex) {
    PacketWriter w = new PacketWriter();
    w.u32(tabIndex);
    w.u32(slotIndex);
    return w.toByteArray();
  }

  private static Session makeOnlineSession(
      EmbeddedChannel channel, int characterId, int serial, String account, boolean inTown, double hp) {
    Session session = new Session("town-online-" + characterId, channel, Stage.GAME);
    session.characterId(characterId);
    session.playerSerial(serial);
    session.account(account);
    session.villageEntry(inTown);
    session.combatPlayerHp(hp);
    return session;
  }

  private static void seedStockSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account TEXT NOT NULL, name TEXT NOT NULL, "
              + "level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL DEFAULT 10000, "
              + "dia INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, "
              + "grade TEXT NOT NULL DEFAULT 'NORMAL', durability REAL NOT NULL DEFAULT 100.0, "
              + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "INSERT OR REPLACE INTO game_character (id, account, name, level, gold, dia) "
              + "VALUES (101, 'hero_acc', 'HeroAlpha', 65, 50000, 100)");
    }
  }

  private static void insertInventory(
      Database db, int charId, int tab, int slot, long serial, String itemId, int stack) throws Exception {
    String sql =
        "INSERT INTO character_inventory "
            + "(character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, "
            + "item_row_id, grade, durability, stack_count, equipped, tab) "
            + "VALUES (?, ?, ?, ?, 0, ?, 1, 'NORMAL', 100.0, ?, 0, ?)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setInt(2, InventoryDao.SLOT_KEY_BASE + slot);
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setString(5, itemId);
      ps.setInt(6, stack);
      ps.setInt(7, tab);
      ps.executeUpdate();
    }
  }

  private static int queryStackCount(Database db, int charId, int tab, int slot) throws Exception {
    String sql =
        "SELECT stack_count FROM character_inventory "
            + "WHERE character_id = ? AND tab = ? AND slot_index = ? AND equipped = 0";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int queryItemTotalCount(Database db, int charId, String itemId) throws Exception {
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND equipped = 0";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int queryCount(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static Map<String, Object> dispatchAndDecode(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), emitted::add);
    check(handled, "route handled op=0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    check(schema != null, "schema exists for op=0x" + Integer.toHexString(opcode));
    if (!schema.emitsReply()) {
      check(emitted.isEmpty(), "stateful_ack emits no direct reply op=0x" + Integer.toHexString(opcode));
      return Map.of();
    }
    check(emitted.size() == 1, "single reply emitted for op=0x" + Integer.toHexString(opcode));
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(schema, emitted.get(0).body());
    check(decoded != null, "reply decoded for op=0x" + Integer.toHexString(opcode));
    return decoded;
  }

  private static void verifyCase1MissingTablesFailClosed() throws Exception {
    String prevProp = System.getProperty(P12TownConvenienceService.RESOURCE_DIR_PROP);
    System.clearProperty(P12TownConvenienceService.RESOURCE_DIR_PROP);
    Path dir = Files.createTempDirectory("p12-town-case1-");
    Database db = new Database(dir.resolve("stock.db").toString());
    try {
      seedStockSchema(db);
      insertInventory(db, 101, 1, 2, 1001L, "ITEM_PARCEL_BOX_01", 3);
      insertInventory(db, 101, 1, 5, 1002L, "ITEM_SUMMON_BOSS_01", 2);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12TownConvenienceService.ensureSchema(dao);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT OR REPLACE INTO p12_exp_support_state "
                + "(character_id, point, received_count, receivable_count, updated_at) "
                + "VALUES (101, 500, 0, 2, 1000)");
      }
      Session session = makeSession(101, 901, "hero_acc");

      Map<String, Object> parcelReply =
          dispatchAndDecode(db, session, P12InventoryTransformService.OP_SEND_PARCEL_BOX,
              encodeParcelBody("FriendBeta", 1, 2));
      check(((Number) parcelReply.get("Result")).intValue() != 0, "case1 0xC82A fail-closed Result!=0");

      Map<String, Object> expReply =
          dispatchAndDecode(db, session, P12InventoryTransformService.OP_EXP_SUPPORT_ITEM, new byte[0]);
      check(((Number) expReply.get("Result")).intValue() != 0, "case1 0xE1A6 fail-closed Result!=0");

      Map<String, Object> prepReply =
          dispatchAndDecode(db, session, P12InventoryTransformService.OP_SUMMON_NPC_PREPARE,
              encodeSlotBody(1, 5));
      check(((Number) prepReply.get("Result")).intValue() != 0, "case1 0x1926 fail-closed Result!=0");
      check(((Number) prepReply.get("TabIndex")).intValue() == 1, "case1 0x1926 echoes TabIndex");
      check(((Number) prepReply.get("SlotIndex")).intValue() == 5, "case1 0x1926 echoes SlotIndex");

      Map<String, Object> summonOverrides =
          P12WaveHandlers.applyBusinessLogic(
              dao, session, P12BinaryWireCodec.route(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM),
              new Packet(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM, encodeSlotBody(1, 5)));
      check(((Number) summonOverrides.get("Result")).intValue() != 0, "case1 0x5018 fail-closed Result!=0");

      P12WaveRouter.flushBatchEngine(db);
      check(queryStackCount(db, 101, 1, 2) == 3, "case1 parcel item count untouched");
      check(queryStackCount(db, 101, 1, 5) == 2, "case1 summon item count untouched");
      check(
          queryCount(db, "SELECT COUNT(*) FROM p12_progression_state WHERE state_key = 'exp_support_claims'") == 0,
          "case1 no exp_support_claims dirty write");
      check(
          queryCount(db, "SELECT COUNT(*) FROM p12_progression_state WHERE state_key = 'inventory_op_5018'") == 0,
          "case1 no inventory_op_5018 dirty write");
      check(queryCount(db, "SELECT COUNT(*) FROM p12_parcel_box_log") == 0, "case1 no parcel log row");
      SqliteWriteBatchEngine shared = P12WaveRouter.batchEngineFor(db);
      check(shared != null && shared.errors() == 0L, "case1 WAL errors == 0");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      restoreProp(prevProp);
    }
  }

  private static void verifyCase2PositiveLoopAndRelog() throws Exception {
    String prevProp = System.getProperty(P12TownConvenienceService.RESOURCE_DIR_PROP);
    Path dir = Files.createTempDirectory("p12-town-case2-");
    Path resDbDir = dir.resolve("Common/Database");
    Files.createDirectories(resDbDir);
    Files.writeString(
        resDbDir.resolve(P12TownConvenienceService.PARCEL_BOX_TABLE_FILE),
        "item_id\tconsume_count\nITEM_PARCEL_BOX_01\t1\n", StandardCharsets.UTF_8);
    Files.writeString(
        resDbDir.resolve(P12TownConvenienceService.EXP_SUPPORT_TABLE_FILE),
        "step_index\treward_item_id\treward_count\ttarget_tab\n1\tITEM_EXP_POTION_01\t5\t1\n2\tITEM_EXP_POTION_02\t3\t1\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        resDbDir.resolve(P12TownConvenienceService.SUMMON_NPC_TABLE_FILE),
        "item_id\tnpc_id\tmax_challenge_count\trevive_limit_count\nITEM_SUMMON_BOSS_01\tNPC_BOSS_ALTAR\t3\t2\n",
        StandardCharsets.UTF_8);
    System.setProperty(P12TownConvenienceService.RESOURCE_DIR_PROP, dir.toString());

    Path dbFile = dir.resolve("stock.db");
    Database db = new Database(dbFile.toString());
    try {
      seedStockSchema(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT OR REPLACE INTO game_character (id, account, name, level, gold, dia) "
                + "VALUES (102, 'friend_acc', 'FriendBeta', 60, 10000, 0)");
      }
      insertInventory(db, 101, 1, 2, 2001L, "ITEM_PARCEL_BOX_01", 3);
      insertInventory(db, 101, 2, 7, 2002L, "ITEM_SUMMON_BOSS_01", 2);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12TownConvenienceService.ensureSchema(dao);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT OR REPLACE INTO p12_exp_support_state "
                + "(character_id, point, received_count, receivable_count, updated_at) "
                + "VALUES (101, 1200, 0, 2, 1000)");
      }
      Session session = makeSession(101, 902, "hero_acc");

      // 1) 0x1926 SummonNpcPrepareByItem
      Map<String, Object> prepReply =
          dispatchAndDecode(db, session, P12InventoryTransformService.OP_SUMMON_NPC_PREPARE,
              encodeSlotBody(2, 7));
      check(((Number) prepReply.get("Result")).intValue() == 0, "case2 0x1926 Result==0");
      check("HeroAlpha".equals(prepReply.get("PlayerId")), "case2 0x1926 PlayerId==HeroAlpha");
      check(((Number) prepReply.get("TabIndex")).intValue() == 2, "case2 0x1926 TabIndex==2");
      check(((Number) prepReply.get("SlotIndex")).intValue() == 7, "case2 0x1926 SlotIndex==7");
      check(queryStackCount(db, 101, 2, 7) == 2, "case2 0x1926 does not deduct item");

      // 2) 0x5018 SummonNpcByItem (empty body consumes prepared snapshot)
      Map<String, Object> summonOverrides =
          P12WaveHandlers.applyBusinessLogic(
              dao, session, P12BinaryWireCodec.route(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM),
              new Packet(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM, new byte[0]));
      check(((Number) summonOverrides.get("Result")).intValue() == 0, "case2 0x5018 Result==0");
      check(queryStackCount(db, 101, 2, 7) == 1, "case2 0x5018 deducted summon item by 1");
      List<?> summonSync = (List<?>) summonOverrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
      check(summonSync != null && summonSync.size() == 1, "case2 0x5018 60812 sync list non-empty");
      Packet summonPush = (Packet) summonOverrides.get(P12TownConvenienceService.SUMMON_NPC_PUSH_KEY);
      check(summonPush != null && summonPush.opcode() == P12TownConvenienceService.S2C_SUMMON_NPC_BY_ITEM,
          "case2 0xD66C push built");
      Map<String, Object> decodedPush = P12BinaryWireCodec.decodeS2c(summonPush.opcode(), summonPush.body());
      check(((Number) decodedPush.get("Result")).intValue() == 0, "case2 0xD66C Result==0");
      check(((Number) decodedPush.get("RemainingChallengeCount")).longValue() == 2L,
          "case2 0xD66C RemainingChallengeCount==2");
      check(((Number) decodedPush.get("NpcSummonStageReviveLimitCount")).longValue() == 2L,
          "case2 0xD66C ReviveLimit==2");
      check("HeroAlpha".equals(decodedPush.get("PlayerId")), "case2 0xD66C PlayerId==HeroAlpha");
      check("NPC_BOSS_ALTAR".equals(decodedPush.get("NpcId")), "case2 0xD66C NpcId==NPC_BOSS_ALTAR");

      // 3) 0xC82A SendParcelBox
      Map<String, Object> parcelOverrides =
          P12WaveHandlers.applyBusinessLogic(
              dao, session, P12BinaryWireCodec.route(P12InventoryTransformService.OP_SEND_PARCEL_BOX),
              new Packet(P12InventoryTransformService.OP_SEND_PARCEL_BOX, encodeParcelBody("FriendBeta", 1, 2)));
      check(((Number) parcelOverrides.get("Result")).intValue() == 0, "case2 0xC82A Result==0");
      check("FriendBeta".equals(parcelOverrides.get("PlayerId")), "case2 0xC82A PlayerId==FriendBeta");
      List<?> parcelSync = (List<?>) parcelOverrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
      check(parcelSync != null && parcelSync.size() == 1, "case2 0xC82A 60812 sync list non-empty");
      check(queryStackCount(db, 101, 1, 2) == 2, "case2 0xC82A deducted parcel box by 1");
      check(queryItemTotalCount(db, 102, "ITEM_PARCEL_BOX_01") == 1,
          "case2 0xC82A delivered parcel box to FriendBeta");
      check(queryCount(db, "SELECT COUNT(*) FROM p12_parcel_box_log WHERE character_id = 101") == 1,
          "case2 0xC82A parcel log persisted");
      check(queryCount(db, "SELECT COUNT(*) FROM p12_parcel_box_delivery WHERE character_id = 101 AND target_character_id = 102") == 1,
          "case2 0xC82A parcel delivery persisted");

      // 4) 0xE1A6 RequestExpSupportItem
      Map<String, Object> expReply =
          dispatchAndDecode(db, session, P12InventoryTransformService.OP_EXP_SUPPORT_ITEM, new byte[0]);
      check(((Number) expReply.get("Result")).intValue() == 0, "case2 0xE1A6 Result==0");
      check(((Number) expReply.get("RewardReceivedCount")).longValue() == 1L, "case2 0xE1A6 received==1");
      check(((Number) expReply.get("RewardReceivableCount")).longValue() == 1L, "case2 0xE1A6 receivable==1");
      check(queryItemTotalCount(db, 101, "ITEM_EXP_POTION_01") == 5, "case2 0xE1A6 reward granted to bag");

      Packet countPush = P12TownConvenienceService.buildExpSupportCountChangedPush(1L);
      Map<String, Object> decodedCountPush = P12BinaryWireCodec.decodeS2c(countPush.opcode(), countPush.body());
      check(((Number) decodedCountPush.get("NewRewardReceivableCount")).longValue() == 1L,
          "case2 0x5B62 push decodes");
      Packet syncPush = P12TownConvenienceService.buildSyncExpSupportInfoPush(1200L, 1L, 1L);
      Map<String, Object> decodedSyncPush = P12BinaryWireCodec.decodeS2c(syncPush.opcode(), syncPush.body());
      check(((Number) decodedSyncPush.get("Point")).longValue() == 1200L, "case2 0xFF30 Point==1200");
      check(((Number) decodedSyncPush.get("RewardReceivedCount")).longValue() == 1L, "case2 0xFF30 received==1");
      check(((Number) decodedSyncPush.get("RewardReceivableCount")).longValue() == 1L, "case2 0xFF30 receivable==1");

      P12WaveRouter.flushBatchEngine(db);
      SqliteWriteBatchEngine shared = P12WaveRouter.batchEngineFor(db);
      check(shared != null && shared.errors() == 0L, "case2 WAL errors == 0");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }

    // Relog: reopen Database and Session and verify persisted state matches exactly
    Database reopened = new Database(dbFile.toString());
    try {
      check(queryStackCount(reopened, 101, 2, 7) == 1, "relog summon item stack == 1");
      check(queryStackCount(reopened, 101, 1, 2) == 2, "relog parcel box stack == 2");
      check(queryItemTotalCount(reopened, 101, "ITEM_EXP_POTION_01") == 5, "relog exp reward == 5");
      check(queryCount(reopened, "SELECT summon_count FROM p12_npc_summon_state WHERE character_id = 101") == 1,
          "relog summon_count == 1");
      check(queryCount(reopened, "SELECT received_count FROM p12_exp_support_state WHERE character_id = 101") == 1,
          "relog received_count == 1");
      check(queryCount(reopened, "SELECT receivable_count FROM p12_exp_support_state WHERE character_id = 101") == 1,
          "relog receivable_count == 1");
      check(queryCount(reopened, "SELECT COUNT(*) FROM p12_parcel_box_log WHERE character_id = 101") == 1,
          "relog parcel log count == 1");
    } finally {
      P12WaveRouter.shutdownBatchEngine(reopened);
      reopened.close();
      restoreProp(prevProp);
    }
  }

  private static void verifyCase3InvalidAndRollback() throws Exception {
    String prevProp = System.getProperty(P12TownConvenienceService.RESOURCE_DIR_PROP);
    Path dir = Files.createTempDirectory("p12-town-case3-");
    Files.writeString(
        dir.resolve(P12TownConvenienceService.PARCEL_BOX_TABLE_FILE),
        "item_id\tconsume_count\nITEM_PARCEL_PAIR\t2\n", StandardCharsets.UTF_8);
    Files.writeString(
        dir.resolve(P12TownConvenienceService.EXP_SUPPORT_TABLE_FILE),
        "step_index\treward_item_id\treward_count\ttarget_tab\n1\tITEM_EXP_FULL_TEST\t1\t0\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        dir.resolve(P12TownConvenienceService.SUMMON_NPC_TABLE_FILE),
        "item_id\tnpc_id\tmax_challenge_count\trevive_limit_count\nITEM_SUMMON_BOSS_01\tNPC_BOSS\t1\t1\n",
        StandardCharsets.UTF_8);
    System.setProperty(P12TownConvenienceService.RESOURCE_DIR_PROP, dir.toString());

    Database db = new Database(dir.resolve("stock.db").toString());
    try {
      seedStockSchema(db);
      insertInventory(db, 101, 1, 0, 3001L, "ITEM_PARCEL_PAIR", 1); // needs 2, only 1 available
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12TownConvenienceService.ensureSchema(dao);
      Session session = makeSession(101, 903, "hero_acc");

      // 1) Insufficient stack for parcel box
      Map<String, Object> lowStack =
          dispatchAndDecode(db, session, P12InventoryTransformService.OP_SEND_PARCEL_BOX,
              encodeParcelBody("FriendGamma", 1, 0));
      check(((Number) lowStack.get("Result")).intValue() != 0, "case3 insufficient parcel stack rejected");
      check(queryStackCount(db, 101, 1, 0) == 1, "case3 insufficient parcel stack rolled back");

      // 2) Out-of-bounds slot / malformed bytes
      Map<String, Object> oobPrep =
          dispatchAndDecode(db, session, P12InventoryTransformService.OP_SUMMON_NPC_PREPARE,
              encodeSlotBody(1, 99));
      check(((Number) oobPrep.get("Result")).intValue() != 0, "case3 OOB slot prepare rejected");
      Map<String, Object> badParcel =
          dispatchAndDecode(db, session, P12InventoryTransformService.OP_SEND_PARCEL_BOX,
              new byte[] {(byte) 0xFF, (byte) 0xFF, 0x01});
      check(((Number) badParcel.get("Result")).intValue() != 0, "case3 malformed parcel rejected");

      // 3) RewardReceivableCount == 0
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT OR REPLACE INTO p12_exp_support_state "
                + "(character_id, point, received_count, receivable_count, updated_at) "
                + "VALUES (101, 0, 0, 0, 1000)");
      }
      Map<String, Object> zeroRecv =
          dispatchAndDecode(db, session, P12InventoryTransformService.OP_EXP_SUPPORT_ITEM, new byte[0]);
      check(((Number) zeroRecv.get("Result")).intValue() != 0, "case3 receivable==0 rejected");
      check(queryCount(db, "SELECT received_count FROM p12_exp_support_state WHERE character_id = 101") == 0,
          "case3 received_count unchanged");

      // 4) Full inventory rollback on exp support claim
      for (int slot = 0; slot < InventoryDao.SLOT_COUNT; slot++) {
        insertInventory(db, 101, 0, slot, 4000L + slot, "ITEM_FILLER_" + slot, 1);
      }
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE p12_exp_support_state SET receivable_count = 1 WHERE character_id = 101");
      }
      Map<String, Object> fullBag =
          dispatchAndDecode(db, session, P12InventoryTransformService.OP_EXP_SUPPORT_ITEM, new byte[0]);
      check(((Number) fullBag.get("Result")).intValue() != 0, "case3 full bag rejected");
      check(queryCount(db, "SELECT received_count FROM p12_exp_support_state WHERE character_id = 101") == 0,
          "case3 full bag rolled back received_count");
      check(queryCount(db, "SELECT receivable_count FROM p12_exp_support_state WHERE character_id = 101") == 1,
          "case3 full bag rolled back receivable_count");
      check(queryItemTotalCount(db, 101, "ITEM_EXP_FULL_TEST") == 0, "case3 full bag granted 0 items");

      P12WaveRouter.flushBatchEngine(db);
      SqliteWriteBatchEngine shared = P12WaveRouter.batchEngineFor(db);
      check(shared != null && shared.errors() == 0L, "case3 WAL errors == 0");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      restoreProp(prevProp);
    }
  }

  private static void verifyCase4PetBranchesUntouched() throws Exception {
    Path dir = Files.createTempDirectory("p12-town-case4-");
    Database db = new Database(dir.resolve("pet.db").toString());
    try {
      Session session = makeSession(201, 904, "pet_acc");
      Map<String, Object> pct =
          dispatchAndDecode(db, session, P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT, new byte[0]);
      check(((Number) pct.get("Result")).intValue() == 1, "case4 0xB1D5 routes to P12PetTransformBridge and rejects empty payload");

      Map<String, Object> food =
          dispatchAndDecode(db, session, P12InventoryTransformService.OP_SET_AUTO_PET_FOOD, new byte[0]);
      check(((Number) food.get("Result")).intValue() == 1, "case4 0xC452 rejects empty payload as before");

      Map<String, Object> evolve =
          dispatchAndDecode(db, session, P12InventoryTransformService.OP_EVOLVE_PET, new byte[0]);
      check(((Number) evolve.get("Result")).intValue() == 1, "case4 0xF6D6 routes to P12PetTransformBridge and rejects empty payload");

      Map<String, Object> talent =
          dispatchAndDecode(db, session, P12InventoryTransformService.OP_TRANSFER_PET_TALENT, new byte[0]);
      check(((Number) talent.get("Result")).intValue() == 1 && ((Number) talent.get("InvenTab")).intValue() == 0, "case4 0xF92D intact");

      P12WaveRouter.flushBatchEngine(db);
      SqliteWriteBatchEngine shared = P12WaveRouter.batchEngineFor(db);
      check(shared != null && shared.errors() == 0L, "case4 WAL errors == 0");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }

  private static void verifyCase5OnlinePushPipelineAndTownGate() throws Exception {
    String prevProp = System.getProperty(P12TownConvenienceService.RESOURCE_DIR_PROP);
    Path dir = Files.createTempDirectory("p12-town-case5-");
    Files.writeString(
        dir.resolve(P12TownConvenienceService.PARCEL_BOX_TABLE_FILE),
        "item_id\tconsume_count\nITEM_PARCEL_BOX_01\t1\n", StandardCharsets.UTF_8);
    Files.writeString(
        dir.resolve(P12TownConvenienceService.EXP_SUPPORT_TABLE_FILE),
        "step_index\treward_item_id\treward_count\ttarget_tab\n1\tITEM_EXP_POTION_01\t2\t1\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        dir.resolve(P12TownConvenienceService.SUMMON_NPC_TABLE_FILE),
        "item_id\tnpc_id\tmax_challenge_count\trevive_limit_count\nITEM_SUMMON_BOSS_01\tNPC_BOSS_LIVE\t3\t2\n",
        StandardCharsets.UTF_8);
    System.setProperty(P12TownConvenienceService.RESOURCE_DIR_PROP, dir.toString());

    Database db = new Database(dir.resolve("stock.db").toString());
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      seedStockSchema(db);
      insertInventory(db, 101, 1, 4, 5001L, "ITEM_SUMMON_BOSS_01", 2);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12TownConvenienceService.ensureSchema(dao);
      try (Connection conn = db.open()) {
        P12TownConvenienceService.recordExpSupportProgressInTx(conn, 101, 900L, 2, 1000L);
      }

      // Online session outside town / dead must be rejected with zero push packets
      Session outsideTown = makeOnlineSession(channel, 101, 905, "hero_acc", false, 100.0);
      List<Packet> blockedSummon = new ArrayList<>();
      P12WaveRouter.dispatch(
          db, outsideTown, new Packet(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM, encodeSlotBody8(1, 4)),
          blockedSummon::add);
      check(blockedSummon.isEmpty(), "case5 outside town 0x5018 emits no 0xD66C push");
      check(queryStackCount(db, 101, 1, 4) == 2, "case5 outside town 0x5018 item untouched");

      Session deadTown = makeOnlineSession(channel, 101, 905, "hero_acc", true, 0.0);
      List<Packet> blockedExp = new ArrayList<>();
      P12WaveRouter.dispatch(
          db, deadTown, new Packet(P12InventoryTransformService.OP_EXP_SUPPORT_ITEM, new byte[0]),
          blockedExp::add);
      check(blockedExp.size() == 1, "case5 dead session 0xE1A6 emits only failure reply, no pushes");
      Map<String, Object> deadExpDecoded = P12BinaryWireCodec.decodeReply(
          P12BinaryWireCodec.route(P12InventoryTransformService.OP_EXP_SUPPORT_ITEM), blockedExp.get(0).body());
      check(((Number) deadExpDecoded.get("Result")).intValue() == 1, "case5 dead session 0xE1A6 Result==1");

      // Online session in town & alive receives real push packets from P12WaveRouter.dispatch
      Session liveTown = makeOnlineSession(channel, 101, 905, "hero_acc", true, 100.0);
      List<Packet> summonOut = new ArrayList<>();
      boolean summonHandled = P12WaveRouter.dispatch(
          db, liveTown, new Packet(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM, encodeSlotBody8(1, 4)),
          summonOut::add);
      check(summonHandled, "case5 live 0x5018 handled");
      check(summonOut.size() == 1
          && summonOut.get(0).opcode() == P12TownConvenienceService.S2C_SUMMON_NPC_BY_ITEM,
          "case5 live 0x5018 replySink received 0xD66C push");
      Map<String, Object> d66c = P12BinaryWireCodec.decodeS2c(summonOut.get(0).opcode(), summonOut.get(0).body());
      check(((Number) d66c.get("Result")).intValue() == 0, "case5 0xD66C Result==0");
      check(((Number) d66c.get("RemainingChallengeCount")).longValue() == 2L, "case5 0xD66C Remaining==2");
      check("NPC_BOSS_LIVE".equals(d66c.get("NpcId")), "case5 0xD66C NpcId==NPC_BOSS_LIVE");

      List<Packet> expOut = new ArrayList<>();
      boolean expHandled = P12WaveRouter.dispatch(
          db, liveTown, new Packet(P12InventoryTransformService.OP_EXP_SUPPORT_ITEM, new byte[0]),
          expOut::add);
      check(expHandled, "case5 live 0xE1A6 handled");
      check(expOut.size() == 3, "case5 live 0xE1A6 replySink received main reply + 0x5B62 + 0xFF30");
      boolean sawCountPush = false;
      boolean sawSyncPush = false;
      for (Packet pkt : expOut) {
        if (pkt.opcode() == P12TownConvenienceService.S2C_EXP_SUPPORT_COUNT_CHANGED) {
          Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(pkt.opcode(), pkt.body());
          check(((Number) decoded.get("NewRewardReceivableCount")).longValue() == 1L, "case5 0x5B62 receivable==1");
          sawCountPush = true;
        } else if (pkt.opcode() == P12TownConvenienceService.S2C_SYNC_EXP_SUPPORT_INFO) {
          Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(pkt.opcode(), pkt.body());
          check(((Number) decoded.get("Point")).longValue() == 900L, "case5 0xFF30 Point==900");
          check(((Number) decoded.get("RewardReceivedCount")).longValue() == 1L, "case5 0xFF30 received==1");
          check(((Number) decoded.get("RewardReceivableCount")).longValue() == 1L, "case5 0xFF30 receivable==1");
          sawSyncPush = true;
        }
      }
      check(sawCountPush && sawSyncPush, "case5 live 0xE1A6 emitted both 0x5B62 and 0xFF30 pushes");

      P12WaveRouter.flushBatchEngine(db);
      SqliteWriteBatchEngine shared = P12WaveRouter.batchEngineFor(db);
      check(shared != null && shared.errors() == 0L, "case5 WAL errors == 0");
    } finally {
      channel.finishAndReleaseAll();
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      restoreProp(prevProp);
    }
  }

  private static void verifyCase6ParcelRecipientAndAtomicRollback() throws Exception {
    String prevProp = System.getProperty(P12TownConvenienceService.RESOURCE_DIR_PROP);
    Path dir = Files.createTempDirectory("p12-town-case6-");
    Files.writeString(
        dir.resolve(P12TownConvenienceService.PARCEL_BOX_TABLE_FILE),
        "item_id\tconsume_count\nITEM_PARCEL_BOX_01\t1\n", StandardCharsets.UTF_8);
    System.setProperty(P12TownConvenienceService.RESOURCE_DIR_PROP, dir.toString());

    Database db = new Database(dir.resolve("stock.db").toString());
    try {
      seedStockSchema(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("ALTER TABLE game_character ADD COLUMN delete_at TEXT");
        st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, Grade TEXT)");
        st.execute("INSERT INTO ItemInfo (row_id, Id, Grade) VALUES (9001, 'ITEM_PARCEL_BOX_01', 'RARE')");
        st.execute(
            "INSERT INTO game_character (id, account, name, level, gold, dia, delete_at) "
                + "VALUES (102, 'friend_acc', 'FriendBeta', 60, 10000, 0, NULL)");
        st.execute(
            "INSERT INTO game_character (id, account, name, level, gold, dia, delete_at) "
                + "VALUES (103, 'deleted_acc', 'DeletedUser', 60, 10000, 0, '2026-01-01T00:00:00Z')");
      }
      insertInventory(db, 101, 1, 2, 6001L, "ITEM_PARCEL_BOX_01", 3);
      Session session = makeSession(101, 906, "hero_acc");

      // 1) Non-existent recipient
      Map<String, Object> missing = dispatchAndDecode(
          db, session, P12InventoryTransformService.OP_SEND_PARCEL_BOX, encodeParcelBody("GhostPlayer", 1, 2));
      check(((Number) missing.get("Result")).intValue() == 1, "case6 non-existent recipient Result==1");
      check(queryStackCount(db, 101, 1, 2) == 3, "case6 non-existent recipient sender stack untouched");

      // 2) Deleted recipient
      Map<String, Object> deleted = dispatchAndDecode(
          db, session, P12InventoryTransformService.OP_SEND_PARCEL_BOX, encodeParcelBody("DeletedUser", 1, 2));
      check(((Number) deleted.get("Result")).intValue() == 1, "case6 deleted recipient Result==1");
      check(queryStackCount(db, 101, 1, 2) == 3, "case6 deleted recipient sender stack untouched");

      // 3) Self-send
      Map<String, Object> selfSend = dispatchAndDecode(
          db, session, P12InventoryTransformService.OP_SEND_PARCEL_BOX, encodeParcelBody("HeroAlpha", 1, 2));
      check(((Number) selfSend.get("Result")).intValue() == 1, "case6 self-send Result==1");
      check(queryStackCount(db, 101, 1, 2) == 3, "case6 self-send sender stack untouched");

      // 4) Valid delivery to FriendBeta
      Map<String, Object> ok = dispatchAndDecode(
          db, session, P12InventoryTransformService.OP_SEND_PARCEL_BOX, encodeParcelBody("FriendBeta", 1, 2));
      check(((Number) ok.get("Result")).intValue() == 0, "case6 valid recipient Result==0");
      check(queryStackCount(db, 101, 1, 2) == 2, "case6 valid delivery deducted sender by 1");
      check(queryItemTotalCount(db, 102, "ITEM_PARCEL_BOX_01") == 1, "case6 FriendBeta received 1 item");
      check(queryCount(db, "SELECT item_row_id FROM character_inventory WHERE character_id = 102 AND item_id = 'ITEM_PARCEL_BOX_01'") == 9001,
          "case6 FriendBeta item_row_id matches ItemInfo.row_id");
      check(queryCount(db, "SELECT COUNT(*) FROM p12_parcel_box_delivery WHERE character_id = 101 AND target_character_id = 102 AND item_row_id = 9001 AND granted_uid > 0") == 1,
          "case6 delivery audit persisted");

      // 5) Full recipient bag triggers full transaction rollback
      for (int slot = 0; slot < InventoryDao.SLOT_COUNT; slot++) {
        if (queryStackCount(db, 102, 1, slot) == 0) {
          insertInventory(db, 102, 1, slot, 6100L + slot, "ITEM_FILLER_" + slot, 1);
        }
      }
      Map<String, Object> fullRecipient = dispatchAndDecode(
          db, session, P12InventoryTransformService.OP_SEND_PARCEL_BOX, encodeParcelBody("FriendBeta", 1, 2));
      check(((Number) fullRecipient.get("Result")).intValue() == 1, "case6 full recipient bag Result==1");
      check(queryStackCount(db, 101, 1, 2) == 2, "case6 full recipient bag rolled back sender stack");
      check(queryCount(db, "SELECT COUNT(*) FROM p12_parcel_box_delivery WHERE character_id = 101") == 1,
          "case6 full recipient bag rolled back delivery audit");

      P12WaveRouter.flushBatchEngine(db);
      SqliteWriteBatchEngine shared = P12WaveRouter.batchEngineFor(db);
      check(shared != null && shared.errors() == 0L, "case6 WAL errors == 0");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      restoreProp(prevProp);
    }
  }

  private static void verifyCase7ExpSupportUpstreamRowIdAndVanillaExp() throws Exception {
    String prevProp = System.getProperty(P12TownConvenienceService.RESOURCE_DIR_PROP);
    Path dir = Files.createTempDirectory("p12-town-case7-");
    Files.writeString(
        dir.resolve(P12TownConvenienceService.EXP_SUPPORT_TABLE_FILE),
        "step_index\treward_item_id\treward_count\ttarget_tab\texp_amount\n"
            + "1\tITEM_EXP_POTION_01\t3\t1\t350\n",
        StandardCharsets.UTF_8);
    System.setProperty(P12TownConvenienceService.RESOURCE_DIR_PROP, dir.toString());

    Database db = new Database(dir.resolve("stock.db").toString());
    try {
      seedStockSchema(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("ALTER TABLE game_character ADD COLUMN exp INTEGER NOT NULL DEFAULT 0");
        st.execute("UPDATE game_character SET level = 1, exp = 0 WHERE id = 101");
        st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, Grade TEXT)");
        st.execute("INSERT INTO ItemInfo (row_id, Id, Grade) VALUES (7777, 'ITEM_EXP_POTION_01', 'EPIC')");
        st.execute("CREATE TABLE character_exp_curve (level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)");
        st.execute("INSERT INTO character_exp_curve (level, required_exp) VALUES (1, 200), (2, 500), (3, 1000)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open()) {
        P12TownConvenienceService.recordExpSupportProgressInTx(conn, 101, 400L, 1, 1000L);
        P12TownConvenienceService.recordExpSupportProgressInTx(conn, 101, 250L, 1, 2000L);
      }
      check(queryCount(db, "SELECT point FROM p12_exp_support_state WHERE character_id = 101") == 650,
          "case7 recordExpSupportProgressInTx accumulated point==650");
      check(queryCount(db, "SELECT receivable_count FROM p12_exp_support_state WHERE character_id = 101") == 2,
          "case7 recordExpSupportProgressInTx accumulated receivable_count==2");

      Session session = makeSession(101, 907, "hero_acc");
      Map<String, Object> overrides = P12WaveHandlers.applyBusinessLogic(
          dao, session, P12BinaryWireCodec.route(P12InventoryTransformService.OP_EXP_SUPPORT_ITEM),
          new Packet(P12InventoryTransformService.OP_EXP_SUPPORT_ITEM, new byte[0]));
      check(((Number) overrides.get("Result")).intValue() == 0, "case7 0xE1A6 Result==0");
      check(queryCount(db, "SELECT item_row_id FROM character_inventory WHERE character_id = 101 AND item_id = 'ITEM_EXP_POTION_01'") == 7777,
          "case7 0xE1A6 item_row_id matches ItemInfo.row_id (7777, not stepIndex 1)");
      check(queryCount(db, "SELECT level FROM game_character WHERE id = 101") == 2,
          "case7 0xE1A6 leveled up via character_exp_curve to level 2");
      check(queryCount(db, "SELECT exp FROM game_character WHERE id = 101") == 150,
          "case7 0xE1A6 remaining exp == 150 after level-up");
      Object progSync = overrides.get(P12StockSaveBridge.PROGRESSION_SYNC_KEY);
      check(progSync instanceof CharacterProgressionDao.Change change && change.applied(),
          "case7 0xE1A6 attached PROGRESSION_SYNC_KEY");

      P12WaveRouter.flushBatchEngine(db);
      SqliteWriteBatchEngine shared = P12WaveRouter.batchEngineFor(db);
      check(shared == null || shared.errors() == 0L, "case7 WAL errors == 0");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      restoreProp(prevProp);
    }
  }

  private static void verifyCase8Summon8BytePayloadPerNpcDailyAndRollover() throws Exception {
    String prevProp = System.getProperty(P12TownConvenienceService.RESOURCE_DIR_PROP);
    Path dir = Files.createTempDirectory("p12-town-case8-");
    Files.writeString(
        dir.resolve(P12TownConvenienceService.SUMMON_NPC_TABLE_FILE),
        "item_id\tnpc_id\tmax_challenge_count\trevive_limit_count\n"
            + "ITEM_SUMMON_A\tNPC_ALPHA\t2\t1\n"
            + "ITEM_SUMMON_B\tNPC_BETA\t1\t3\n",
        StandardCharsets.UTF_8);
    System.setProperty(P12TownConvenienceService.RESOURCE_DIR_PROP, dir.toString());

    Database db = new Database(dir.resolve("stock.db").toString());
    try {
      seedStockSchema(db);
      insertInventory(db, 101, 1, 2, 8001L, "ITEM_SUMMON_A", 4);
      insertInventory(db, 101, 1, 3, 8002L, "ITEM_SUMMON_B", 2);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(101, 908, "hero_acc");

      // 1) 8-byte payload with high 16-bit set (0x00010002 = 65538) must NOT be truncated to slot 2
      Map<String, Object> truncatedPrep = dispatchAndDecode(
          db, session, P12InventoryTransformService.OP_SUMMON_NPC_PREPARE, encodeSlotBody8(1, 0x00010002));
      check(((Number) truncatedPrep.get("Result")).intValue() == 1,
          "case8 8-byte high-slot 0x00010002 rejected without truncation");

      // 2) Valid 8-byte payload summons NPC_ALPHA twice (max=2), 3rd rejected
      Map<String, Object> a1 = P12WaveHandlers.applyBusinessLogic(
          dao, session, P12BinaryWireCodec.route(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM),
          new Packet(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM, encodeSlotBody8(1, 2)));
      check(((Number) a1.get("Result")).intValue() == 0, "case8 NPC_ALPHA #1 Result==0");
      Packet pA1 = (Packet) a1.get(P12TownConvenienceService.SUMMON_NPC_PUSH_KEY);
      check(((Number) P12BinaryWireCodec.decodeS2c(pA1.opcode(), pA1.body()).get("RemainingChallengeCount")).longValue() == 1L,
          "case8 NPC_ALPHA #1 remaining==1");

      Map<String, Object> a2 = P12WaveHandlers.applyBusinessLogic(
          dao, session, P12BinaryWireCodec.route(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM),
          new Packet(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM, encodeSlotBody8(1, 2)));
      check(((Number) a2.get("Result")).intValue() == 0, "case8 NPC_ALPHA #2 Result==0");
      Packet pA2 = (Packet) a2.get(P12TownConvenienceService.SUMMON_NPC_PUSH_KEY);
      check(((Number) P12BinaryWireCodec.decodeS2c(pA2.opcode(), pA2.body()).get("RemainingChallengeCount")).longValue() == 0L,
          "case8 NPC_ALPHA #2 remaining==0");

      Map<String, Object> a3 = P12WaveHandlers.applyBusinessLogic(
          dao, session, P12BinaryWireCodec.route(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM),
          new Packet(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM, encodeSlotBody8(1, 2)));
      check(((Number) a3.get("Result")).intValue() == 1, "case8 NPC_ALPHA #3 rejected at daily cap");
      check(queryStackCount(db, 101, 1, 2) == 2, "case8 NPC_ALPHA #3 did not deduct item");

      // 3) NPC_BETA has independent daily count (not blocked by NPC_ALPHA)
      Map<String, Object> b1 = P12WaveHandlers.applyBusinessLogic(
          dao, session, P12BinaryWireCodec.route(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM),
          new Packet(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM, encodeSlotBody8(1, 3)));
      check(((Number) b1.get("Result")).intValue() == 0, "case8 NPC_BETA #1 succeeds independently");
      Packet pB1 = (Packet) b1.get(P12TownConvenienceService.SUMMON_NPC_PUSH_KEY);
      check(((Number) P12BinaryWireCodec.decodeS2c(pB1.opcode(), pB1.body()).get("RemainingChallengeCount")).longValue() == 0L,
          "case8 NPC_BETA #1 remaining==0");

      // 4) Simulate day rollover for NPC_ALPHA -> today's count resets to 0
      String yesterday = LocalDate.now().minusDays(1).toString();
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "UPDATE p12_npc_summon_daily SET day_key = ? WHERE character_id = 101 AND npc_id = 'NPC_ALPHA'")) {
        ps.setString(1, yesterday);
        ps.executeUpdate();
      }
      Map<String, Object> aNextDay = P12WaveHandlers.applyBusinessLogic(
          dao, session, P12BinaryWireCodec.route(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM),
          new Packet(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM, encodeSlotBody8(1, 2)));
      check(((Number) aNextDay.get("Result")).intValue() == 0, "case8 NPC_ALPHA resets after day rollover");
      Packet pNext = (Packet) aNextDay.get(P12TownConvenienceService.SUMMON_NPC_PUSH_KEY);
      check(((Number) P12BinaryWireCodec.decodeS2c(pNext.opcode(), pNext.body()).get("RemainingChallengeCount")).longValue() == 1L,
          "case8 NPC_ALPHA after rollover remaining==1");

      P12WaveRouter.flushBatchEngine(db);
      SqliteWriteBatchEngine shared = P12WaveRouter.batchEngineFor(db);
      check(shared == null || shared.errors() == 0L, "case8 WAL errors == 0");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      restoreProp(prevProp);
    }
  }

  private static void verifyCase9ParcelExpireAndBindTypeGuards() throws Exception {
    String prevProp = System.getProperty(P12TownConvenienceService.RESOURCE_DIR_PROP);
    Path dir = Files.createTempDirectory("p12-town-case9-");
    Files.writeString(
        dir.resolve(P12TownConvenienceService.PARCEL_BOX_TABLE_FILE),
        "item_id\tconsume_count\n"
            + "ITEM_PARCEL_OK\t1\n"
            + "ITEM_PARCEL_BOE\t1\n"
            + "ITEM_PARCEL_BOP\t1\n"
            + "ITEM_PARCEL_ACCT\t1\n",
        StandardCharsets.UTF_8);
    System.setProperty(P12TownConvenienceService.RESOURCE_DIR_PROP, dir.toString());

    Database db = new Database(dir.resolve("stock.db").toString());
    try {
      seedStockSchema(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT");
        st.execute("ALTER TABLE character_inventory ADD COLUMN is_bound INTEGER NOT NULL DEFAULT 0");
        st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, Grade TEXT, BindType TEXT)");
        st.execute("INSERT INTO ItemInfo VALUES (9101, 'ITEM_PARCEL_OK', 'RARE', 'NONE')");
        st.execute("INSERT INTO ItemInfo VALUES (9102, 'ITEM_PARCEL_BOE', 'RARE', 'BIND_ON_EQUIP')");
        st.execute("INSERT INTO ItemInfo VALUES (9103, 'ITEM_PARCEL_BOP', 'RARE', 'BIND_ON_PICKUP')");
        st.execute("INSERT INTO ItemInfo VALUES (9104, 'ITEM_PARCEL_ACCT', 'RARE', 'BIND_TO_ACCOUNT')");
        st.execute(
            "INSERT INTO game_character (id, account, name, level, gold, dia) "
                + "VALUES (102, 'friend_acc', 'FriendBeta', 60, 10000, 0)");
      }
      insertInventory(db, 101, 1, 0, 9101L, "ITEM_PARCEL_OK", 2);
      insertInventory(db, 101, 1, 1, 9102L, "ITEM_PARCEL_OK", 2);
      insertInventory(db, 101, 1, 2, 9103L, "ITEM_PARCEL_BOP", 2);
      insertInventory(db, 101, 1, 3, 9104L, "ITEM_PARCEL_ACCT", 2);
      insertInventory(db, 101, 1, 4, 9105L, "ITEM_PARCEL_BOE", 2);
      insertInventory(db, 101, 1, 5, 9106L, "ITEM_PARCEL_OK", 2);
      insertInventory(db, 101, 1, 6, 9107L, "ITEM_PARCEL_BOE", 2);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE character_inventory SET expire_time = '2020-01-01 00:00:00' WHERE character_id = 101 AND slot_index = 0");
        st.execute("UPDATE character_inventory SET expire_time = 'not-a-timestamp' WHERE character_id = 101 AND slot_index = 1");
        st.execute("UPDATE character_inventory SET is_bound = 1 WHERE character_id = 101 AND slot_index = 4");
        st.execute("UPDATE character_inventory SET expire_time = '2099-01-01 00:00:00' WHERE character_id = 101 AND slot_index = 5");
      }
      Session session = makeSession(101, 909, "hero_acc");

      // Expired item rejected
      Map<String, Object> expired = dispatchAndDecode(
          db, session, P12InventoryTransformService.OP_SEND_PARCEL_BOX, encodeParcelBody("FriendBeta", 1, 0));
      check(((Number) expired.get("Result")).intValue() == 1, "case9 expired item rejected");
      check(queryStackCount(db, 101, 1, 0) == 2, "case9 expired item untouched");

      // Malformed expire_time rejected
      Map<String, Object> badExpire = dispatchAndDecode(
          db, session, P12InventoryTransformService.OP_SEND_PARCEL_BOX, encodeParcelBody("FriendBeta", 1, 1));
      check(((Number) badExpire.get("Result")).intValue() == 1, "case9 malformed expire_time rejected");
      check(queryStackCount(db, 101, 1, 1) == 2, "case9 malformed expire_time untouched");

      // BIND_ON_PICKUP rejected
      Map<String, Object> bop = dispatchAndDecode(
          db, session, P12InventoryTransformService.OP_SEND_PARCEL_BOX, encodeParcelBody("FriendBeta", 1, 2));
      check(((Number) bop.get("Result")).intValue() == 1, "case9 BIND_ON_PICKUP rejected");
      check(queryStackCount(db, 101, 1, 2) == 2, "case9 BIND_ON_PICKUP untouched");

      // BIND_TO_ACCOUNT rejected
      Map<String, Object> acct = dispatchAndDecode(
          db, session, P12InventoryTransformService.OP_SEND_PARCEL_BOX, encodeParcelBody("FriendBeta", 1, 3));
      check(((Number) acct.get("Result")).intValue() == 1, "case9 BIND_TO_ACCOUNT rejected");
      check(queryStackCount(db, 101, 1, 3) == 2, "case9 BIND_TO_ACCOUNT untouched");

      // Instance-bound BoE rejected
      Map<String, Object> boundInstance = dispatchAndDecode(
          db, session, P12InventoryTransformService.OP_SEND_PARCEL_BOX, encodeParcelBody("FriendBeta", 1, 4));
      check(((Number) boundInstance.get("Result")).intValue() == 1, "case9 is_bound=1 rejected");
      check(queryStackCount(db, 101, 1, 4) == 2, "case9 is_bound=1 untouched");

      // Unexpired NONE item succeeds
      Map<String, Object> validFuture = dispatchAndDecode(
          db, session, P12InventoryTransformService.OP_SEND_PARCEL_BOX, encodeParcelBody("FriendBeta", 1, 5));
      check(((Number) validFuture.get("Result")).intValue() == 0, "case9 future expire_time + NONE allowed");
      check(queryStackCount(db, 101, 1, 5) == 1, "case9 future NONE sender deducted");
      check(queryItemTotalCount(db, 102, "ITEM_PARCEL_OK") == 1, "case9 future NONE delivered");

      // Unbound BIND_ON_EQUIP succeeds
      Map<String, Object> validBoe = dispatchAndDecode(
          db, session, P12InventoryTransformService.OP_SEND_PARCEL_BOX, encodeParcelBody("FriendBeta", 1, 6));
      check(((Number) validBoe.get("Result")).intValue() == 0, "case9 unbound BIND_ON_EQUIP allowed");
      check(queryStackCount(db, 101, 1, 6) == 1, "case9 unbound BoE sender deducted");
      check(queryItemTotalCount(db, 102, "ITEM_PARCEL_BOE") == 1, "case9 unbound BoE delivered");

      P12WaveRouter.flushBatchEngine(db);
      SqliteWriteBatchEngine shared = P12WaveRouter.batchEngineFor(db);
      check(shared != null && shared.errors() == 0L, "case9 WAL errors == 0");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      restoreProp(prevProp);
    }
  }

  private static void verifyCase10OnlineParcelRecipient60812Sync() throws Exception {
    String prevProp = System.getProperty(P12TownConvenienceService.RESOURCE_DIR_PROP);
    Path dir = Files.createTempDirectory("p12-town-case10-");
    Files.writeString(
        dir.resolve(P12TownConvenienceService.PARCEL_BOX_TABLE_FILE),
        "item_id\tconsume_count\nITEM_PARCEL_BOX_01\t1\n",
        StandardCharsets.UTF_8);
    System.setProperty(P12TownConvenienceService.RESOURCE_DIR_PROP, dir.toString());

    Path dbPath = dir.resolve("stock.db");
    Database db = new Database(dbPath.toString());
    EmbeddedChannel senderCh = new EmbeddedChannel();
    EmbeddedChannel recipientCh = new EmbeddedChannel();
    GameContext ctx = null;
    try {
      db.applySchema();
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
                + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
                + "item_serial INTEGER NOT NULL DEFAULT 1, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
                + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, "
                + "grade TEXT NOT NULL DEFAULT 'NORMAL', durability REAL NOT NULL DEFAULT 100.0, "
                + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, "
                + "tab INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, "
                + "expire_time TEXT, option_choice TEXT NOT NULL DEFAULT '')");
        st.execute(
            "CREATE TABLE IF NOT EXISTS ItemInfo ("
                + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, "
                + "InventoryTab TEXT DEFAULT 'NORMAL', BindType TEXT DEFAULT 'NONE', "
                + "ItemLevel INTEGER DEFAULT 60, Grade TEXT DEFAULT 'RARE', "
                + "EquipInfo_EquipPart TEXT DEFAULT '', EquipInfo_MaxDurability REAL DEFAULT 100.0, "
                + "EquipInfo_BaseStatusId TEXT DEFAULT '', src_file TEXT DEFAULT 'Item.xml', "
                + "EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)");
        st.execute(
            "INSERT OR REPLACE INTO ItemInfo (row_id, Id, Grade, BindType) "
                + "VALUES (9201, 'ITEM_PARCEL_BOX_01', 'RARE', 'NONE')");
        st.execute(
            "CREATE TABLE IF NOT EXISTS item_detail("
                + "equip_id INTEGER PRIMARY KEY, item_def_id TEXT DEFAULT '', "
                + "item_level INTEGER DEFAULT 60, grade TEXT DEFAULT 'MIDDLE', "
                + "attack_power REAL DEFAULT 0, src_file TEXT DEFAULT 'Item.xml')");
        st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
        st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS equipment_instance_status("
                + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
                + "value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))");
        st.execute("INSERT OR IGNORE INTO account(id, login, password_hash) VALUES (1001, 'hero_acc', 'x'), (1002, 'friend_acc', 'x')");
        st.execute(
            "INSERT OR REPLACE INTO game_character (id, account_id, name, class_id, level, exp, gold, dia, slot_index) "
                + "VALUES (101, 1001, 'HeroAlpha', 1, 65, 0, 50000, 100, 0), "
                + "(102, 1002, 'FriendBeta', 1, 60, 0, 10000, 0, 0)");
      }
      insertInventory(db, 101, 1, 2, 9201L, "ITEM_PARCEL_BOX_01", 3);
      ctx = openGameContext(dbPath, db);
      Session sender = makeOnlineSession(senderCh, 101, 910, "hero_acc", true, 100.0);
      Session recipient = makeOnlineSession(recipientCh, 102, 911, "friend_acc", true, 100.0);
      ctx.sessions().add(sender);
      ctx.sessions().claimAccountOwnership(sender);
      ctx.sessions().add(recipient);
      ctx.sessions().claimAccountOwnership(recipient);

      boolean handled = P12WaveRouter.tryHandle(
          ctx, sender, new Packet(P12InventoryTransformService.OP_SEND_PARCEL_BOX, encodeParcelBody("FriendBeta", 1, 2)));
      check(handled, "case10 online 0xC82A handled via tryHandle");
      List<Packet> senderFrames = drainPackets(senderCh);
      List<Packet> recipientFrames = drainPackets(recipientCh);
      check(senderFrames.stream().anyMatch(p -> p.opcode() == 60812),
          "case10 sender received 60812 inventory sync");
      check(recipientFrames.stream().anyMatch(p -> p.opcode() == 60812),
          "case10 online recipient received 60812 inventory sync");
      check(queryStackCount(db, 101, 1, 2) == 2, "case10 sender stack deducted to 2");
      check(queryItemTotalCount(db, 102, "ITEM_PARCEL_BOX_01") == 1, "case10 recipient stack == 1");

      // Offline recipient still succeeds without error
      ctx.sessions().remove(recipient);
      recipientCh.close();
      boolean handledOffline = P12WaveRouter.tryHandle(
          ctx, sender, new Packet(P12InventoryTransformService.OP_SEND_PARCEL_BOX, encodeParcelBody("FriendBeta", 1, 2)));
      check(handledOffline, "case10 offline recipient 0xC82A handled");
      check(queryStackCount(db, 101, 1, 2) == 1, "case10 sender stack deducted to 1");
      check(queryItemTotalCount(db, 102, "ITEM_PARCEL_BOX_01") == 2, "case10 offline recipient stack == 2");

      P12WaveRouter.flushBatchEngine(db);
      SqliteWriteBatchEngine shared = P12WaveRouter.batchEngineFor(db);
      check(shared != null && shared.errors() == 0L, "case10 WAL errors == 0");
    } finally {
      if (ctx != null) {
        ctx.close();
      }
      NpcClassifier.bindDatabase(null);
      senderCh.finishAndReleaseAll();
      recipientCh.finishAndReleaseAll();
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      restoreProp(prevProp);
    }
  }

  private static void verifyCase11OnlineSummonFailurePushAndAllTownGates() throws Exception {
    String prevProp = System.getProperty(P12TownConvenienceService.RESOURCE_DIR_PROP);
    Path dir = Files.createTempDirectory("p12-town-case11-");
    Files.writeString(
        dir.resolve(P12TownConvenienceService.PARCEL_BOX_TABLE_FILE),
        "item_id\tconsume_count\nITEM_PARCEL_BOX_01\t1\n", StandardCharsets.UTF_8);
    Files.writeString(
        dir.resolve(P12TownConvenienceService.EXP_SUPPORT_TABLE_FILE),
        "step_index\treward_item_id\treward_count\ttarget_tab\n1\tITEM_EXP_POTION_01\t2\t1\n",
        StandardCharsets.UTF_8);
    Files.writeString(
        dir.resolve(P12TownConvenienceService.SUMMON_NPC_TABLE_FILE),
        "item_id\tnpc_id\tmax_challenge_count\trevive_limit_count\nITEM_SUMMON_CAP1\tNPC_CAP1\t1\t1\n",
        StandardCharsets.UTF_8);
    System.setProperty(P12TownConvenienceService.RESOURCE_DIR_PROP, dir.toString());

    Database db = new Database(dir.resolve("stock.db").toString());
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      seedStockSchema(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO game_character (id, account, name, level, gold, dia) "
                + "VALUES (102, 'friend_acc', 'FriendBeta', 60, 10000, 0)");
      }
      insertInventory(db, 101, 1, 2, 9301L, "ITEM_PARCEL_BOX_01", 2);
      insertInventory(db, 101, 1, 4, 9302L, "ITEM_SUMMON_CAP1", 2);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      P12TownConvenienceService.ensureSchema(dao);
      try (Connection conn = db.open()) {
        P12TownConvenienceService.recordExpSupportProgressInTx(conn, 101, 500L, 1, 1000L);
      }

      // 1) Outside-town & dead gates reject all 4 opcodes with zero DB writes and zero 0xD66C push
      Session outside = makeOnlineSession(channel, 101, 912, "hero_acc", false, 100.0);
      Session dead = makeOnlineSession(channel, 101, 912, "hero_acc", true, 0.0);
      for (Session blocked : List.of(outside, dead)) {
        Map<String, Object> pRes = dispatchAndDecode(
            db, blocked, P12InventoryTransformService.OP_SEND_PARCEL_BOX, encodeParcelBody("FriendBeta", 1, 2));
        check(((Number) pRes.get("Result")).intValue() == 1, "case11 gate blocks 0xC82A");
        Map<String, Object> eRes = dispatchAndDecode(
            db, blocked, P12InventoryTransformService.OP_EXP_SUPPORT_ITEM, new byte[0]);
        check(((Number) eRes.get("Result")).intValue() == 1, "case11 gate blocks 0xE1A6");
        Map<String, Object> prepRes = dispatchAndDecode(
            db, blocked, P12InventoryTransformService.OP_SUMMON_NPC_PREPARE, encodeSlotBody(1, 4));
        check(((Number) prepRes.get("Result")).intValue() == 1, "case11 gate blocks 0x1926");
        List<Packet> sOut = new ArrayList<>();
        P12WaveRouter.dispatch(
            db, blocked, new Packet(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM, encodeSlotBody8(1, 4)),
            sOut::add);
        check(sOut.isEmpty(), "case11 gate blocks 0x5018 with zero 0xD66C push");
      }
      check(queryStackCount(db, 101, 1, 2) == 2, "case11 gate left parcel stack untouched");
      check(queryStackCount(db, 101, 1, 4) == 2, "case11 gate left summon stack untouched");
      check(queryCount(db, "SELECT receivable_count FROM p12_exp_support_state WHERE character_id = 101") == 1,
          "case11 gate left exp support receivable untouched");

      // 2) In-town alive session: 0x5018 missing item fails with 0xD66C Result=1
      Session liveTown = makeOnlineSession(channel, 101, 912, "hero_acc", true, 100.0);
      List<Packet> missingSlotOut = new ArrayList<>();
      P12WaveRouter.dispatch(
          db, liveTown, new Packet(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM, encodeSlotBody8(1, 9)),
          missingSlotOut::add);
      check(missingSlotOut.size() == 1
          && missingSlotOut.get(0).opcode() == P12TownConvenienceService.S2C_SUMMON_NPC_BY_ITEM,
          "case11 in-town missing item 0x5018 emits 0xD66C failure push");
      Map<String, Object> failMissing = P12BinaryWireCodec.decodeS2c(
          missingSlotOut.get(0).opcode(), missingSlotOut.get(0).body());
      check(((Number) failMissing.get("Result")).intValue() == 1, "case11 missing item 0xD66C Result==1");

      // 3) In-town alive session: 1st summon succeeds (Result=0), 2nd hits daily cap -> 0xD66C Result=1
      List<Packet> firstOk = new ArrayList<>();
      P12WaveRouter.dispatch(
          db, liveTown, new Packet(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM, encodeSlotBody8(1, 4)),
          firstOk::add);
      check(firstOk.size() == 1, "case11 1st summon emitted 0xD66C");
      check(((Number) P12BinaryWireCodec.decodeS2c(firstOk.get(0).opcode(), firstOk.get(0).body()).get("Result")).intValue() == 0,
          "case11 1st summon Result==0");
      check(queryStackCount(db, 101, 1, 4) == 1, "case11 1st summon deducted item");

      List<Packet> capFail = new ArrayList<>();
      P12WaveRouter.dispatch(
          db, liveTown, new Packet(P12InventoryTransformService.OP_SUMMON_NPC_BY_ITEM, encodeSlotBody8(1, 4)),
          capFail::add);
      check(capFail.size() == 1
          && capFail.get(0).opcode() == P12TownConvenienceService.S2C_SUMMON_NPC_BY_ITEM,
          "case11 daily cap 0x5018 emits 0xD66C failure push");
      Map<String, Object> failCap = P12BinaryWireCodec.decodeS2c(capFail.get(0).opcode(), capFail.get(0).body());
      check(((Number) failCap.get("Result")).intValue() == 1, "case11 daily cap 0xD66C Result==1");
      check(queryStackCount(db, 101, 1, 4) == 1, "case11 daily cap did not deduct item");

      P12WaveRouter.flushBatchEngine(db);
      SqliteWriteBatchEngine shared = P12WaveRouter.batchEngineFor(db);
      check(shared != null && shared.errors() == 0L, "case11 WAL errors == 0");
    } finally {
      channel.finishAndReleaseAll();
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      restoreProp(prevProp);
    }
  }

  private static GameContext openGameContext(Path dbPath, Database db) throws Exception {
    String prevDb = System.getProperty("jfzr.db.path");
    String prevResource = System.getProperty("jfzr.resource.root");
    System.setProperty("jfzr.db.path", dbPath.toString());
    if (prevResource == null && Files.isDirectory(Path.of("resource-minimal"))) {
      System.setProperty("jfzr.resource.root", Path.of("resource-minimal").toAbsolutePath().normalize().toString());
    } else if (prevResource == null && Files.isDirectory(Path.of("../resource-minimal"))) {
      System.setProperty("jfzr.resource.root", Path.of("../resource-minimal").toAbsolutePath().normalize().toString());
    }
    try {
      ServerConfig config = ServerConfig.load();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } finally {
      restoreSysProp("jfzr.db.path", prevDb);
      restoreSysProp("jfzr.resource.root", prevResource);
    }
  }

  private static void restoreSysProp(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            byte[] body = Arrays.copyOfRange(raw, pos + FrameCodec.HEADER_LEN, pos + len);
            out.add(new Packet(op, body));
            pos += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static void restoreProp(String prevProp) {
    if (prevProp == null) {
      System.clearProperty(P12TownConvenienceService.RESOURCE_DIR_PROP);
    } else {
      System.setProperty(P12TownConvenienceService.RESOURCE_DIR_PROP, prevProp);
    }
  }

  public static void main(String[] args) throws Exception {
    verifyCase1MissingTablesFailClosed();
    verifyCase2PositiveLoopAndRelog();
    verifyCase3InvalidAndRollback();
    verifyCase4PetBranchesUntouched();
    verifyCase5OnlinePushPipelineAndTownGate();
    verifyCase6ParcelRecipientAndAtomicRollback();
    verifyCase7ExpSupportUpstreamRowIdAndVanillaExp();
    verifyCase8Summon8BytePayloadPerNpcDailyAndRollover();
    verifyCase9ParcelExpireAndBindTypeGuards();
    verifyCase10OnlineParcelRecipient60812Sync();
    verifyCase11OnlineSummonFailurePushAndAllTownGates();
    System.out.println("{\"p12TownConvenienceAssertions\":" + assertions + ",\"status\":\"PASS\"}");
  }
}
