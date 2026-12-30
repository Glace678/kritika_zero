// 【模块职责】回归验证 0x31BA 等级奖励与原子领奖入口将最小合法目标等级统一收紧为 2。
// 【上游入口与下游输出】直接调用 LevelRewardActions.handleLevelUpReward 与 claimLevelRewardAtomic，验证 SQLite 零副作用与正常升级领奖。
// 【线程模型与不变量】每次运行使用独立临时 SQLite 库，Lv.1 领奖必被拒且无金币/表写入，Lv.2 领奖成功且幂等防重领。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅修改边界断言时同步核对 LevelRewardActions 与 Phase19ProgressionProof。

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
  private static final int[] CHECKSUM = checksumTable();

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("loop20-lv-reward-min2-");
    Path dbFile = dir.resolve("rewards.db");
    try (var store = new Database(dbFile.toString())) {
      seedFixture(store);
      verifyUnleveledLv1Rejected(store);
      verifyProtocolHandlerRejectsInvalidLevels();
      verifyLv2ClaimAndIdempotency(store);
      verifyLegacyLv1SaveDoesNotBreakLv2(store);
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(dir.resolve("rewards.db-wal"));
      Files.deleteIfExists(dir.resolve("rewards.db-shm"));
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS LevelRewardMinLevelRegression: level=1 rejected, level>=2 works and is idempotent");
  }

  private static void seedFixture(Database store) throws Exception {
    try (var conn = store.open();
        var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, class_id INT, level INT, exp INT,"
              + " updated_at INTEGER, gold INTEGER NOT NULL DEFAULT 1000)");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      st.execute("CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT,"
              + " CashInventoryNumber INT, src_file TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
              + " MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT,"
              + " EquipInfo_MaxDurability REAL, EquipInfo_EquipPart TEXT, ItemLevel TEXT,"
              + " UsableInfo_UseEffect TEXT, EquipInfo_InitialEnhanceLevel TEXT,"
              + " EnhanceInfo_InitialEnhanceLevel TEXT)");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT,"
              + " slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT,"
              + " item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT,"
              + " tab INT, enhance_level INT DEFAULT 0, option_choice TEXT,"
              + " UNIQUE(character_id, tab, slot_index))");
      st.execute(
          "CREATE TABLE p8_levelup_reward(character_id INTEGER NOT NULL,"
              + " reward_level INTEGER NOT NULL, claimed_at INTEGER NOT NULL,"
              + " PRIMARY KEY(character_id, reward_level))");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute(
          "INSERT INTO ItemInfo VALUES(1, 'Event_Bind_EnhanceStone', 'CONSUME_TAB', 99, 0,"
              + " 'MIDDLE', 0.0, '', '18', '', '0', '0')");
      st.execute(
          "INSERT INTO game_character(id, class_id, level, exp, updated_at, gold)"
              + " VALUES(101, 1, 1, 0, NULL, 1000)");
      st.execute(
          "INSERT INTO game_character(id, class_id, level, exp, updated_at, gold)"
              + " VALUES(102, 1, 2, 0, NULL, 1000)");
    }
  }

  private static void verifyUnleveledLv1Rejected(Database store) throws Exception {
    expectInvalidLevel(() -> LevelRewardActions.claimLevelRewardAtomic(store, 101, 1), "lv1 claim");
    expectInvalidLevel(() -> LevelRewardActions.claimLevelRewardAtomic(store, 101, 0), "lv0 claim");
    expectInvalidLevel(
        () -> LevelRewardActions.claimLevelRewardAtomic(store, 101, 101), "lv101 claim");
    need(queryLong(store, "SELECT gold FROM game_character WHERE id=101") == 1000L, "gold unchanged");
    need(
        queryLong(store, "SELECT COUNT(*) FROM p8_levelup_reward WHERE character_id=101") == 0L,
        "p8_levelup_reward has no writes");
    need(
        queryLong(store, "SELECT COUNT(*) FROM character_inventory WHERE character_id=101") == 0L,
        "character_inventory has no writes");
  }

  private static void verifyProtocolHandlerRejectsInvalidLevels() throws Exception {
    expectInvalidLevel(
        () -> LevelRewardActions.handleLevelUpReward(null, null, nativeLevelRewardPacket(1)),
        "0x31BA level=1");
    expectInvalidLevel(
        () -> LevelRewardActions.handleLevelUpReward(null, null, nativeLevelRewardPacket(0)),
        "0x31BA level=0");
    expectInvalidLevel(
        () -> LevelRewardActions.handleLevelUpReward(null, null, nativeLevelRewardPacket(101)),
        "0x31BA level=101");
  }

  private static void verifyLv2ClaimAndIdempotency(Database store) throws Exception {
    exec(store, "UPDATE game_character SET level=2 WHERE id=101");
    expectInvalidLevel(
        () -> LevelRewardActions.claimLevelRewardAtomic(store, 101, 1), "lv1 still rejected at lv2");
    var first = LevelRewardActions.claimLevelRewardAtomic(store, 101, 2);
    need(first.resultCode() == 0, "lv2 claim resultCode should be 0");
    need(first.grant().newlyClaimed(), "lv2 claim should be newlyClaimed");
    need(first.claimedLevels().equals(List.of(2)), "claimedLevels should be [2]");
    long goldAfterFirst = queryLong(store, "SELECT gold FROM game_character WHERE id=101");
    need(goldAfterFirst > 1000L, "lv2 claim should grant gold");
    need(
        queryLong(
                store,
                "SELECT COUNT(*) FROM p8_levelup_reward WHERE character_id=101 AND reward_level=2")
            == 1L,
        "p8_levelup_reward should record level 2");

    var duplicate = LevelRewardActions.claimLevelRewardAtomic(store, 101, 2);
    need(duplicate.resultCode() == 1, "duplicate lv2 claim should return non-zero");
    need(!duplicate.grant().newlyClaimed(), "duplicate lv2 claim should not be newlyClaimed");
    need(duplicate.claimedLevels().equals(List.of(2)), "duplicate claimedLevels should stay [2]");
    need(
        queryLong(store, "SELECT gold FROM game_character WHERE id=101") == goldAfterFirst,
        "duplicate lv2 claim must not double-grant gold");
  }

  private static void verifyLegacyLv1SaveDoesNotBreakLv2(Database store) throws Exception {
    exec(
        store,
        "INSERT INTO p8_levelup_reward(character_id, reward_level, claimed_at) VALUES(102, 1, 1)");
    expectInvalidLevel(
        () -> LevelRewardActions.claimLevelRewardAtomic(store, 102, 1),
        "legacy lv1 save still rejects level=1");
    var lv2 = LevelRewardActions.claimLevelRewardAtomic(store, 102, 2);
    need(lv2.resultCode() == 0 && lv2.grant().newlyClaimed(), "legacy save can still claim lv2");
    need(lv2.claimedLevels().contains(2), "legacy save claimedLevels includes 2");
  }

  private static Packet nativeLevelRewardPacket(int level) {
    byte[] payload = new PacketWriter().u32(level).toByteArray();
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = 0;
    int checksum = computeChecksum(OP_LV_REWARD_C2S, body);
    body[body.length - 2] = (byte) ((checksum >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (checksum & 0xFF);
    return new Packet(OP_LV_REWARD_C2S, body);
  }

  private static int computeChecksum(int opcode, byte[] body) {
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int value =
        step(
            step(step(step(step(step(0, total), total >>> 8), stream), stream >>> 8), opcode),
            opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      value = step(value, body[i]);
    }
    return value;
  }

  private static int step(int value, int input) {
    return (value << 8 & 65535) ^ CHECKSUM[(value >>> 8) ^ (input & 255)];
  }

  private static int[] checksumTable() {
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

  @FunctionalInterface
  private interface ThrowingCall {
    void run() throws Exception;
  }

  private static void expectInvalidLevel(ThrowingCall call, String label) throws Exception {
    try {
      call.run();
      throw new AssertionError("Expected IllegalArgumentException: " + label);
    } catch (IllegalArgumentException expected) {
      need(
          "Invalid reward level".equals(expected.getMessage()),
          label + " unexpected message: " + expected.getMessage());
    }
  }

  private static void exec(Database store, String sql) throws Exception {
    try (var conn = store.open();
        var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database store, String sql) throws Exception {
    try (var conn = store.open();
        var st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      need(rs.next(), "query returned no rows: " + sql);
      return rs.getLong(1);
    }
  }

  private static void need(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
