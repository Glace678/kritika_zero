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
  private static final int LUCKY_HISTORY_TYPE16 =
      org.jfzr.protocol.OpcodeHash.hash16("Apple::LuckyNumbersHistoryInfo");
  private static final int LUCKY_LANTERN_RESULT_TYPE16 =
      org.jfzr.protocol.OpcodeHash.hash16("Apple::LuckyLanternDrawResult");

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

  private static int readHistoryArray(PacketReader reader, int expectedFieldTag, int expectedElemType) {
    check(reader.u16() == expectedFieldTag, "history array tag " + expectedFieldTag);
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "history array type tag");
    int count = (int) reader.u32();
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i), "history item tag " + i);
      check(reader.u16() == expectedElemType, "history item type " + i);
      long historyId = reader.u64();
      long drawnNum = reader.u32();
      long tier = reader.u32();
      long createdAt = reader.u64();
      check(historyId > 0L && drawnNum > 0L && tier > 0L && createdAt > 0L, "valid history row " + i);
    }
    return count;
  }

  private static int[][] readAffixBoardMap(PacketReader reader, int expectedFieldTag) {
    check(reader.u16() == expectedFieldTag, "board map tag " + expectedFieldTag);
    check(reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "board map type tag");
    int count = (int) reader.u32();
    int[][] out = new int[count][3];
    for (int i = 0; i < count; i++) {
      out[i][0] = (int) reader.u32(); // slot index
      out[i][1] = (int) reader.u32(); // affix id
      out[i][2] = reader.u8();        // locked flag
      check(out[i][1] > 0 && (out[i][2] == 0 || out[i][2] == 1), "valid board slot " + i);
    }
    return out;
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
        int drawnHistCount = readHistoryArray(dr, TAG_HISTORIES, LUCKY_HISTORY_TYPE16);
        int drawRanks = readRankArray(dr, TAG_LUCKY_NUMBERS_RANKS, P12EconomyService.LUCKY_RANK_ENTRY_TYPE16);
        check(dr.remaining() == 0, "0x244C 0 unread bytes");
        check(drawnNums.size() == 1 && drawnHistCount == 2 && drawRanks == 1,
            "0x244C returns non-empty Numbers, LuckyNumbersHistroys, LuckyNumbersRanks");
        check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 49800L,
            "two 0x244C draws deducted 200 gold");
        check(queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=101") >= 2L,
            "0x244C granted real items into character_inventory");
        check(queryLong(db, "SELECT COUNT(*) FROM e2_lucky_reward_ledger"
            + " WHERE character_id=101 AND opcode=9292 AND grant_mode='REWARD_INVENTORY'") == 2L,
            "0x244C recorded REWARD_INVENTORY grant ledger");

        // 3. 0x42CB DrawLuckyLantern: verify native fields (LuckyCount isolated to lantern_draws, 4-tier SuccessCounts)
        Packet lanternReply = dispatchReply(db, alice, ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN, new byte[0]);
        PacketReader lr = new PacketReader(lanternReply.body());
        check(lr.u32() == 0L, "0x42CB Result=0");
        check(lr.u32() == 1L, "0x42CB LuckyCount=1 (isolated lantern_draws)");
        List<Long> successCounts = readU32Array(lr, TAG_SUCCESS_COUNTS);
        int drawResultsCount = readHistoryArray(lr, TAG_DRAW_RESULTS, LUCKY_LANTERN_RESULT_TYPE16);
        int lanternRanks = readRankArray(lr, TAG_LANTERN_DRAW_RANKS, P12EconomyService.LUCKY_LANTERN_RANK_ENTRY_TYPE16);
        check(lr.remaining() == 0, "0x42CB 0 unread bytes");
        long successSum = successCounts.stream().mapToLong(Long::longValue).sum();
        check(successCounts.size() == 4 && successSum == 1L
            && drawResultsCount == 1 && lanternRanks == 1,
            "0x42CB returns 4-tier SuccessCounts, typed DrawResults, Ranks");
        check(queryLong(db, "SELECT COUNT(*) FROM e2_lucky_reward_ledger"
            + " WHERE character_id=101 AND opcode=17099 AND grant_mode='REWARD_INVENTORY'") == 1L,
            "0x42CB granted real lantern reward via RewardInventory");

        // 4. 0xC15E FixAffixBoard: lock slots 0,2 (mask=0b0101=5) + verify microsecond UpdateTime
        Packet fixReply = dispatchReply(
            db, alice, ContractAndLuckyService.OP_LUCKY_FIX_AFFIX, new PacketWriter().u32(0b0101).toByteArray());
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
        check(fr.u64() >= 1_000_000_000_000_000L, "0xC15E UpdateTime in microseconds");
        check(fr.remaining() == 0, "0xC15E 0 unread bytes");

        // 5. 0xCD42 RerollAffixBoard x5: locked slots 0,2 preserved 100%, IsFixed stays true, unlocked slots refresh
        int lockedSlot0 = -1;
        int lockedSlot2 = -1;
        int prevUnlocked1 = -1;
        int prevUnlocked3 = -1;
        for (int iter = 1; iter <= 5; iter++) {
          Packet rerollReply = dispatchReply(db, alice, ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX, new byte[0]);
          PacketReader rr = new PacketReader(rerollReply.body());
          check(rr.u32() == 0L, "0xCD42 iter " + iter + " Result=0");
          check(rr.u32() == 1L, "0xCD42 iter " + iter + " Type=1");
          int[][] board = readAffixBoardMap(rr, TAG_BOARD_DATA);
          check(board.length == 4, "0xCD42 BoardData has 4 slots");
          check(board[0][2] == 1 && board[1][2] == 0 && board[2][2] == 1 && board[3][2] == 0,
              "0xCD42 BoardData locked flags match mask 0b0101");
          for (int s = 0; s < 4; s++) {
            check(board[s][1] >= 1001 && board[s][1] <= 1090,
                "0xCD42 iter " + iter + " slot " + s + " in [1001,1090]");
          }
          if (iter == 1) {
            lockedSlot0 = board[0][1];
            lockedSlot2 = board[2][1];
          } else {
            check(board[0][1] == lockedSlot0 && board[2][1] == lockedSlot2,
                "0xCD42 iter " + iter + " preserves locked slots 0 & 2 verbatim");
            check(board[1][1] != prevUnlocked1 && board[3][1] != prevUnlocked3,
                "0xCD42 iter " + iter + " refreshes unlocked slots 1 & 3");
          }
          prevUnlocked1 = board[1][1];
          prevUnlocked3 = board[3][1];
          check(rr.u16() == TAG_BOARD_INFO && rr.u16() == TYPE_BOARD_INFO, "0xCD42 BoardInfo struct_hdr");
          check(rr.u8() == 1, "0xCD42 iter " + iter + " preserves IsFixed=true");
          rr.u8(); // IsReceiveBothJackpot
          rr.u8(); // IsReceiveStageJackpot
          rr.u8(); // IsReceiveLevelJackpot
          check(rr.u32() == (long) iter, "0xCD42 RerollCount=" + iter);
          check(rr.u32() == (long) iter, "0xCD42 RewardRerollCount=" + iter);
          check(rr.u16() == TAG_UPDATE_TIME && rr.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG,
              "0xCD42 UpdateTime header");
          check(rr.u64() >= 1_000_000_000_000_000L, "0xCD42 UpdateTime in microseconds");
          check(readU32Map(rr, TAG_REWARD_DATA) == 1, "0xCD42 RewardData non-empty");
          check(rr.remaining() == 0, "0xCD42 0 unread bytes");
        }
        check(queryLong(db, "SELECT COUNT(*) FROM e2_lucky_reward_ledger"
            + " WHERE character_id=101 AND opcode=52546 AND grant_mode='REWARD_INVENTORY'") == 5L,
            "0xCD42 granted 5 real reroll rewards via RewardInventory");

        // Lock all 4 slots (0b1111=15) -> 0xCD42 must reject with 0 gold deducted
        dispatchReply(db, alice, ContractAndLuckyService.OP_LUCKY_FIX_AFFIX, new PacketWriter().u32(15).toByteArray());
        long aliceGoldBeforeAllLocked = queryLong(db, "SELECT gold FROM game_character WHERE id=101");
        Packet allLockedReply = dispatchReply(db, alice, ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX, new byte[0]);
        check(new PacketReader(allLockedReply.body()).u32() == 1L, "all-4-locked 0xCD42 rejected with Result=1");
        check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == aliceGoldBeforeAllLocked,
            "all-4-locked 0xCD42 deducts 0 gold");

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

        // 7. Inventory full atomic rollback check on Bob (no mail tables -> rollback with 0 gold deducted)
        long bobGoldBeforeFull = queryLong(db, "SELECT gold FROM game_character WHERE id=102");
        exec(db, "DELETE FROM character_inventory WHERE character_id=102");
        for (int slot = 0; slot < 120; slot++) {
          exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab)"
              + " VALUES(102," + (slot + 1) + "," + slot + "," + (50000 + slot) + ",'Dummy_Filler',1,1,0,1)");
        }
        Packet fullReject = dispatchReply(db, bob, ContractAndLuckyService.OP_LUCKY_DRAW, new byte[0]);
        Map<String, Object> fullDecoded = P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(ContractAndLuckyService.OP_LUCKY_DRAW), fullReject.body());
        check(((Number) fullDecoded.get("Result")).intValue() == 1, "full inventory without mail rejects 0x244C with Result=1");
        check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == bobGoldBeforeFull,
            "full inventory rollback leaves Bob gold untouched");

        // 7b. Inventory full WITH mail tables -> atomic MAIL_FALLBACK delivery
        exec(db, "CREATE TABLE track2_mail(id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL,"
            + " milestone INTEGER NOT NULL DEFAULT 0, title TEXT NOT NULL, message TEXT NOT NULL,"
            + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL DEFAULT 0, item TEXT NOT NULL DEFAULT '',"
            + " quantity INTEGER NOT NULL DEFAULT 0, is_read INTEGER NOT NULL DEFAULT 0,"
            + " claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0)");
        exec(db, "CREATE TABLE p4_mail_delivery(owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
            + " mail_id INTEGER NOT NULL, PRIMARY KEY(owner, source_key))");
        Packet mailFallbackReply = dispatchReply(db, bob, ContractAndLuckyService.OP_LUCKY_DRAW, new byte[0]);
        check(new PacketReader(mailFallbackReply.body()).u32() == 0L,
            "full inventory with mail tables succeeds via MAIL_FALLBACK");
        check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == bobGoldBeforeFull - 100L,
            "MAIL_FALLBACK deducts 100 gold");
        check(queryLong(db, "SELECT COUNT(*) FROM track2_mail WHERE owner=102 AND quantity>0") == 1L,
            "MAIL_FALLBACK inserted reward row into track2_mail");
        check(queryLong(db, "SELECT COUNT(*) FROM e2_lucky_reward_ledger"
            + " WHERE character_id=102 AND grant_mode='MAIL_FALLBACK'") == 1L,
            "MAIL_FALLBACK recorded in e2_lucky_reward_ledger");

        // 8. 0x57F3 LuckyNumbersEventExpired & Cross-Round Reset (round 50 -> round 51)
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

        // Switch to round 51 -> SyncUI recovers to true, draw succeeds and resets event_active=1
        exec(db, "UPDATE p12_lucky_config SET active=0 WHERE round_id=50");
        exec(db, "INSERT INTO p12_lucky_config(round_id,min_number,max_number,draw_cost_gold,fix_cost_gold,daily_limit,active)"
            + " VALUES(51, 1, 100, 100, 200, 100, 1)");
        Packet recoveredRank = dispatchReply(db, alice, ContractAndLuckyService.OP_LUCKY_RANK_INFO, new byte[0]);
        check(new PacketReader(recoveredRank.body()).u8() == 1, "round 51 recovers 0x59DC SyncUI=true");
        Packet recoveredDraw = dispatchReply(db, alice, ContractAndLuckyService.OP_LUCKY_DRAW, new byte[0]);
        check(new PacketReader(recoveredDraw.body()).u32() == 0L, "round 51 0x244C draw succeeds");
        check(queryLong(db, "SELECT event_active FROM e2_lucky_state WHERE character_id=101") == 1L,
            "round 51 write resets e2_lucky_state.event_active=1");

        // 9. Targeted acceptance cases: empty DB auto-schema + fail-closed, 0-byte 0xC15E no-free-lock, 06:00 CST reset, single-engine parity
        verifyEmptyDbSchemaAndFailClosed(tempDir);
        verifyZeroByteFixNotFreeAndDailyReset(tempDir);
        verifySingleEngineParity(db, alice);
        verifyAffixRerollRngAntiEnumeration(tempDir);
        verifyRewardUnavailableFailClosedRollback(tempDir);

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

  private static void verifyEmptyDbSchemaAndFailClosed(Path tempDir) throws Exception {
    Path emptyDbPath = tempDir.resolve("empty-auto-schema.db");
    try (Database emptyDb = new Database(emptyDbPath.toString())) {
      ContractAndLuckyService.ensureSchema(emptyDb);
      check(queryLong(emptyDb, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p12_lucky_config'") == 1L,
          "ensureSchema creates p12_lucky_config on empty DB");
      check(queryLong(emptyDb, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p12_lucky_reward_pool'") == 1L,
          "ensureSchema creates p12_lucky_reward_pool on empty DB");
      long now = 1_780_000_000L;
      int[] writeOps = {
        ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER,
        ContractAndLuckyService.OP_LUCKY_DRAW,
        ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN,
        ContractAndLuckyService.OP_LUCKY_FIX_AFFIX,
        ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX
      };
      for (int op : writeOps) {
        var res = ContractAndLuckyService.handleLuckyOp(emptyDb, 201L, op, 5, now);
        check(!res.accepted() && "unconfigured".equals(res.reason()),
            "empty DB fails closed for op=0x" + Integer.toHexString(op));
      }
      var rankNum = ContractAndLuckyService.handleLuckyOp(emptyDb, 201L, ContractAndLuckyService.OP_LUCKY_RANK_INFO, 0, now);
      var rankLan = ContractAndLuckyService.handleLuckyOp(emptyDb, 201L, ContractAndLuckyService.OP_LUCKY_LANTERN_RANK, 0, now);
      check(Boolean.FALSE.equals(rankNum.fields().get("SyncUI"))
          && Boolean.FALSE.equals(rankLan.fields().get("SyncUI")),
          "empty DB rank queries return SyncUI=false");
      exec(emptyDb, "INSERT INTO p12_lucky_config(round_id,min_number,max_number,draw_cost_gold,fix_cost_gold,daily_limit,active)"
          + " VALUES(1, 1, 99, 100, 200, 5, 1)");
      var allowed = ContractAndLuckyService.handleLuckyOp(
          emptyDb, 201L, ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER, 18, now);
      check(allowed.accepted(), "inserting active p12_lucky_config row enables lucky ops");
    }
  }

  private static void verifyZeroByteFixNotFreeAndDailyReset(Path tempDir) throws Exception {
    Path resetDbPath = tempDir.resolve("daily-reset.db");
    try (Database rdb = new Database(resetDbPath.toString())) {
      ContractAndLuckyService.ensureSchema(rdb);
      exec(rdb, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
          + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
          + " delete_at TEXT, updated_at TEXT)");
      exec(rdb, "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, scope TEXT,"
          + " code TEXT UNIQUE, name_cn TEXT, evidence TEXT)");
      exec(rdb, "INSERT INTO inventory_tab_map VALUES(1, 'CHAR', 'CONSUME_TAB', '消耗品', 'test')");
      exec(rdb, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL,"
          + " InventoryTab TEXT NOT NULL, MaxStackCount INTEGER NOT NULL DEFAULT 99,"
          + " MaxPossessionLimit INTEGER NOT NULL DEFAULT 0, Grade TEXT NOT NULL DEFAULT 'RARE',"
          + " EquipInfo_MaxDurability REAL NOT NULL DEFAULT 0)");
      exec(rdb, "INSERT INTO ItemInfo VALUES"
          + "(9001, 'Lucky_Draw_Coin', 'CONSUME_TAB', 99, 0, 'NORMAL', 0),"
          + "(9002, 'Lucky_Draw_Rare_Stone', 'CONSUME_TAB', 99, 0, 'RARE', 0),"
          + "(9003, 'Lucky_Draw_Jackpot_Box', 'CONSUME_TAB', 99, 0, 'EPIC', 0)");
      exec(rdb, "CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
          + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
          + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
          + " grade TEXT NOT NULL DEFAULT 'RARE', durability REAL NOT NULL DEFAULT 0,"
          + " stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,"
          + " tab INTEGER NOT NULL DEFAULT 1, option_choice TEXT)");
      exec(rdb, "INSERT INTO game_character VALUES(301, 1, 'PoorHero', 0, 0, NULL, 'now'),"
          + "(302, 2, 'DailyHero', 10000, 0, NULL, 'now')");
      exec(rdb, "INSERT INTO p12_lucky_config(round_id,min_number,max_number,draw_cost_gold,fix_cost_gold,daily_limit,active)"
          + " VALUES(10, 1, 99, 100, 0, 2, 1)");

      // 0-byte 0xC15E with 0 gold and 0 tokens MUST be rejected (no free lock)
      long tBefore6 = java.time.ZonedDateTime.of(
          2026, 6, 15, 5, 59, 0, 0, java.time.ZoneId.of("Asia/Shanghai")).toEpochSecond();
      long tAt6 = java.time.ZonedDateTime.of(
          2026, 6, 15, 6, 0, 0, 0, java.time.ZoneId.of("Asia/Shanghai")).toEpochSecond();
      var freeFixAttempt = ContractAndLuckyService.handlePacket(
          rdb, 301L, new Packet(ContractAndLuckyService.OP_LUCKY_FIX_AFFIX, new byte[0]), tBefore6);
      check(!freeFixAttempt.accepted(), "0-byte 0xC15E rejected when player has 0 gold and 0 tokens");

      // 06:00 CST daily limit = 2: 2 draws succeed at 05:59 CST, 3rd rejected with 0 gold deducted
      check(ContractAndLuckyService.handleLuckyOp(rdb, 302L, ContractAndLuckyService.OP_LUCKY_DRAW, 0, tBefore6).accepted(),
          "05:59 CST draw #1 succeeds");
      check(ContractAndLuckyService.handleLuckyOp(rdb, 302L, ContractAndLuckyService.OP_LUCKY_DRAW, 0, tBefore6 + 10).accepted(),
          "05:59 CST draw #2 succeeds");
      long goldAtLimit = queryLong(rdb, "SELECT gold FROM game_character WHERE id=302");
      var overLimit = ContractAndLuckyService.handleLuckyOp(rdb, 302L, ContractAndLuckyService.OP_LUCKY_DRAW, 0, tBefore6 + 20);
      check(!overLimit.accepted() && "draw_limit_reached".equals(overLimit.reason()),
          "05:59 CST draw #3 rejected by daily_limit=2");
      check(queryLong(rdb, "SELECT gold FROM game_character WHERE id=302") == goldAtLimit,
          "daily_limit rejection deducts 0 gold");

      // Advance clock to 06:00 CST -> quota resets automatically
      var nextDayDraw = ContractAndLuckyService.handleLuckyOp(rdb, 302L, ContractAndLuckyService.OP_LUCKY_DRAW, 0, tAt6);
      check(nextDayDraw.accepted(), "06:00 CST resets daily quota and allows draw");
      check(queryLong(rdb, "SELECT gold FROM game_character WHERE id=302") == goldAtLimit - 100L,
          "06:00 CST draw deducts 100 gold");
    }
  }

  private static void verifySingleEngineParity(Database db, Session alice) throws Exception {
    long now = System.currentTimeMillis() / 1000L;
    // Lock mask=0b0011 via handleLuckyOp -> P12WaveRouter 0xCD42 sees the exact same lock mask
    var lockRes = ContractAndLuckyService.handleLuckyOp(
        db, 101L, ContractAndLuckyService.OP_LUCKY_FIX_AFFIX, 0b0011, now);
    check(lockRes.accepted() && Integer.valueOf(3).equals(lockRes.fields().get("AffixLockMask")),
        "handleLuckyOp locks mask=3 in round 51");
    Packet routerReroll = dispatchReply(db, alice, ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX, new byte[0]);
    PacketReader rr = new PacketReader(routerReroll.body());
    check(rr.u32() == 0L, "P12WaveRouter 0xCD42 succeeds on handleLuckyOp lock state");
    rr.u32(); // Type
    int[][] board = readAffixBoardMap(rr, TAG_BOARD_DATA);
    check(board.length == 4 && board[0][2] == 1 && board[1][2] == 1 && board[2][2] == 0 && board[3][2] == 0,
        "P12WaveRouter 0xCD42 shares exact affix_lock_mask=0b0011 with handleLuckyOp");
  }

  private static void verifyAffixRerollRngAntiEnumeration(Path tempDir) throws Exception {
    Path rngDbPath = tempDir.resolve("affix-rng-anti-enum.db");
    try (Database rdb = new Database(rngDbPath.toString())) {
      seedFullStockSchema(rdb);
      exec(rdb, "INSERT INTO game_character VALUES(7001, 1, 'ProbeHero', 500000, 0, NULL, 'now')");
      long now = 1_780_010_000L;
      int[] probeRerollTypes = {644, 620, 570, 546, 496};
      int bothJackpotHits = 0;
      List<Integer> prevSlots = null;
      for (int i = 0; i < probeRerollTypes.length; i++) {
        int rType = probeRerollTypes[i];
        var res = ContractAndLuckyService.handlePacket(
            rdb, 7001L,
            new Packet(ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX, new PacketWriter().u32(rType).toByteArray()),
            now + i);
        check(res.accepted(), "probe 0xCD42 iter " + i + " accepted");
        check(Long.valueOf(rType).equals(res.fields().get("Type")),
            "probe 0xCD42 iter " + i + " echoes Type=" + rType);
        @SuppressWarnings("unchecked")
        List<Integer> curSlots = (List<Integer>) res.fields().get("AffixSlots");
        check(curSlots != null && curSlots.size() == 4, "probe 0xCD42 returns 4 slots");
        for (int s = 0; s < 4; s++) {
          int val = curSlots.get(s);
          check(val >= 1001 && val <= 1090, "probe 0xCD42 slot " + s + " in [1001,1090]");
          if (prevSlots != null) {
            check(val != prevSlots.get(s), "probe 0xCD42 unlocked slot " + s + " changes each reroll");
          }
        }
        prevSlots = curSlots;
        if ("Lucky_Affix_Jackpot_Box".equals(res.fields().get("RewardItemId"))) {
          bothJackpotHits++;
        }
      }
      check(bothJackpotHits < probeRerollTypes.length,
          "probe rerollTypes no longer force 5/5 deterministic double jackpot");

      // Control batch: 10 fresh characters with identical lockMask=0b0101 and identical rerollType=644
      int stageHits = 0;
      int identicalBoardPairs = 0;
      List<Integer> firstTrialSlots = null;
      for (int c = 0; c < 10; c++) {
        int cid = 7100 + c;
        exec(rdb, "INSERT INTO game_character VALUES(" + cid + ", 1, 'Ctrl" + c + "', 50000, 0, NULL, 'now')");
        var fix = ContractAndLuckyService.handlePacket(
            rdb, cid,
            new Packet(ContractAndLuckyService.OP_LUCKY_FIX_AFFIX, new PacketWriter().u32(0b0101).toByteArray()),
            now + 100 + c);
        check(fix.accepted(), "control char " + cid + " lock 0b0101 accepted");
        @SuppressWarnings("unchecked")
        List<Integer> lockedBefore = (List<Integer>) fix.fields().get("AffixSlots");
        var reroll = ContractAndLuckyService.handlePacket(
            rdb, cid,
            new Packet(ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX, new PacketWriter().u32(644).toByteArray()),
            now + 200 + c);
        check(reroll.accepted(), "control char " + cid + " reroll accepted");
        @SuppressWarnings("unchecked")
        List<Integer> after = (List<Integer>) reroll.fields().get("AffixSlots");
        check(after.get(0).equals(lockedBefore.get(0)) && after.get(2).equals(lockedBefore.get(2)),
            "control char " + cid + " preserves locked slots 0 & 2");
        check(!after.get(1).equals(lockedBefore.get(1)) && !after.get(3).equals(lockedBefore.get(3)),
            "control char " + cid + " changes unlocked slots 1 & 3");
        if (Boolean.TRUE.equals(reroll.fields().get("IsReceiveStageJackpot"))) {
          stageHits++;
        }
        if (firstTrialSlots == null) {
          firstTrialSlots = after;
        } else if (after.equals(firstTrialSlots)) {
          identicalBoardPairs++;
        }
      }
      check(stageHits < 10, "multi-trial first 0xCD42 does not unconditionally force IsReceiveStageJackpot=true");
      check(identicalBoardPairs < 9, "identical rerollType produces non-deterministic SecureRandom boards");
    }
  }

  private static void verifyRewardUnavailableFailClosedRollback(Path tempDir) throws Exception {
    // Case 1: ItemInfo missing target reward items + economy_ledger_tx present
    Path missingItemDbPath = tempDir.resolve("fail-closed-missing-item.db");
    try (Database fdb = new Database(missingItemDbPath.toString())) {
      seedFullStockSchema(fdb);
      ContractAndLuckyService.ensureSchema(fdb);
      exec(fdb, "DELETE FROM ItemInfo WHERE Id IN ('Lucky_Draw_Coin','Lucky_Draw_Rare_Stone','Lucky_Draw_Jackpot_Box',"
          + "'Lucky_Lantern_Token','Lucky_Lantern_Charm','Lucky_Lantern_Jackpot_Box',"
          + "'Lucky_Affix_Reroll_Bonus','Lucky_Affix_Jackpot_Box')");
      exec(fdb, "INSERT INTO game_character VALUES(8001, 1, 'RollbackHero', 50000, 0, NULL, 'now')");
      assertAllLuckyOpsFailClosedAndRollback(fdb, 8001, 50000L, "missing ItemInfo");

      // Case 2: p12_lucky_reward_pool points to an item mapped to PENDING tab
      exec(fdb, "INSERT INTO inventory_tab_map VALUES(99, 'CHAR', 'PENDING', '待定', 'test')");
      exec(fdb, "INSERT INTO ItemInfo VALUES(9999, 'Pending_Reward_Item', 'PENDING', 99, 0, 'RARE', 0)");
      exec(fdb, "INSERT INTO p12_lucky_reward_pool(round_id, opcode, item_id, quantity, tier_code, active)"
          + " VALUES(50, 0, 'Pending_Reward_Item', 1, 1, 1)");
      assertAllLuckyOpsFailClosedAndRollback(fdb, 8001, 50000L, "PENDING InventoryTab");

      // Case 2b: token-cost mode (e2_lucky_config) with missing reward item rolls back token deduction
      exec(fdb, "INSERT INTO ItemInfo VALUES(9998, 'Lucky_Test_Token', 'CONSUME_TAB', 99, 0, 'NORMAL', 0)");
      exec(fdb, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab)"
          + " VALUES(8001, 1, 0, 88001, 'Lucky_Test_Token', 9998, 5, 0, 1)");
      exec(fdb, "INSERT INTO e2_lucky_config(config_key, token_item_id, token_cost, reward_item_id, reward_qty, reward_gold) VALUES"
          + "('DRAW', 'Lucky_Test_Token', 1, 'Missing_Token_Reward', 1, 0),"
          + "('LANTERN', 'Lucky_Test_Token', 1, 'Missing_Token_Reward', 1, 0),"
          + "('REROLL_AFFIX', 'Lucky_Test_Token', 1, 'Missing_Token_Reward', 1, 0)");
      assertAllLuckyOpsFailClosedAndRollback(fdb, 8001, 50000L, "token-mode missing ItemInfo");
      check(queryLong(fdb, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory"
          + " WHERE character_id=8001 AND item_id='Lucky_Test_Token'") == 5L,
          "token-mode fail-closed rollback leaves token count untouched");
    }

    // Case 3: Minimal DB without character_inventory table
    Path noInvDbPath = tempDir.resolve("fail-closed-no-inv.db");
    try (Database ndb = new Database(noInvDbPath.toString())) {
      ContractAndLuckyService.ensureSchema(ndb);
      exec(ndb, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
          + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
          + " delete_at TEXT, updated_at TEXT)");
      exec(ndb, "INSERT INTO game_character VALUES(8002, 1, 'NoInvHero', 50000, 0, NULL, 'now')");
      exec(ndb, "INSERT INTO p12_lucky_config(round_id,min_number,max_number,draw_cost_gold,fix_cost_gold,daily_limit,active)"
          + " VALUES(50, 1, 100, 100, 200, 100, 1)");
      assertAllLuckyOpsFailClosedAndRollback(ndb, 8002, 50000L, "missing character_inventory");
    }
  }

  private static void assertAllLuckyOpsFailClosedAndRollback(
      Database db, int charId, long expectedGold, String label) throws Exception {
    long now = 1_780_020_000L;
    int[] ops = {
      ContractAndLuckyService.OP_LUCKY_DRAW,
      ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN,
      ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX
    };
    for (int op : ops) {
      byte[] body = op == ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX
          ? new PacketWriter().u32(644).toByteArray()
          : new byte[0];
      var res = ContractAndLuckyService.handlePacket(db, charId, new Packet(op, body), now);
      check(!res.accepted(), label + " op=0x" + Integer.toHexString(op) + " rejected");
      check(Integer.valueOf(1).equals(res.fields().get("Result")),
          label + " op=0x" + Integer.toHexString(op) + " Result=1");
      check(res.reason() != null && res.reason().startsWith("reward_item_unavailable"),
          label + " op=0x" + Integer.toHexString(op) + " reason starts with reward_item_unavailable");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=?", charId) == expectedGold,
          label + " op=0x" + Integer.toHexString(op) + " gold untouched");
      check(queryLong(db, "SELECT COALESCE(SUM(play_count),0) FROM p12_event_daily_participation WHERE character_id=?", charId) == 0L,
          label + " op=0x" + Integer.toHexString(op) + " daily quota untouched");
      check(queryLong(db, "SELECT COUNT(*) FROM e2_lucky_state WHERE character_id=?", charId) == 0L,
          label + " op=0x" + Integer.toHexString(op) + " e2_lucky_state rolled back");
      check(queryLong(db, "SELECT COUNT(*) FROM e2_lucky_affix_state WHERE character_id=?", charId) == 0L,
          label + " op=0x" + Integer.toHexString(op) + " e2_lucky_affix_state rolled back");
      check(queryLong(db, "SELECT COUNT(*) FROM e2_lucky_history WHERE character_id=?", charId) == 0L,
          label + " op=0x" + Integer.toHexString(op) + " e2_lucky_history empty");
      check(queryLong(db, "SELECT COUNT(*) FROM e2_lucky_reward_ledger WHERE character_id=? AND grant_mode='LEDGER_ONLY'", charId) == 0L,
          label + " op=0x" + Integer.toHexString(op) + " zero LEDGER_ONLY rows");
      check(queryLong(db, "SELECT COUNT(*) FROM e2_lucky_reward_ledger WHERE character_id=?", charId) == 0L,
          label + " op=0x" + Integer.toHexString(op) + " e2_lucky_reward_ledger empty");
      if (queryLong(db, "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='economy_ledger_tx'") == 1L) {
        check(queryLong(db, "SELECT COUNT(*) FROM economy_ledger_tx WHERE character_id=?", charId) == 0L,
            label + " op=0x" + Integer.toHexString(op) + " economy_ledger_tx empty");
      }
    }
  }
}
