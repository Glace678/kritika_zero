// 【模块职责】验证等级奖励(0x1F72/0x60ED/0x31BA)的最小可领取等级与满背包错误回包回滚语义。
// 【上游入口与下游输出】调用 Phase8GameplayRouter.handle 与 LevelRewardActions，核对出站回包与 SQLite 真实落盘状态。
// 【线程模型与不变量】隔离临时 SQLite 库单线程执行；level=1 与满背包绝不写入金币、背包或领奖表，清理背包后可正常领取。
// 【安全修改指南（供人类与轻量 AI 阅读）】覆盖未升级 Lv.1 拒绝、协议入口边界校验、升至 Lv.2 正常领取、旧存档 lv_1 兼容及满背包三入口回归。

package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class LevelRewardMinLevelRegression {
  private static final int OP_LV_DAILY_C2S = 0x1F72;
  private static final int OP_LV_DAILY_S2C = 0xCEF6;
  private static final int OP_LV_POINT_C2S = 0x60ED;
  private static final int OP_LV_POINT_S2C = 0x7F33;
  private static final int OP_LV_REWARD_C2S = 0x31BA;
  private static final int OP_LV_REWARD_S2C = 0xD5C6;
  private static final int OP_ITEM_ACQUIRED = 60812;
  private static final int[] CRC_TABLE = buildChecksumTable();

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("loop20-level-reward-min2-");
    Path dbFile = dir.resolve("rewards.db");
    try (var db = new Database(dbFile.toString())) {
      seedFixture(db);
      verifyProtocolEntryRejectsInvalidLevels();
      verifyLv1Rejected(db);
      verifyLv2ClaimIdempotent(db);
      verifyLegacyLv1SaveStillAllowsLv2Claim(db);
      verifyBagFullReturnsErrorPacketAndRollsBack(dir);
    } finally {
      deleteDbFiles(dbFile);
      Files.deleteIfExists(dir);
    }
    System.out.println(
        "PASS LevelRewardMinLevelRegression: level>=2 bound, lv1 rejected, lv2 idempotent,"
            + " legacy lv_1 compatible, bag-full 0x1F72/0x60ED/0x31BA error reply & retry");
  }

  private static void verifyProtocolEntryRejectsInvalidLevels() throws Exception {
    expectIllegalArg(
        () -> LevelRewardActions.handleLevelUpReward(null, null, buildLevelRewardPacket(1)),
        "0x31BA level=1 must be rejected at handleLevelUpReward");
    expectIllegalArg(
        () -> LevelRewardActions.handleLevelUpReward(null, null, buildLevelRewardPacket(0)),
        "0x31BA level=0 must be rejected at handleLevelUpReward");
    expectIllegalArg(
        () -> LevelRewardActions.handleLevelUpReward(null, null, buildLevelRewardPacket(101)),
        "0x31BA level=101 must be rejected at handleLevelUpReward");
  }

  private static void verifyLv1Rejected(Database db) throws Exception {
    long lv1CharId = 101L;
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=101");
    long itemsBefore = queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=101");

    expectIllegalArg(
        () -> LevelRewardActions.claimLevelRewardAtomic(db, lv1CharId, 1),
        "new Lv.1 character must not claim level=1 reward");
    expectIllegalArg(
        () -> LevelRewardActions.claimLevelRewardAtomic(db, lv1CharId, 0),
        "level=0 must be rejected");
    expectIllegalArg(
        () -> LevelRewardActions.claimLevelRewardAtomic(db, lv1CharId, 101),
        "level=101 must be rejected");

    require(
        queryLong(db, "SELECT gold FROM game_character WHERE id=101") == goldBefore,
        "rejected level=1 must not change gold");
    require(
        queryLong(db, "SELECT COUNT(*) FROM p8_levelup_reward WHERE character_id=101") == 0,
        "rejected level=1 must not insert p8_levelup_reward");
    require(
        queryLong(db, "SELECT COUNT(*) FROM progression_reward_claim WHERE character_id=101") == 0,
        "rejected level=1 must not insert progression_reward_claim");
    require(
        queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=101") == itemsBefore,
        "rejected level=1 must not grant items");
  }

  private static void verifyLv2ClaimIdempotent(Database db) throws Exception {
    long charId = 101L;
    long goldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=101");
    execSql(db, "UPDATE game_character SET level=2 WHERE id=101");
    expectIllegalArg(
        () -> LevelRewardActions.claimLevelRewardAtomic(db, charId, 1),
        "Lv.2 character must still be rejected for level=1");

    var first = LevelRewardActions.claimLevelRewardAtomic(db, charId, 2);
    require(
        first.resultCode() == 0
            && first.grant().newlyClaimed()
            && first.claimedLevels().equals(List.of(2)),
        "Lv.2 character first level=2 claim must succeed");
    long goldAfterFirst = queryLong(db, "SELECT gold FROM game_character WHERE id=101");
    require(goldAfterFirst > goldBefore, "level=2 claim must credit gold");
    require(
        queryLong(db, "SELECT COUNT(*) FROM p8_levelup_reward WHERE character_id=101 AND reward_level=2") == 1,
        "p8_levelup_reward must record level=2");
    require(
        queryLong(db, "SELECT COUNT(*) FROM progression_reward_claim WHERE character_id=101 AND reward_scope='LEVEL_UP' AND reward_key='lv_2'") == 1,
        "progression_reward_claim must record lv_2");

    var duplicate = LevelRewardActions.claimLevelRewardAtomic(db, charId, 2);
    require(
        duplicate.resultCode() != 0
            && !duplicate.grant().newlyClaimed()
            && duplicate.claimedLevels().equals(List.of(2)),
        "duplicate level=2 claim must be idempotent");
    require(
        queryLong(db, "SELECT gold FROM game_character WHERE id=101") == goldAfterFirst,
        "duplicate level=2 claim must not credit gold again");
  }

  private static void verifyLegacyLv1SaveStillAllowsLv2Claim(Database db) throws Exception {
    long legacyCharId = 102L;
    execSql(db, "INSERT INTO p8_levelup_reward(character_id,reward_level,claimed_at) VALUES(102,1,1000)");
    execSql(
        db,
        "INSERT INTO progression_reward_claim(character_id,reward_scope,reward_key,items_summary,gold_granted,claimed_at) "
            + "VALUES(102,'LEVEL_UP','lv_1','Event_Bind_EnhanceStone:1',1000,1000)");

    expectIllegalArg(
        () -> LevelRewardActions.claimLevelRewardAtomic(db, legacyCharId, 1),
        "legacy save with lv_1 must still reject subsequent level=1 claim");

    var lv2 = LevelRewardActions.claimLevelRewardAtomic(db, legacyCharId, 2);
    require(
        lv2.resultCode() == 0
            && lv2.grant().newlyClaimed()
            && lv2.claimedLevels().equals(List.of(1, 2)),
        "legacy save with lv_1 must still allow level=2 claim and read existing records");
  }

  private static void seedFixture(Database db) throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id INT,level INT,exp INT,updated_at TEXT,gold INTEGER NOT NULL DEFAULT 1000)");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      st.execute("CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, "
              + "MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL, EquipInfo_EquipPart TEXT, "
              + "ItemLevel TEXT, UsableInfo_UseEffect TEXT, EquipInfo_InitialEnhanceLevel TEXT, "
              + "EnhanceInfo_InitialEnhanceLevel TEXT)");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, "
              + "slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, "
              + "durability REAL, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0, "
              + "option_choice TEXT, UNIQUE(character_id, tab, slot_index))");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB',1,'ROLE')");
      st.execute(
          "INSERT INTO ItemInfo VALUES(1,'Event_Bind_EnhanceStone','CONSUME_TAB',99,0,'MIDDLE',0.0,'','18','','0','0')");
      st.execute("INSERT INTO game_character(id,class_id,level,exp,updated_at,gold) VALUES(101,1,1,0,NULL,1000)");
      st.execute("INSERT INTO game_character(id,class_id,level,exp,updated_at,gold) VALUES(102,1,2,0,NULL,1000)");
      ProgressionRewardGrantor.ensureSchema(conn);
      ProgressionSchema.ensureSchema(conn);
    }
  }

  private static void verifyBagFullReturnsErrorPacketAndRollsBack(Path dir) throws Exception {
    Path bagDbFile = dir.resolve("bag_full.db");
    var solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
    try (var db = new Database(bagDbFile.toString(), solo)) {
      seedBagFullFixture(db, 201L);
      assertDirectClaimsThrowBagFull(db, 201L);
      try (var ctx = openGameContext(bagDbFile, db)) {
        var ch = new EmbeddedChannel();
        try {
          var session = registerOwnedSession(ctx, ch, "bag_full_acc", 1L, 201);
          assertBagFullRouterError(ctx, session, ch, buildEnvelopePacket(OP_LV_DAILY_C2S, new byte[0]), OP_LV_DAILY_S2C);
          assertBagFullRouterError(ctx, session, ch, buildEnvelopePacket(OP_LV_POINT_C2S, new byte[0]), OP_LV_POINT_S2C);
          assertBagFullRouterError(ctx, session, ch, buildLevelRewardPacket(2), OP_LV_REWARD_S2C);

          require(
              queryLong(db, "SELECT COUNT(*) FROM progression_reward_claim WHERE character_id=201") == 0,
              "满背包失败后不应写入 progression_reward_claim");
          require(
              queryLong(db, "SELECT COUNT(*) FROM p8_levelup_reward WHERE character_id=201") == 0,
              "满背包失败后不应写入 p8_levelup_reward");
          require(
              queryLong(db, "SELECT gold FROM game_character WHERE id=201") == 1000L,
              "满背包失败后不应变动角色金币");

          execSql(db, "DELETE FROM character_inventory WHERE character_id=201 AND tab=1 AND slot_index=31");
          assertRetryLevelRewardSucceeds(ctx, db, session, ch, 201L);
        } finally {
          ch.finishAndReleaseAll();
        }
      }
    } finally {
      deleteDbFiles(bagDbFile);
    }
  }

  private static void seedBagFullFixture(Database db, long charId) throws Exception {
    db.applySchema();
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INT, paid_expand_level INT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT,"
              + " slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT,"
              + " item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT,"
              + " tab INT, enhance_level INT DEFAULT 0, option_choice TEXT,"
              + " expire_time TEXT DEFAULT '',"
              + " UNIQUE(character_id, tab, slot_index))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status("
              + "instance_id INTEGER, kind TEXT, status_key TEXT, value REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
              + " MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL,"
              + " EquipInfo_EquipPart TEXT, ItemLevel TEXT, UsableInfo_UseEffect TEXT,"
              + " EquipInfo_InitialEnhanceLevel TEXT, EnhanceInfo_InitialEnhanceLevel TEXT,"
              + " src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)");
      st.execute("DELETE FROM InventoryExtendLevelInfo");
      st.execute("DELETE FROM inventory_tab_map");
      st.execute("DELETE FROM ItemInfo");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB',1,'ROLE')");
      st.execute(
          "INSERT INTO ItemInfo VALUES(1,'Event_Bind_EnhanceStone','CONSUME_TAB',99,0,'MIDDLE',"
              + "0.0,'','18','','0','0','ItemInfo_CN.xml','','')");
      st.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'bag_full_acc', '')");
      st.execute(
          "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold) "
              + "VALUES(" + charId + ", 1, 0, 'BagFullHero', 1, 2, 1000)");
      ProgressionRewardGrantor.ensureSchema(conn);
      ProgressionSchema.ensureSchema(conn);
      ProgressionRewardGrantor.recordLevelUp(conn, charId, 1, DailyGrants.businessDay(Instant.now()));
      for (int slot = 0; slot < 32; slot++) {
        st.execute(
            "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial,"
                + " item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped,"
                + " tab, enhance_level) VALUES("
                + charId + ", " + (1000 + slot) + ", " + slot + ", " + (5000 + slot)
                + ", 0, 'Event_Bind_EnhanceStone', 1, 'MIDDLE', 0.0, 99, 0, 1, 0)");
      }
    }
  }

  private static void assertDirectClaimsThrowBagFull(Database db, long charId) throws Exception {
    expectBagFull(
        () -> LevelRewardActions.claimDailyLevelUp(db, charId, Instant.now()),
        "满背包调用 claimDailyLevelUp 必须抛出 RewardInventory.Full");
    expectBagFull(
        () -> LevelRewardActions.claimLevelUpPoint(db, charId),
        "满背包调用 claimLevelUpPoint 必须抛出 RewardInventory.Full");
    expectBagFull(
        () -> LevelRewardActions.claimLevelRewardAtomic(db, charId, 2),
        "满背包调用 claimLevelRewardAtomic 必须抛出 RewardInventory.Full");
  }

  private static void assertBagFullRouterError(
      GameContext ctx, Session session, EmbeddedChannel ch, Packet request, int expectedReplyOp) {
    drainPackets(ch);
    boolean handled = Phase8GameplayRouter.handle(ctx, session, request);
    require(handled, "Phase8GameplayRouter 必须处理 0x" + Integer.toHexString(request.opcode()));
    List<Packet> replies = drainPackets(ch);
    require(
        replies.size() == 1,
        "满背包请求 0x" + Integer.toHexString(request.opcode()) + " 应只返回 1 条错误回包，实际=" + replies.size());
    Packet reply = replies.get(0);
    require(
        reply.opcode() == expectedReplyOp,
        "错误回包 opcode 不匹配，期望=0x" + Integer.toHexString(expectedReplyOp)
            + " 实际=0x" + Integer.toHexString(reply.opcode()));
    require(readTrailingU32(reply.body()) == 1, "满背包错误回包结果码应为 1");
  }

  private static void assertRetryLevelRewardSucceeds(
      GameContext ctx, Database db, Session session, EmbeddedChannel ch, long charId)
      throws Exception {
    drainPackets(ch);
    boolean handled = Phase8GameplayRouter.handle(ctx, session, buildLevelRewardPacket(2));
    require(handled, "清空 1 格背包后重试 0x31BA 必须被处理");
    List<Packet> replies = drainPackets(ch);
    boolean sawItemSync = false;
    Packet rewardReply = null;
    for (Packet pkt : replies) {
      if (pkt.opcode() == OP_ITEM_ACQUIRED) {
        sawItemSync = true;
      } else if (pkt.opcode() == OP_LV_REWARD_S2C) {
        rewardReply = pkt;
      }
    }
    require(sawItemSync, "清空 1 格后重试 0x31BA 应同步道具获得回包");
    require(rewardReply != null, "清空 1 格后重试 0x31BA 应返回 0xD5C6 回包");
    require(readTrailingU32(rewardReply.body()) == 0, "清空 1 格后重试 0x31BA 结果码应为 0");
    require(
        queryLong(db, "SELECT COUNT(*) FROM p8_levelup_reward WHERE character_id=" + charId + " AND reward_level=2") == 1,
        "清空 1 格后重试 0x31BA 应写入 p8_levelup_reward");
    require(
        queryLong(db, "SELECT COUNT(*) FROM progression_reward_claim WHERE character_id=" + charId
            + " AND reward_scope='LEVEL_UP' AND reward_key='lv_2'") == 1,
        "清空 1 格后重试 0x31BA 应写入 progression_reward_claim");
    require(
        queryLong(db, "SELECT gold FROM game_character WHERE id=" + charId) > 1000L,
        "清空 1 格后重试 0x31BA 应发放金币");
  }

  private static Session registerOwnedSession(
      GameContext ctx, EmbeddedChannel ch, String account, long accountId, int charId) {
    Session s = new Session("bag-full-" + charId, ch, Stage.GAME);
    s.account(account);
    s.accountId(accountId);
    s.characterId(charId);
    s.playerSelected(true);
    s.villageEntry(true);
    ctx.sessions().claimAccountOwnership(s);
    return s;
  }

  private static GameContext openGameContext(Path dbPath, Database db) throws Exception {
    String prevDb = System.getProperty("jfzr.db.path");
    System.setProperty("jfzr.db.path", dbPath.toString());
    try {
      ServerConfig config = ServerConfig.load();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } finally {
      if (prevDb == null) {
        System.clearProperty("jfzr.db.path");
      } else {
        System.setProperty("jfzr.db.path", prevDb);
      }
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

  private static int readTrailingU32(byte[] body) {
    require(body.length >= 4, "回包长度不足 4 字节");
    var reader = new PacketReader(Arrays.copyOfRange(body, body.length - 4, body.length));
    return (int) reader.u32();
  }

  private static void deleteDbFiles(Path dbFile) throws Exception {
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile + "-wal"));
    Files.deleteIfExists(Path.of(dbFile + "-shm"));
  }

  private static void expectBagFull(ThrowingCall call, String detail) throws Exception {
    try {
      call.run();
      throw new AssertionError("Expected RewardInventory.Full: " + detail);
    } catch (RewardInventory.Full expected) {
      // Expected when all 32 inventory slots are full.
    }
  }

  private static Packet buildLevelRewardPacket(int level) {
    return buildEnvelopePacket(OP_LV_REWARD_C2S, new PacketWriter().u32(level).toByteArray());
  }

  private static Packet buildEnvelopePacket(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = 0;
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc =
        step(
            step(
                step(
                    step(step(step(0, total), total >>> 8), stream),
                    stream >>> 8),
                opcode),
            opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = step(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int step(int value, int input) {
    return (value << 8 & 65535) ^ CRC_TABLE[(value >>> 8) ^ (input & 255)];
  }

  private static int[] buildChecksumTable() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 65535;
      }
      table[i] = value;
    }
    return table;
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      require(rs.next(), "expected row for: " + sql);
      return rs.getLong(1);
    }
  }

  @FunctionalInterface
  private interface ThrowingCall {
    void run() throws Exception;
  }

  private static void expectIllegalArg(ThrowingCall call, String detail) throws Exception {
    try {
      call.run();
      throw new AssertionError("Expected IllegalArgumentException: " + detail);
    } catch (IllegalArgumentException expected) {
      require(
          "Invalid reward level".equals(expected.getMessage()),
          "unexpected IllegalArgumentException message: " + expected.getMessage());
    }
  }

  private static void require(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError(detail);
    }
  }
}
