/* 【模块职责】Wave 2 级端到端验证 LuckyNumbersSystem 全部 8 条路由经 P12WaveHandlers 收敛至 ContractAndLuckyService。
 * 【上游入口与下游输出】经 P12WaveRouter/P12WaveHandlers 派发 8 条 C2S，校验完整原生 S2C 字段、RewardInventory 真实发奖、满包回滚与 0x57F3 过期停用。
 * 【线程模型与不变量】隔离临时 SQLite 库运行；所有写操作原子扣费与入包，0x57F3 停用后零扣费零入包。
 * 【安全修改指南】以 java -ea org.jfzr.feature.P12LuckyWave2E2ERegression 运行。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class P12LuckyWave2E2ERegression {
  private static final int TAG_NUMBERS = 24972;
  private static final int TAG_HISTORIES = 732;
  private static final int TAG_LUCKY_NUMBERS_RANKS = 10855;
  private static final int TAG_SUCCESS_COUNTS = 51530;
  private static final int TAG_DRAW_RESULTS = 20979;
  private static final int TAG_LANTERN_DRAW_RANKS = 59689;
  private static final int TAG_LUCKY_LANTERN_RANKS = 19627;
  private static final int TAG_BOARD_DATA = 50771;
  private static final int TAG_REWARD_DATA = 53179;
  private static final int TAG_BOARD_INFO = 15191;
  private static final int TYPE_BOARD_INFO = 63617;
  private static final int TAG_UPDATE_TIME = 61304;

  private static int assertions;

  private P12LuckyWave2E2ERegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("P12LuckyWave2E2ERegression failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("lucky-e2e-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void seedFullStockSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, scope TEXT,"
        + " code TEXT UNIQUE, name_cn TEXT, evidence TEXT)");
    exec(db, "INSERT INTO inventory_tab_map VALUES(1, 'CHAR', 'CONSUME_TAB', '消耗品', 'test')");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL,"
        + " InventoryTab TEXT NOT NULL, MaxStackCount INTEGER NOT NULL DEFAULT 99,"
        + " MaxPossessionLimit INTEGER NOT NULL DEFAULT 0, Grade TEXT NOT NULL DEFAULT 'RARE',"
        + " EquipInfo_MaxDurability REAL NOT NULL DEFAULT 0)");
    exec(db, "INSERT INTO ItemInfo VALUES"
        + "(9001, 'Lucky_Draw_Coin', 'CONSUME_TAB', 99, 0, 'NORMAL', 0),"
        + "(9002, 'Lucky_Draw_Rare_Stone', 'CONSUME_TAB', 99, 0, 'RARE', 0),"
        + "(9003, 'Lucky_Draw_Jackpot_Box', 'CONSUME_TAB', 99, 0, 'EPIC', 0),"
        + "(9101, 'Lucky_Lantern_Token', 'CONSUME_TAB', 99, 0, 'NORMAL', 0),"
        + "(9102, 'Lucky_Lantern_Charm', 'CONSUME_TAB', 99, 0, 'RARE', 0),"
        + "(9103, 'Lucky_Lantern_Jackpot_Box', 'CONSUME_TAB', 99, 0, 'EPIC', 0),"
        + "(9201, 'Lucky_Affix_Reroll_Bonus', 'CONSUME_TAB', 99, 0, 'RARE', 0),"
        + "(9203, 'Lucky_Affix_Jackpot_Box', 'CONSUME_TAB', 99, 0, 'EPIC', 0)");
    exec(db, "CREATE TABLE character_inventory("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
        + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
        + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
        + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
        + " grade TEXT NOT NULL DEFAULT 'RARE', durability REAL NOT NULL DEFAULT 0,"
        + " stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,"
        + " tab INTEGER NOT NULL DEFAULT 1, option_choice TEXT)");
    exec(db, "CREATE TABLE p12_lucky_config(round_id INTEGER PRIMARY KEY,"
        + " min_number INTEGER, max_number INTEGER, draw_cost_gold INTEGER,"
        + " fix_cost_gold INTEGER, active INTEGER)");
    exec(db, "INSERT INTO account VALUES(1, 'Alice', 1000, 0), (2, 'Bob', 1000, 0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101, 1, 'Alice', 50000, 0, NULL, 'now'),"
        + "(102, 2, 'Bob', 50000, 0, NULL, 'now')");
    exec(db, "INSERT INTO p12_lucky_config VALUES(50, 1, 100, 100, 200, 1)");
  }

  private static List<Packet> dispatchAll(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    check(handled, "P12WaveRouter handled op=0x" + Integer.toHexString(opcode));
    return sink;
  }

  private static Packet dispatchReply(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = dispatchAll(db, actor, opcode, body);
    check(sink.size() == 1, "single S2C reply for op=0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    check(sink.get(0).opcode() == schema.s2cOpcode(), "S2C opcode matches schema for 0x" + Integer.toHexString(opcode));
    return sink.get(0);
  }

  private static List<Long> readU32Array(PacketReader reader, int expectedFieldTag) {
    check(reader.u16() == expectedFieldTag, "array tag " + expectedFieldTag);
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "array type tag");
    int count = (int) reader.u32();
    List<Long> values = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      values.add(reader.u32());
    }
    return values;
  }

  private static int readU32Map(PacketReader reader, int expectedFieldTag) {
    check(reader.u16() == expectedFieldTag, "map tag " + expectedFieldTag);
    check(reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "map type tag");
    int count = (int) reader.u32();
    for (int i = 0; i < count; i++) {
      long k = reader.u32();
      long v = reader.u32();
      check(k > 0L && v > 0L, "map entry non-zero");
    }
    return count;
  }

  private static int readRankArray(PacketReader reader, int expectedFieldTag, int expectedElemType) {
    check(reader.u16() == expectedFieldTag, "rank array tag " + expectedFieldTag);
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "rank array type tag");
    int count = (int) reader.u32();
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i), "rank item tag " + i);
      check(reader.u16() == expectedElemType, "rank item type " + i);
      long rank = reader.u32();
      long charId = reader.u64();
      int codeUnits = reader.u16();
      byte[] raw = reader.bytes(codeUnits * 2);
      String name = new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
      long drawCount = reader.u32();
      long bestNum = reader.u32();
      check(rank == i + 1L && charId > 0L && !name.isEmpty() && drawCount > 0L && bestNum > 0L,
          "valid rank row " + i);
    }
    return count;
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("p12-lucky-wave2-e2e-");
    Path dbPath = tempDir.resolve("lucky-e2e.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedFullStockSchema(db);
        P12WaveStateDao dao = new P12WaveStateDao(db);
        Session alice = makeSession(101, 1L, "Alice");
        Session bob = makeSession(102, 2L, "Bob");

        // 1. 0x1D57 ChangeMyLuckyNumber
        Packet changeReply = dispatchReply(
            db, alice, ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER, new PacketWriter().u32(42).toByteArray());
        PacketReader cr = new PacketReader(changeReply.body());
        check(cr.u32() == 0L, "0x1D57 Result=0");
        check(cr.u32() == 42L, "0x1D57 Number=42");
        readRankArray(cr, TAG_LUCKY_NUMBERS_RANKS, P12EconomyService.LUCKY_RANK_ENTRY_TYPE16);
        check(cr.remaining() == 0, "0x1D57 0 unread bytes");
        check(queryLong(db, "SELECT lucky_number FROM e2_lucky_state WHERE character_id=101") == 42L,
            "0x1D57 persisted lucky_number=42 in e2_lucky_state");

        // 2. 0x244C Draw: verify native fields, gold deduction, STOCK_GOLD_SYNC_KEY/STOCK_ITEMS_SYNC_KEY, and RewardInventory grant
        Map<String, Object> drawOverrides = P12WaveHandlers.applyBusinessLogic(
            dao, alice, P12BinaryWireCodec.route(ContractAndLuckyService.OP_LUCKY_DRAW),
            new Packet(ContractAndLuckyService.OP_LUCKY_DRAW, new byte[0]));
        AtomicBoolean goldDirty = new AtomicBoolean();
        List<FeatureDb.InventoryChange> acquired = new ArrayList<>();
        P12WaveHandlers.collectStockSync(drawOverrides, goldDirty, acquired);
        check(goldDirty.get(), "0x244C sets STOCK_GOLD_SYNC_KEY");
        check(!acquired.isEmpty(), "0x244C populates STOCK_ITEMS_SYNC_KEY from RewardInventory");

        Packet drawReply = dispatchReply(db, alice, ContractAndLuckyService.OP_LUCKY_DRAW, new byte[0]);
        PacketReader dr = new PacketReader(drawReply.body());
        check(dr.u32() == 0L, "0x244C Result=0");
        List<Long> drawnNums = readU32Array(dr, TAG_NUMBERS);
        List<Long> drawnHist = readU32Array(dr, TAG_HISTORIES);
        int drawRanks = readRankArray(dr, TAG_LUCKY_NUMBERS_RANKS, P12EconomyService.LUCKY_RANK_ENTRY_TYPE16);
        check(dr.remaining() == 0, "0x244C 0 unread bytes");
        check(drawnNums.size() == 1 && drawnHist.size() == 2 && drawRanks == 1,
            "0x244C returns non-empty Numbers, LuckyNumbersHistroys, LuckyNumbersRanks");
        check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 49800L,
            "two 0x244C draws deducted 200 gold");
        check(queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=101") >= 2L,
            "0x244C granted real items into character_inventory");
        check(queryLong(db, "SELECT COUNT(*) FROM e2_lucky_reward_ledger"
            + " WHERE character_id=101 AND opcode=9292 AND grant_mode='REWARD_INVENTORY'") == 2L,
            "0x244C recorded REWARD_INVENTORY grant ledger");

        // 3. 0x42CB DrawLuckyLantern: verify native fields + RewardInventory grant
        Packet lanternReply = dispatchReply(db, alice, ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN, new byte[0]);
        PacketReader lr = new PacketReader(lanternReply.body());
        check(lr.u32() == 0L, "0x42CB Result=0");
        check(lr.u32() == 3L, "0x42CB LuckyCount=3");
        List<Long> successCounts = readU32Array(lr, TAG_SUCCESS_COUNTS);
        List<Long> drawResults = readU32Array(lr, TAG_DRAW_RESULTS);
        int lanternRanks = readRankArray(lr, TAG_LANTERN_DRAW_RANKS, P12EconomyService.LUCKY_LANTERN_RANK_ENTRY_TYPE16);
        check(lr.remaining() == 0, "0x42CB 0 unread bytes");
        check(successCounts.size() == 1 && successCounts.get(0) == 1L
            && drawResults.size() == 1 && lanternRanks == 1,
            "0x42CB returns non-empty SuccessCounts, DrawResults, Ranks");
        check(queryLong(db, "SELECT COUNT(*) FROM e2_lucky_reward_ledger"
            + " WHERE character_id=101 AND opcode=17099 AND grant_mode='REWARD_INVENTORY'") == 1L,
            "0x42CB granted real lantern reward via RewardInventory");

        // 4. 0xC15E FixAffixBoard: verify all 9 native fields + duplicate reject
        Packet fixReply = dispatchReply(
            db, alice, ContractAndLuckyService.OP_LUCKY_FIX_AFFIX, new PacketWriter().u32(7).toByteArray());
        PacketReader fr = new PacketReader(fixReply.body());
        check(fr.u32() == 0L, "0xC15E Result=0");
        check(fr.u16() == TAG_BOARD_INFO && fr.u16() == TYPE_BOARD_INFO, "0xC15E BoardInfo struct_hdr");
        check(fr.u8() == 1, "0xC15E IsFixed=true");
        fr.u8(); // IsReceiveBothJackpot
        fr.u8(); // IsReceiveStageJackpot
        fr.u8(); // IsReceiveLevelJackpot
        check(fr.u32() == 0L, "0xC15E RerollCount=0");
        check(fr.u32() == 0L, "0xC15E RewardRerollCount=0");
        check(fr.u16() == TAG_UPDATE_TIME && fr.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG,
            "0xC15E UpdateTime date_time header");
        check(fr.u64() > 0L, "0xC15E UpdateTime > 0");
        check(fr.remaining() == 0, "0xC15E 0 unread bytes");

        // 5. 0xCD42 RerollAffixBoard: verify all 12 native fields + RewardInventory grant
        Packet rerollReply = dispatchReply(db, alice, ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX, new byte[0]);
        PacketReader rr = new PacketReader(rerollReply.body());
        check(rr.u32() == 0L, "0xCD42 Result=0");
        check(rr.u32() == 1L, "0xCD42 Type=1");
        check(readU32Map(rr, TAG_BOARD_DATA) == 2, "0xCD42 BoardData non-empty");
        check(rr.u16() == TAG_BOARD_INFO && rr.u16() == TYPE_BOARD_INFO, "0xCD42 BoardInfo struct_hdr");
        check(rr.u8() == 0, "0xCD42 IsFixed=false");
        rr.u8(); // IsReceiveBothJackpot
        rr.u8(); // IsReceiveStageJackpot
        rr.u8(); // IsReceiveLevelJackpot
        check(rr.u32() == 1L, "0xCD42 RerollCount=1");
        check(rr.u32() == 1L, "0xCD42 RewardRerollCount=1");
        check(rr.u16() == TAG_UPDATE_TIME && rr.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG,
            "0xCD42 UpdateTime header");
        check(rr.u64() > 0L, "0xCD42 UpdateTime > 0");
        check(readU32Map(rr, TAG_REWARD_DATA) == 1, "0xCD42 RewardData non-empty");
        check(rr.remaining() == 0, "0xCD42 0 unread bytes");
        check(queryLong(db, "SELECT COUNT(*) FROM e2_lucky_reward_ledger"
            + " WHERE character_id=101 AND opcode=52546 AND grant_mode='REWARD_INVENTORY'") == 1L,
            "0xCD42 granted real reroll reward via RewardInventory");

        // 6. 0x59DC & 0xCA27 Rank queries
        dispatchReply(db, bob, ContractAndLuckyService.OP_LUCKY_DRAW, new byte[0]);
        dispatchReply(db, bob, ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN, new byte[0]);

        Packet numRankPkt = dispatchReply(db, alice, ContractAndLuckyService.OP_LUCKY_RANK_INFO, new byte[0]);
        PacketReader nrr = new PacketReader(numRankPkt.body());
        check(nrr.u8() == 1, "0x59DC SyncUI=true");
        check(readRankArray(nrr, TAG_LUCKY_NUMBERS_RANKS, P12EconomyService.LUCKY_RANK_ENTRY_TYPE16) == 2,
            "0x59DC returns 2 players");
        check(nrr.remaining() == 0, "0x59DC 0 unread bytes");

        Packet lanRankPkt = dispatchReply(db, alice, ContractAndLuckyService.OP_LUCKY_LANTERN_RANK, new byte[0]);
        PacketReader lrr = new PacketReader(lanRankPkt.body());
        check(lrr.u8() == 1, "0xCA27 SyncUI=true");
        check(readRankArray(lrr, TAG_LUCKY_LANTERN_RANKS, P12EconomyService.LUCKY_LANTERN_RANK_ENTRY_TYPE16) == 2,
            "0xCA27 returns 2 players");
        check(lrr.remaining() == 0, "0xCA27 0 unread bytes");

        // 7. Inventory full atomic rollback check on Bob (fill all 120 slots in tab 1)
        long bobGoldBeforeFull = queryLong(db, "SELECT gold FROM game_character WHERE id=102");
        exec(db, "DELETE FROM character_inventory WHERE character_id=102");
        for (int slot = 0; slot < 120; slot++) {
          exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab)"
              + " VALUES(102," + (slot + 1) + "," + slot + "," + (50000 + slot) + ",'Dummy_Filler',1,1,0,1)");
        }
        Packet fullReject = dispatchReply(db, bob, ContractAndLuckyService.OP_LUCKY_DRAW, new byte[0]);
        Map<String, Object> fullDecoded = P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(ContractAndLuckyService.OP_LUCKY_DRAW), fullReject.body());
        check(((Number) fullDecoded.get("Result")).intValue() == 1, "full inventory rejects 0x244C with Result=1");
        check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == bobGoldBeforeFull,
            "full inventory rollback leaves Bob gold untouched");

        // 8. 0x57F3 LuckyNumbersEventExpired: stateful_ack (0 replies), marks expired, blocks subsequent ops
        long aliceGoldBeforeExpire = queryLong(db, "SELECT gold FROM game_character WHERE id=101");
        List<Packet> expReplies = dispatchAll(
            db, alice, ContractAndLuckyService.OP_LUCKY_EVENT_EXPIRED, new byte[0]);
        check(expReplies.isEmpty(), "0x57F3 stateful_ack emits 0 S2C replies");
        check(queryLong(db, "SELECT event_active FROM e2_lucky_state WHERE character_id=101") == 0L,
            "0x57F3 sets e2_lucky_state.event_active=0");
        check(queryLong(db, "SELECT expired_round_id FROM e2_lucky_affix_state WHERE character_id=101") == 50L,
            "0x57F3 records expired_round_id=50");

        Packet blockedDraw = dispatchReply(db, alice, ContractAndLuckyService.OP_LUCKY_DRAW, new byte[0]);
        Map<String, Object> blockedDrawDec = P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(ContractAndLuckyService.OP_LUCKY_DRAW), blockedDraw.body());
        check(((Number) blockedDrawDec.get("Result")).intValue() == 1, "expired 0x244C rejected with Result=1");
        check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == aliceGoldBeforeExpire,
            "expired 0x244C deducts 0 gold");

        Packet expiredRank = dispatchReply(db, alice, ContractAndLuckyService.OP_LUCKY_RANK_INFO, new byte[0]);
        Map<String, Object> expiredRankDec = P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(ContractAndLuckyService.OP_LUCKY_RANK_INFO), expiredRank.body());
        check(Boolean.FALSE.equals(expiredRankDec.get("SyncUI")), "expired 0x59DC returns SyncUI=false");

        System.out.println("{\"p12LuckyWave2E2EAssertions\":" + assertions + ",\"status\":\"PASS\"}");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      try (var walk = Files.walk(tempDir)) {
        walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}
