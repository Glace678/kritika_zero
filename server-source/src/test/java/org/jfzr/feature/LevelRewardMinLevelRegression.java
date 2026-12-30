// 【模块职责】验证 0x31BA 等级奖励与原子领奖入口将最小可领取等级统一收紧为 2。
// 【上游入口与下游输出】直接调用 LevelRewardActions.handleLevelUpReward 与 claimLevelRewardAtomic，核对 SQLite 真实落盘状态。
// 【线程模型与不变量】隔离临时 SQLite 库单线程执行；level=1 绝不写入金币、背包或领奖表，level>=2 正常发奖且幂等防重领。
// 【安全修改指南（供人类与轻量 AI 阅读）】覆盖未升级 Lv.1 拒绝、协议入口边界校验、升至 Lv.2 正常领取与幂等重领、旧存档 lv_1 兼容。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;

public final class LevelRewardMinLevelRegression {
  private static final int OP_LV_REWARD_C2S = 0x31BA;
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
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS LevelRewardMinLevelRegression: level>=2 bound, lv1 rejected, lv2 idempotent, legacy lv_1 compatible");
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

  private static Packet buildLevelRewardPacket(int level) {
    byte[] payload = new PacketWriter().u32(level).toByteArray();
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
                OP_LV_REWARD_C2S),
            OP_LV_REWARD_C2S >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = step(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(OP_LV_REWARD_C2S, body);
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
