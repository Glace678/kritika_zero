// 【模块职责】验证幸运数字/灯笼锁词条幂等防重扣、复式账本入账与线上榜单数组真实编解码闭环。
// 【上游入口与下游输出】经 P12WaveRouter 分发 0x244C/0x42CB/0xC15E/0xCD42/0x59DC/0xCA27 并校验钱包、账本与 S2C 字节流。
// 【线程模型与不变量】单测独占隔离临时 SQLite 库，校验重复锁零扣费、复式借贷平衡与协议榜单非空零残留字节。
// 【安全修改指南】以 java -ea LoopG11LuckyClosureRegression 运行，不得修改正式玩家存档或原版经济费率。

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class LoopG11LuckyClosureRegression {
  private static final int TAG_LUCKY_NUMBERS_RANKS = 10855;
  private static final int TAG_LUCKY_LANTERN_RANKS = 19627;
  private static int assertions;

  private LoopG11LuckyClosureRegression() {}

  private record WireRankRow(int rank, long characterId, String name, int drawCount, long bestNumber) {}

  private record WireRankReply(boolean syncUi, List<WireRankRow> rows) {}

  private static final int LUCKY_HISTORY_TYPE16 =
      org.jfzr.protocol.OpcodeHash.hash16("Apple::LuckyNumbersHistoryInfo");
  private static final int LUCKY_LANTERN_RESULT_TYPE16 =
      org.jfzr.protocol.OpcodeHash.hash16("Apple::LuckyLanternDrawResult");

  private static Map<String, Object> decodeDrawWireReply(Packet reply) {
    PacketReader reader = new PacketReader(reply.body());
    int result = (int) reader.u32();
    List<Long> numbers = readU32Array(reader, 24972);
    int historyCount = readHistoryArrayCount(reader, 732, LUCKY_HISTORY_TYPE16);
    List<WireRankRow> ranks = readRankArray(reader, TAG_LUCKY_NUMBERS_RANKS, P12EconomyService.LUCKY_RANK_ENTRY_TYPE16);
    check(reader.remaining() == 0, "0x244C draw reply has 0 unread wire bytes");
    return Map.of("Result", result, "Numbers", numbers, "HistoryCount", historyCount, "Ranks", ranks);
  }

  private static Map<String, Object> decodeLanternDrawWireReply(Packet reply) {
    PacketReader reader = new PacketReader(reply.body());
    int result = (int) reader.u32();
    long luckyCount = reader.u32();
    List<Long> successCounts = readU32Array(reader, 51530);
    int drawResultsCount = readHistoryArrayCount(reader, 20979, LUCKY_LANTERN_RESULT_TYPE16);
    List<WireRankRow> ranks = readRankArray(reader, 59689, P12EconomyService.LUCKY_LANTERN_RANK_ENTRY_TYPE16);
    check(reader.remaining() == 0, "0x42CB lantern draw reply has 0 unread wire bytes");
    return Map.of(
        "Result", result,
        "LuckyCount", luckyCount,
        "SuccessCounts", successCounts,
        "DrawResultsCount", drawResultsCount,
        "Ranks", ranks);
  }

  private static Map<String, Object> decodeRerollWireReply(Packet reply) {
    PacketReader reader = new PacketReader(reply.body());
    int result = (int) reader.u32();
    long type = reader.u32();
    int boardEntries = readAffixBoardMapSize(reader, 50771);
    check(reader.u16() == 15191 && reader.u16() == 63617, "0xCD42 BoardInfo struct_hdr");
    boolean isFixed = reader.u8() == 1;
    boolean recvBoth = reader.u8() == 1;
    boolean recvStage = reader.u8() == 1;
    boolean recvLevel = reader.u8() == 1;
    long rerollCount = reader.u32();
    long rewardRerollCount = reader.u32();
    check(reader.u16() == 61304 && reader.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "0xCD42 UpdateTime hdr");
    long updateTime = reader.u64();
    int rewardEntries = readU32MapSize(reader, 53179);
    check(reader.remaining() == 0, "0xCD42 reroll reply has 0 unread wire bytes");
    if (result == 0) {
      check(boardEntries == 4 && rewardEntries > 0 && updateTime >= 1_000_000_000_000_000L,
          "0xCD42 populates 4-slot BoardData, RewardData, and microsecond UpdateTime");
    } else {
      check(boardEntries == 0 && rewardEntries == 0 && updateTime == 0L,
          "rejected 0xCD42 leaves BoardData, RewardData, and UpdateTime empty");
    }
    return Map.of(
        "Result", result,
        "Type", type,
        "IsFixed", isFixed,
        "IsReceiveBothJackpot", recvBoth,
        "IsReceiveStageJackpot", recvStage,
        "IsReceiveLevelJackpot", recvLevel,
        "RerollCount", rerollCount,
        "RewardRerollCount", rewardRerollCount,
        "UpdateTime", updateTime);
  }

  private static int readHistoryArrayCount(PacketReader reader, int expectedFieldTag, int expectedElemType) {
    check(reader.u16() == expectedFieldTag, "history array field tag " + expectedFieldTag);
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "history array container type tag");
    int count = (int) reader.u32();
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i), "history item tag " + i);
      check(reader.u16() == expectedElemType, "history item type16 " + i);
      reader.u64(); // history_id
      reader.u32(); // drawn_number
      reader.u32(); // success_tier
      reader.u64(); // created_at
    }
    return count;
  }

  private static int readAffixBoardMapSize(PacketReader reader, int expectedFieldTag) {
    check(reader.u16() == expectedFieldTag, "board map field tag " + expectedFieldTag);
    check(reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "board map container type tag");
    int count = (int) reader.u32();
    for (int i = 0; i < count; i++) {
      reader.u32(); // slot index
      reader.u32(); // affix id
      reader.u8();  // locked flag
    }
    return count;
  }

  private static List<Long> readU32Array(PacketReader reader, int expectedFieldTag) {
    check(reader.u16() == expectedFieldTag, "u32 array field tag " + expectedFieldTag);
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "u32 array container type tag");
    int count = (int) reader.u32();
    List<Long> values = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      values.add(reader.u32());
    }
    return values;
  }

  private static int readU32MapSize(PacketReader reader, int expectedFieldTag) {
    check(reader.u16() == expectedFieldTag, "u32 map field tag " + expectedFieldTag);
    check(reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "u32 map container type tag");
    int count = (int) reader.u32();
    for (int i = 0; i < count; i++) {
      reader.u32();
      reader.u32();
    }
    return count;
  }

  private static List<WireRankRow> readRankArray(
      PacketReader reader, int expectedFieldTag, int expectedElemType) {
    check(reader.u16() == expectedFieldTag, "rank array field tag matches schema");
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "rank array container type tag");
    int count = (int) reader.u32();
    List<WireRankRow> rows = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i), "rank item tag " + i);
      check(reader.u16() == expectedElemType, "rank item type16 " + i);
      int rank = (int) reader.u32();
      long charId = reader.u64();
      String name = readWstr(reader);
      int drawCount = (int) reader.u32();
      long bestNumber = reader.u32();
      rows.add(new WireRankRow(rank, charId, name, drawCount, bestNumber));
    }
    return rows;
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("LoopG11LuckyClosureRegression failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("lucky-closure-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
  }

  private static Session makeOnlineSession(EmbeddedChannel ch, int charId, long accountId, String name) {
    Session s = new Session("lucky-closure-online-" + charId, ch, Stage.GAME);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    s.villageEntry(true);
    return s;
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

  private static Packet dispatchPacket(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    check(handled, "route handled op=0x" + Integer.toHexString(opcode));
    check(sink.size() == 1, "single reply emitted for op=0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    check(sink.get(0).opcode() == schema.s2cOpcode(), "S2C opcode matches schema for op=0x" + Integer.toHexString(opcode));
    return sink.get(0);
  }

  private static Map<String, Object> decodeChangeNumberWireReply(Packet reply) {
    PacketReader reader = new PacketReader(reply.body());
    int result = (int) reader.u32();
    long number = reader.u32();
    List<WireRankRow> ranks = readRankArray(reader, TAG_LUCKY_NUMBERS_RANKS, P12EconomyService.LUCKY_RANK_ENTRY_TYPE16);
    check(reader.remaining() == 0, "0x1D57 change number reply has 0 unread wire bytes");
    return Map.of("Result", result, "Number", number, "Ranks", ranks);
  }

  private static Map<String, Object> dispatchDecoded(Database db, Session actor, int opcode, byte[] body) {
    Packet reply = dispatchPacket(db, actor, opcode, body);
    if (opcode == P12EconomyService.OP_LUCKY_CHANGE_NUMBER) {
      return decodeChangeNumberWireReply(reply);
    }
    if (opcode == P12EconomyService.OP_LUCKY_DRAW) {
      return decodeDrawWireReply(reply);
    }
    if (opcode == P12EconomyService.OP_LUCKY_DRAW_LANTERN) {
      return decodeLanternDrawWireReply(reply);
    }
    if (opcode == P12EconomyService.OP_LUCKY_REROLL_AFFIX) {
      return decodeRerollWireReply(reply);
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), reply.body());
  }

  private static WireRankReply decodeRankWireReply(Packet reply, boolean lantern) {
    PacketReader reader = new PacketReader(reply.body());
    int syncRaw = reader.u8();
    check(syncRaw == 0 || syncRaw == 1, "SyncUI valid bool byte");
    boolean syncUi = syncRaw == 1;
    int expectedFieldTag = lantern ? TAG_LUCKY_LANTERN_RANKS : TAG_LUCKY_NUMBERS_RANKS;
    int expectedElemType = lantern
        ? P12EconomyService.LUCKY_LANTERN_RANK_ENTRY_TYPE16
        : P12EconomyService.LUCKY_RANK_ENTRY_TYPE16;
    check(reader.u16() == expectedFieldTag, "rank array field tag matches schema");
    check(reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "rank array container type tag");
    int count = (int) reader.u32();
    List<WireRankRow> rows = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i), "rank item tag " + i);
      check(reader.u16() == expectedElemType, "rank item type16 " + i);
      int rank = (int) reader.u32();
      long charId = reader.u64();
      String name = readWstr(reader);
      int drawCount = (int) reader.u32();
      long bestNumber = reader.u32();
      rows.add(new WireRankRow(rank, charId, name, drawCount, bestNumber));
    }
    check(reader.remaining() == 0, "rank reply has 0 unread wire bytes");
    return new WireRankReply(syncUi, rows);
  }

  private static String readWstr(PacketReader reader) {
    int codeUnits = reader.u16();
    check(codeUnits >= 1 && codeUnits * 2 <= reader.remaining(), "valid wstr length");
    byte[] raw = reader.bytes(codeUnits * 2);
    check(raw[raw.length - 1] == 0 && raw[raw.length - 2] == 0, "null-terminated wstr");
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE p12_lucky_config(round_id INTEGER PRIMARY KEY,"
        + " min_number INTEGER, max_number INTEGER, draw_cost_gold INTEGER,"
        + " fix_cost_gold INTEGER, active INTEGER)");
    exec(db, "INSERT INTO account VALUES(1,'Alice',1000,0),(2,'Bob',1000,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'Alice',48940,0,NULL,'now'),"
        + "(102,2,'Bob',20000,0,NULL,'now')");
  }

  private static void verifyJournalBalanced(Database db, long expectedTxCount, long expectedGoldConsumed)
      throws Exception {
    check(queryLong(db, "SELECT COUNT(*) FROM economy_ledger_tx") == expectedTxCount,
        "economy_ledger_tx count == " + expectedTxCount);
    check(queryLong(db, "SELECT COUNT(DISTINCT request_key) FROM economy_ledger_tx WHERE request_key IS NOT NULL")
        == expectedTxCount, "all ledger request_key values non-null and unique");
    check(queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal") == expectedTxCount * 2L,
        "double-entry journal has 2 rows per tx");
    check(queryLong(db, "SELECT COUNT(*) FROM (SELECT tx_id,pair_no FROM economy_double_entry_journal"
        + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L,
        "double-entry journal strictly balanced");
    check(queryLong(db, "SELECT balance FROM economy_system_account"
        + " WHERE account='system:sink:lucky' AND asset='GOLD'") == expectedGoldConsumed,
        "system:sink:lucky GOLD balance == " + expectedGoldConsumed);
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("loop-g11-lucky-closure-");
    Path dbPath = tempDir.resolve("lucky.db");
    try {
      Database db = new Database(dbPath.toString());
      seedSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session alice = makeSession(101, 1L, "Alice");
      Session bob = makeSession(102, 2L, "Bob");

      // 0. Unconfigured rank query still decodes cleanly with empty array via decodeReply
      Map<String, Object> emptyNumRank = dispatchDecoded(db, alice, P12EconomyService.OP_LUCKY_RANK_INFO, new byte[0]);
      check(Boolean.FALSE.equals(emptyNumRank.get("SyncUI"))
          && Long.valueOf(0L).equals(emptyNumRank.get("LuckyNumbersRanks")),
          "unconfigured 0x59DC decodes with SyncUI=false and empty array");
      Map<String, Object> emptyLanRank = dispatchDecoded(db, alice, P12EconomyService.OP_LUCKY_LANTERN_RANK, new byte[0]);
      check(Boolean.FALSE.equals(emptyLanRank.get("SyncUI"))
          && Long.valueOf(0L).equals(emptyLanRank.get("LuckyLanternRanks")),
          "unconfigured 0xCA27 decodes with SyncUI=false and empty array");

      // Configure active round: draw=100 gold, fix=200 gold
      exec(db, "INSERT INTO p12_lucky_config VALUES(30, 1, 100, 100, 200, 1)");

      // 1. Normal draw (0x244C) + Lantern draw (0x42CB) deduct gold and record double-entry journal
      Map<String, Object> draw1 = dispatchDecoded(db, alice, P12EconomyService.OP_LUCKY_DRAW, new byte[0]);
      check(((Number) draw1.get("Result")).intValue() == 0, "0x244C normal draw succeeds");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 48840L,
          "0x244C deducted 100 gold");
      verifyJournalBalanced(db, 1L, 100L);

      Map<String, Object> lantern1 = dispatchDecoded(db, alice, P12EconomyService.OP_LUCKY_DRAW_LANTERN, new byte[0]);
      check(((Number) lantern1.get("Result")).intValue() == 0, "0x42CB lantern draw succeeds");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 48740L,
          "0x42CB deducted 100 gold");
      verifyJournalBalanced(db, 2L, 200L);

      // 2. First affix lock (0xC15E) deducts 200 gold, sets affix_board_fixed=true, records ledger
      Map<String, Object> fix1 = dispatchDecoded(db, alice, P12EconomyService.OP_LUCKY_FIX_AFFIX,
          new PacketWriter().u32(1).toByteArray());
      check(((Number) fix1.get("Result")).intValue() == 0, "1st 0xC15E lock succeeds");
      check(Boolean.TRUE.equals(fix1.get("IsFixed")), "1st 0xC15E sets IsFixed=true");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 48540L,
          "1st 0xC15E deducted 200 gold");
      check(queryLong(db, "SELECT level_value FROM p12_progression_state"
          + " WHERE character_id=101 AND state_key='lucky_affix_lock_count'") == 1L,
          "lucky_affix_lock_count == 1 after 1st lock");
      verifyJournalBalanced(db, 3L, 400L);

      // 3. Second consecutive affix lock (0xC15E) rejected with Result=1, 0 gold deducted, 0 ledger delta
      Map<String, Object> fix2 = dispatchDecoded(db, alice, P12EconomyService.OP_LUCKY_FIX_AFFIX,
          new PacketWriter().u32(1).toByteArray());
      check(((Number) fix2.get("Result")).intValue() == 1, "duplicate 0xC15E rejected with Result=1");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 48540L,
          "duplicate 0xC15E deducts 0 gold");
      check(queryLong(db, "SELECT level_value FROM p12_progression_state"
          + " WHERE character_id=101 AND state_key='lucky_affix_lock_count'") == 1L,
          "duplicate 0xC15E does not increment lock count");
      verifyJournalBalanced(db, 3L, 400L);

      // 4. Reroll (0xCD42) deducts 100 gold, records ledger, PRESERVES lock -> explicit unlock then re-lock succeeds
      Map<String, Object> reroll = dispatchDecoded(db, alice, P12EconomyService.OP_LUCKY_REROLL_AFFIX, new byte[0]);
      check(((Number) reroll.get("Result")).intValue() == 0, "0xCD42 reroll succeeds");
      check(Boolean.TRUE.equals(reroll.get("IsFixed")), "0xCD42 preserves affix board lock");
      check(((Number) reroll.get("RerollCount")).longValue() == 1L, "0xCD42 increments RerollCount");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 48440L,
          "0xCD42 deducted 100 gold");
      verifyJournalBalanced(db, 4L, 500L);

      // Explicit unlock (mask=0) costs 0 gold, then locking mask=3 deducts 200 gold
      Map<String, Object> unlock = dispatchDecoded(db, alice, P12EconomyService.OP_LUCKY_FIX_AFFIX,
          new PacketWriter().u32(0).toByteArray());
      check(((Number) unlock.get("Result")).intValue() == 0 && Boolean.FALSE.equals(unlock.get("IsFixed")),
          "explicit 0xC15E unlock clears IsFixed with 0 gold");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 48440L,
          "explicit unlock deducts 0 gold");

      Map<String, Object> fixAfterReroll = dispatchDecoded(db, alice, P12EconomyService.OP_LUCKY_FIX_AFFIX,
          new PacketWriter().u32(3).toByteArray());
      check(((Number) fixAfterReroll.get("Result")).intValue() == 0, "0xC15E succeeds after explicit unlock");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 48240L,
          "0xC15E after unlock deducted 200 gold");
      check(queryLong(db, "SELECT level_value FROM p12_progression_state"
          + " WHERE character_id=101 AND state_key='lucky_affix_lock_count'") == 2L,
          "lucky_affix_lock_count == 2 after second valid lock");
      verifyJournalBalanced(db, 5L, 700L);

      // Duplicate lock with same mask=3 still rejected
      Map<String, Object> fixDupAgain = dispatchDecoded(db, alice, P12EconomyService.OP_LUCKY_FIX_AFFIX,
          new PacketWriter().u32(3).toByteArray());
      check(((Number) fixDupAgain.get("Result")).intValue() == 1, "re-locked duplicate 0xC15E rejected");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == 48240L,
          "re-locked duplicate 0xC15E deducts 0 gold");
      verifyJournalBalanced(db, 5L, 700L);

      // 5. Bob also draws normal + lantern, then verify real wire rank arrays for 0x59DC and 0xCA27
      dispatchDecoded(db, bob, P12EconomyService.OP_LUCKY_DRAW, new byte[0]);
      dispatchDecoded(db, bob, P12EconomyService.OP_LUCKY_DRAW_LANTERN, new byte[0]);
      verifyJournalBalanced(db, 7L, 900L);

      List<P12EconomyService.LuckyRankEntry> dbNumRanks = P12EconomyService.loadLuckyLeaderboard(dao, false, 20);
      List<P12EconomyService.LuckyRankEntry> dbLanRanks = P12EconomyService.loadLuckyLeaderboard(dao, true, 20);
      check(dbNumRanks.size() == 2, "DB normal draw leaderboard has 2 players");
      check(dbLanRanks.size() == 2, "DB lantern leaderboard has 2 players");

      Packet numRankPacket = dispatchPacket(db, alice, P12EconomyService.OP_LUCKY_RANK_INFO, new byte[0]);
      WireRankReply numWire = decodeRankWireReply(numRankPacket, false);
      check(numWire.syncUi(), "0x59DC SyncUI is true");
      check(numWire.rows().size() == dbNumRanks.size(), "0x59DC LuckyNumbersRanks wire count matches DB");
      for (int i = 0; i < dbNumRanks.size(); i++) {
        P12EconomyService.LuckyRankEntry expected = dbNumRanks.get(i);
        WireRankRow actual = numWire.rows().get(i);
        check(actual.rank() == expected.rank()
            && actual.characterId() == expected.characterId()
            && expected.characterName().equals(actual.name())
            && actual.drawCount() == expected.drawCount()
            && actual.bestNumber() == expected.bestNumber(),
            "0x59DC wire row " + i + " matches DB entry");
      }

      Packet lanRankPacket = dispatchPacket(db, alice, P12EconomyService.OP_LUCKY_LANTERN_RANK, new byte[0]);
      WireRankReply lanWire = decodeRankWireReply(lanRankPacket, true);
      check(lanWire.syncUi(), "0xCA27 SyncUI is true");
      check(lanWire.rows().size() == dbLanRanks.size(), "0xCA27 LuckyLanternRanks wire count matches DB");
      for (int i = 0; i < dbLanRanks.size(); i++) {
        P12EconomyService.LuckyRankEntry expected = dbLanRanks.get(i);
        WireRankRow actual = lanWire.rows().get(i);
        check(actual.rank() == expected.rank()
            && actual.characterId() == expected.characterId()
            && expected.characterName().equals(actual.name())
            && actual.drawCount() == expected.drawCount()
            && actual.bestNumber() == expected.bestNumber(),
            "0xCA27 wire row " + i + " matches DB entry");
      }

      // Verify every single journal row has valid opcode and source/sink accounts
      check(queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal"
          + " WHERE asset_type='GOLD' AND sink_account='system:sink:lucky'"
          + " AND reason_opcode IN (9292,17099,49502,52546)") == 14L,
          "all 14 journal sides recorded with expected lucky opcodes and system:sink:lucky");

      // 6. Online EmbeddedChannel EconomyEnvelope & replay checks for Lucky Numbers write operations
      verifyOnlineLuckyEnvelopeAndReplay(db);

      // 7. PROBE-3 hard gates: zero-draw admission, 0x1D57 single-row upsert, seed injection, fix_cost_gold=0 fallback, reroll cap
      verifyProbe3AffixHardGates(tempDir);

      System.out.println("{\"loopG11LuckyClosureAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      try (var walk = Files.walk(tempDir)) {
        walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void verifyOnlineLuckyEnvelopeAndReplay(Database db) throws Exception {
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session onlineBob = makeOnlineSession(ch, 102, 2L, "Bob");
      long bobGold = queryLong(db, "SELECT gold FROM game_character WHERE id=102");

      // Bare packets on online channel must be rejected with 0 gold deducted
      byte[] rawPick4 = new PacketWriter().u32(42).toByteArray();
      check(((Number) dispatchDecoded(db, onlineBob, P12EconomyService.OP_LUCKY_CHANGE_NUMBER, rawPick4)
          .get("Result")).intValue() == 1, "bare 0x1D57 rejected on online channel");
      check(((Number) dispatchDecoded(db, onlineBob, P12EconomyService.OP_LUCKY_DRAW, new byte[0])
          .get("Result")).intValue() == 1, "bare 0x244C rejected on online channel");
      check(((Number) dispatchDecoded(db, onlineBob, P12EconomyService.OP_LUCKY_FIX_AFFIX,
          new PacketWriter().u32(1).toByteArray()).get("Result")).intValue() == 1,
          "bare 0xC15E rejected on online channel");
      check(((Number) dispatchDecoded(db, onlineBob, P12EconomyService.OP_LUCKY_REROLL_AFFIX, new byte[0])
          .get("Result")).intValue() == 1, "bare 0xCD42 rejected on online channel");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == bobGold,
          "bare online lucky writes leave Bob gold untouched");

      // Tampered checksum rejected
      byte[] badPick7 = wrapNativeEnvelope(P12EconomyService.OP_LUCKY_CHANGE_NUMBER, rawPick4, 1);
      badPick7[badPick7.length - 1] ^= 0x0F;
      check(((Number) dispatchDecoded(db, onlineBob, P12EconomyService.OP_LUCKY_CHANGE_NUMBER, badPick7)
          .get("Result")).intValue() == 1, "tampered CRC16 0x1D57 rejected on online channel");

      // Valid enveloped 0x1D57 (seq=1) succeeds; replayed seq=1 rejected
      byte[] okPick7 = wrapNativeEnvelope(P12EconomyService.OP_LUCKY_CHANGE_NUMBER, rawPick4, 1);
      Map<String, Object> pickRes = dispatchDecoded(db, onlineBob, P12EconomyService.OP_LUCKY_CHANGE_NUMBER, okPick7);
      check(((Number) pickRes.get("Result")).intValue() == 0 && Long.valueOf(42L).equals(pickRes.get("Number")),
          "valid 7-byte online 0x1D57 accepted");
      check(((Number) dispatchDecoded(db, onlineBob, P12EconomyService.OP_LUCKY_CHANGE_NUMBER, okPick7)
          .get("Result")).intValue() == 1, "replayed seq=1 online 0x1D57 rejected");

      // Valid enveloped 0x244C (seq=2), 0xC15E (seq=3), 0xCD42 (seq=4), 0x42CB (seq=5)
      byte[] okDraw = wrapNativeEnvelope(P12EconomyService.OP_LUCKY_DRAW, new byte[0], 2);
      check(((Number) dispatchDecoded(db, onlineBob, P12EconomyService.OP_LUCKY_DRAW, okDraw)
          .get("Result")).intValue() == 0, "valid 3-byte online 0x244C accepted");
      check(((Number) dispatchDecoded(db, onlineBob, P12EconomyService.OP_LUCKY_DRAW, okDraw)
          .get("Result")).intValue() == 1, "replayed seq=2 online 0x244C rejected");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == bobGold - 100L,
          "online 0x244C deducted 100 gold once");

      byte[] okFix = wrapNativeEnvelope(P12EconomyService.OP_LUCKY_FIX_AFFIX,
          new PacketWriter().u32(1).toByteArray(), 3);
      check(((Number) dispatchDecoded(db, onlineBob, P12EconomyService.OP_LUCKY_FIX_AFFIX, okFix)
          .get("Result")).intValue() == 0, "valid 7-byte online 0xC15E accepted");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == bobGold - 300L,
          "online 0xC15E deducted 200 gold");

      byte[] okReroll = wrapNativeEnvelope(P12EconomyService.OP_LUCKY_REROLL_AFFIX, new byte[0], 4);
      check(((Number) dispatchDecoded(db, onlineBob, P12EconomyService.OP_LUCKY_REROLL_AFFIX, okReroll)
          .get("Result")).intValue() == 0, "valid 3-byte online 0xCD42 accepted");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == bobGold - 400L,
          "online 0xCD42 deducted 100 gold");

      byte[] okLantern = wrapNativeEnvelope(P12EconomyService.OP_LUCKY_DRAW_LANTERN, new byte[0], 5);
      check(((Number) dispatchDecoded(db, onlineBob, P12EconomyService.OP_LUCKY_DRAW_LANTERN, okLantern)
          .get("Result")).intValue() == 0, "valid 3-byte online 0x42CB accepted");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=102") == bobGold - 500L,
          "online 0x42CB deducted 100 gold");
      verifyJournalBalanced(db, 11L, 1400L);
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyProbe3AffixHardGates(Path tempDir) throws Exception {
    Path gateDbPath = tempDir.resolve("probe3-gates.db");
    try (Database gdb = new Database(gateDbPath.toString())) {
      seedSchema(gdb);
      exec(gdb, "INSERT INTO p12_lucky_config(round_id,min_number,max_number,draw_cost_gold,fix_cost_gold,active)"
          + " VALUES(70, 1, 100, 100, 0, 1)");
      Session charlie = makeSession(103, 3L, "Charlie");
      exec(gdb, "INSERT INTO account VALUES(3,'Charlie',1000,0)");
      exec(gdb, "INSERT INTO game_character VALUES(103,3,'Charlie',50000,0,NULL,'now')");

      // Repeated 0x1D57 updates single CHANGE: row and validates 1..99
      for (int n = 11; n <= 15; n++) {
        Map<String, Object> chg = dispatchDecoded(gdb, charlie, P12EconomyService.OP_LUCKY_CHANGE_NUMBER,
            new PacketWriter().u32(n).toByteArray());
        check(((Number) chg.get("Result")).intValue() == 0, "0x1D57 accepts valid number " + n);
      }
      check(queryLong(gdb, "SELECT COUNT(*) FROM p12_lucky_numbers WHERE character_id=103 AND round_id=70") == 1L,
          "repeated 0x1D57 keeps single CHANGE: row in p12_lucky_numbers");
      check(((Number) dispatchDecoded(gdb, charlie, P12EconomyService.OP_LUCKY_CHANGE_NUMBER,
          new PacketWriter().u32(100).toByteArray()).get("Result")).intValue() == 1,
          "0x1D57 rejects number=100 outside 1..99");

      // Zero-draw char cannot call 0xC15E or 0xCD42 even after 0x1D57
      long goldBefore = queryLong(gdb, "SELECT gold FROM game_character WHERE id=103");
      check(((Number) dispatchDecoded(gdb, charlie, P12EconomyService.OP_LUCKY_FIX_AFFIX, new byte[0])
          .get("Result")).intValue() == 1, "zero-draw 0xC15E rejected");
      check(((Number) dispatchDecoded(gdb, charlie, P12EconomyService.OP_LUCKY_REROLL_AFFIX, new byte[0])
          .get("Result")).intValue() == 1, "zero-draw 0xCD42 rejected");
      check(queryLong(gdb, "SELECT gold FROM game_character WHERE id=103") == goldBefore,
          "zero-draw affix rejections deduct 0 gold");

      // Real draw enables affix board; 0xC15E with 0x12345678 rejected and never writes affix_seed
      check(((Number) dispatchDecoded(gdb, charlie, P12EconomyService.OP_LUCKY_DRAW, new byte[0])
          .get("Result")).intValue() == 0, "real draw succeeds");
      long goldAfterDraw = queryLong(gdb, "SELECT gold FROM game_character WHERE id=103");
      check(((Number) dispatchDecoded(gdb, charlie, P12EconomyService.OP_LUCKY_FIX_AFFIX,
          new PacketWriter().u32(0x12345678).toByteArray()).get("Result")).intValue() == 1,
          "forged 0x12345678 0xC15E rejected");
      check(queryLong(gdb, "SELECT affix_seed FROM e2_lucky_state WHERE character_id=103") != 0x12345678L,
          "forged 0x12345678 never written to affix_seed");
      check(queryLong(gdb, "SELECT gold FROM game_character WHERE id=103") == goldAfterDraw,
          "forged 0xC15E deducts 0 gold");

      // fix_cost_gold=0 falls back to draw_cost_gold=100 for 0-byte 0xC15E
      Map<String, Object> fallbackFix = dispatchDecoded(
          gdb, charlie, P12EconomyService.OP_LUCKY_FIX_AFFIX, new byte[0]);
      check(((Number) fallbackFix.get("Result")).intValue() == 0
          && Boolean.TRUE.equals(fallbackFix.get("IsFixed")),
          "0-byte 0xC15E locks board when player can pay fallback draw_cost_gold");
      check(queryLong(gdb, "SELECT gold FROM game_character WHERE id=103") == goldAfterDraw - 100L,
          "fix_cost_gold=0 charges fallback draw_cost_gold=100");
      long seedAfterFix = queryLong(gdb, "SELECT affix_seed FROM e2_lucky_state WHERE character_id=103");
      check(seedAfterFix > 0L && seedAfterFix != 0x12345678L, "server-generated affix_seed is positive");

      // Reroll preserves affix_board_fixed and enforces MAX_AFFIX_REROLLS=100
      Map<String, Object> rr1 = dispatchDecoded(gdb, charlie, P12EconomyService.OP_LUCKY_REROLL_AFFIX, new byte[0]);
      check(((Number) rr1.get("Result")).intValue() == 0 && Boolean.TRUE.equals(rr1.get("IsFixed")),
          "0xCD42 preserves IsFixed=true");
      exec(gdb, "UPDATE e2_lucky_affix_state SET reroll_count=100 WHERE character_id=103");
      long goldAtCap = queryLong(gdb, "SELECT gold FROM game_character WHERE id=103");
      Map<String, Object> overCap = dispatchDecoded(gdb, charlie, P12EconomyService.OP_LUCKY_REROLL_AFFIX, new byte[0]);
      check(((Number) overCap.get("Result")).intValue() == 1, "101st 0xCD42 rejected at MAX_AFFIX_REROLLS");
      check(queryLong(gdb, "SELECT gold FROM game_character WHERE id=103") == goldAtCap,
          "over-cap 0xCD42 deducts 0 gold");
      P12WaveRouter.shutdownBatchEngine(gdb);
    }
  }
}
