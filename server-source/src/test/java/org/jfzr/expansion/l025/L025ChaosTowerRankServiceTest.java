// 【模块职责】验证 L025ChaosTowerRankService 分难度隔离、优胜覆盖、防伪拦截、畸形分页裁剪与重启持久化。
// 【上游入口与下游输出】在独立临时 SQLite 库中直接调用 L025ChaosTowerRankService 并校对 0x5E0B/0x86CA 线格式回包。
// 【线程模型与不变量】单 JVM 隔离临时目录，测试结束删除临时库，不修改生产数据或既有回归行为。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L025 排行榜逻辑后运行本测试与 StageRankingHardeningRegression。

package org.jfzr.expansion.l025;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l025.L025ChaosTowerRankService.ChaosTowerRankEntry;
import org.jfzr.expansion.l025.L025ChaosTowerRankService.ChaosTowerRankPage;
import org.jfzr.expansion.l025.L025ChaosTowerRankService.ChaosTowerRankRequest;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.PacketReader;

public final class L025ChaosTowerRankServiceTest {
  private static int assertions;

  private L025ChaosTowerRankServiceTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L025ChaosTowerRankServiceTest failed: " + label);
    }
  }

  private static byte[] encodeInts(int... values) {
    ByteBuffer buf = ByteBuffer.allocate(values.length * 4).order(ByteOrder.LITTLE_ENDIAN);
    for (int value : values) {
      buf.putInt(value);
    }
    return buf.array();
  }

  private static String readWstr(PacketReader reader) {
    int units = reader.u16();
    byte[] raw = reader.bytes(units * 2);
    return new String(raw, 0, Math.max(0, raw.length - 2), StandardCharsets.UTF_16LE);
  }

  private static boolean tableExists(Database db, String tableName) throws Exception {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static byte[] encodeReply(
      P12WaveStateDao dao, int charId, int opcode, byte[] requestBody) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    L025ChaosTowerRankService.fillChaosTowerOverrides(dao, charId, opcode, requestBody, overrides);
    check(Integer.valueOf(0).equals(overrides.get("Result")), "Result == 0 for op=" + opcode);
    return P12BinaryWireCodec.encodeReply(P12BinaryWireCodec.route(opcode), overrides).body();
  }

  private static void verifyEmptyDatabaseReadOnly(Database db, P12WaveStateDao dao)
      throws Exception {
    byte[] topBytes = encodeReply(dao, 1001, L025ChaosTowerRankService.OP_CHAOS_TOP100, null);
    PacketReader topReader = new PacketReader(topBytes);
    topReader.u16();
    topReader.u16();
    check(topReader.u32() == 0L, "empty 0x5E0B Ranks count == 0");
    check(topReader.u32() == 0L && topReader.remaining() == 0, "empty 0x5E0B clean wire");

    byte[] myBytes = encodeReply(dao, 1001, L025ChaosTowerRankService.OP_CHAOS_MY, new byte[0]);
    PacketReader myReader = new PacketReader(myBytes);
    myReader.u16();
    myReader.u16();
    check(myReader.u32() == 0L, "empty 0x86CA Rank count == 0");
    check(myReader.u32() == 0L && myReader.remaining() == 0, "empty 0x86CA clean wire");

    check(!tableExists(db, L025ChaosTowerRankService.TABLE_NAME),
        "empty DB query does not create l025_chaos_tower_rank");
  }

  private static void verifyAntiCheatRejections(P12WaveStateDao dao) {
    check(!L025ChaosTowerRankService.recordClearAtomic(
        null, 4, 1, "NullDao", 1, 70, 20, 1000, 10_000L, 5000L), "reject null dao");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, 0, 1, "BadDiff0", 1, 70, 20, 1000, 10_000L, 5000L), "reject difficulty=0");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, 99, 1, "BadDiff99", 1, 70, 20, 1000, 10_000L, 5000L), "reject difficulty=99");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, -4, 1, "BadDiffNeg", 1, 70, 20, 1000, 10_000L, 5000L), "reject negative difficulty");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, 4, 0, "BadChar", 1, 70, 20, 1000, 10_000L, 5000L), "reject charId=0");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, 4, 1, "FloorZero", 1, 70, 0, 1000, 10_000L, 5000L), "reject floor=0");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, 4, 1, "FloorNeg", 1, 70, -5, 1000, 10_000L, 5000L), "reject negative floor");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, 4, 1, "Floor21", 1, 70, 21, 1000, 10_000L, 5000L), "reject floor>20");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, 4, 1, "SubSecZero", 1, 70, 20, 1000, 0L, 5000L), "reject clearTimeMs=0");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, 4, 1, "SubSec999", 1, 70, 20, 1000, 999L, 5000L), "reject clearTimeMs=999");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, 4, 1, "SubSecNeg", 1, 70, 20, 1000, -1000L, 5000L), "reject negative clearTimeMs");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, 4, 1, "TimeOverflow", 1, 70, 20, 1000, 86_400_001L, 5000L), "reject excessive time");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, 4, 1, "BadScore", 1, 70, 20, -1, 10_000L, 5000L), "reject negative score");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, 4, 1, "BadDps", 1, 70, 20, 1000, 10_000L, -1L), "reject negative dps");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, 4, 1, "BadLevel", 1, 0, 20, 1000, 10_000L, 5000L), "reject level=0");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, 4, 1, "BadClass", -1, 70, 20, 1000, 10_000L, 5000L), "reject negative classType");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, 4, 1, "A".repeat(65), 1, 70, 20, 1000, 10_000L, 5000L), "reject name > 64 chars");
  }

  private static void verifyBetterOverwriteSemantics(P12WaveStateDao dao) {
    int diff = L025ChaosTowerRankService.DIFFICULTY_HARD;
    check(L025ChaosTowerRankService.recordClearAtomic(
        dao, diff, 201, "Runner", 3, 70, 15, 5000, 60_000L, 10_000L), "initial clear accepted");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, diff, 201, "Runner", 3, 70, 14, 99_999, 10_000L, 99_999L), "lower floor rejected");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, diff, 201, "Runner", 3, 70, 15, 4999, 10_000L, 99_999L), "lower score rejected");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, diff, 201, "Runner", 3, 70, 15, 5000, 65_000L, 99_999L), "slower time rejected");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, diff, 201, "Runner", 3, 70, 15, 5000, 60_000L, 9_999L), "lower dps rejected");
    check(!L025ChaosTowerRankService.recordClearAtomic(
        dao, diff, 201, "Runner", 3, 70, 15, 5000, 60_000L, 10_000L), "identical rejected");

    check(L025ChaosTowerRankService.recordClearAtomic(
        dao, diff, 201, "Runner", 3, 70, 15, 5000, 60_000L, 12_000L), "higher dps accepted");
    check(L025ChaosTowerRankService.recordClearAtomic(
        dao, diff, 201, "Runner", 3, 70, 15, 5000, 50_000L, 8_000L), "faster time accepted");
    check(L025ChaosTowerRankService.recordClearAtomic(
        dao, diff, 201, "Runner", 3, 70, 15, 6000, 70_000L, 5_000L), "higher score accepted");
    check(L025ChaosTowerRankService.recordClearAtomic(
        dao, diff, 201, "Runner", 3, 70, 20, 4000, 90_000L, 5_000L), "higher floor accepted");

    ChaosTowerRankEntry best = L025ChaosTowerRankService.queryMyRank(dao, diff, 201);
    check(best != null && best.clearFloor() == 20 && best.scorePoint() == 4000
        && best.clearTimeMs() == 90_000L && best.dps() == 5_000L, "best record retained");
  }

  private static void verifyDifficultyIsolationAndWire(P12WaveStateDao dao) {
    // Player 201 already has diff=109 floor=20 time=90_000L. Now record diff=4 & diff=1009.
    check(L025ChaosTowerRankService.recordClearAtomic(
        dao, 4, 201, "Runner", 3, 70, 20, 8000, 25_000L, 20_000L), "diff 4 char 201");
    check(L025ChaosTowerRankService.recordClearAtomic(
        dao, 1009, 201, "Runner", 3, 70, 18, 7000, 120_000L, 18_000L), "diff 1009 char 201");

    // Seed ties in diff=109: char 202 and char 203 tie for #1, pushing char 201 to #3.
    check(L025ChaosTowerRankService.recordClearAtomic(
        dao, 109, 202, "TieAlpha", 1, 70, 20, 9000, 40_000L, 30_000L), "diff 109 char 202");
    check(L025ChaosTowerRankService.recordClearAtomic(
        dao, 109, 203, "TieBeta", 2, 70, 20, 9000, 40_000L, 30_000L), "diff 109 char 203");

    // Verify diff=109 was not overwritten by diff=4 fast clear.
    ChaosTowerRankEntry d4 = L025ChaosTowerRankService.queryMyRank(dao, 4, 201);
    ChaosTowerRankEntry d109 = L025ChaosTowerRankService.queryMyRank(dao, 109, 201);
    ChaosTowerRankEntry d1009 = L025ChaosTowerRankService.queryMyRank(dao, 1009, 201);
    check(d4 != null && d4.rank() == 1 && d4.clearTimeMs() == 25_000L, "diff 4 isolated");
    check(d109 != null && d109.rank() == 3 && d109.clearTimeMs() == 90_000L, "diff 109 rank=3");
    check(d1009 != null && d1009.rank() == 1 && d1009.clearFloor() == 18, "diff 1009 isolated");

    // Wire verify 0x5E0B for diff=109
    byte[] top109 = encodeReply(
        dao, 201, L025ChaosTowerRankService.OP_CHAOS_TOP100, encodeInts(109, 1, 10));
    PacketReader topReader = new PacketReader(top109);
    topReader.u16();
    topReader.u16();
    check(topReader.u32() == 3L, "0x5E0B diff=109 count == 3");
    long[] expectedRanks = {1L, 1L, 3L};
    long[] expectedCids = {202L, 203L, 201L};
    for (int i = 0; i < 3; i++) {
      topReader.u16();
      check(topReader.u16() == StageRankingStore.CHAOS_TOWER_RANK_ELEM_TYPE16, "0x5E0B elem16");
      long rank = topReader.u32();
      long cid = topReader.u64();
      readWstr(topReader);
      topReader.u32();
      topReader.u32();
      long floor = topReader.u32();
      topReader.u64();
      check(rank == expectedRanks[i] && cid == expectedCids[i] && floor == 20L,
          "0x5E0B diff=109 entry " + i);
    }
    check(topReader.u32() == 0L && topReader.remaining() == 0, "0x5E0B diff=109 no trailing");

    // Wire verify 0x86CA for diff=109 (self) and unranked player
    byte[] my109 = encodeReply(dao, 201, L025ChaosTowerRankService.OP_CHAOS_MY, encodeInts(109));
    PacketReader myReader = new PacketReader(my109);
    myReader.u16();
    myReader.u16();
    check(myReader.u32() == 1L, "0x86CA diff=109 count == 1");
    myReader.u16();
    check(myReader.u16() == StageRankingStore.CHAOS_TOWER_RANK_ELEM_TYPE16, "0x86CA elem16");
    check(myReader.u32() == 3L && myReader.u64() == 201L && "Runner".equals(readWstr(myReader))
        && myReader.u32() == 3L && myReader.u32() == 70L && myReader.u32() == 20L
        && myReader.u64() == 90_000L, "0x86CA diff=109 exact fields");
    check(myReader.u32() == 0L && myReader.remaining() == 0, "0x86CA diff=109 no trailing");

    byte[] unranked = encodeReply(dao, 9999, L025ChaosTowerRankService.OP_CHAOS_MY, encodeInts(109));
    PacketReader unrankedReader = new PacketReader(unranked);
    unrankedReader.u16();
    unrankedReader.u16();
    check(unrankedReader.u32() == 0L && unrankedReader.u32() == 0L
        && unrankedReader.remaining() == 0, "0x86CA unranked returns empty Rank");
  }

  private static void verifyMalformedPayloadAndPaginationClamping(P12WaveStateDao dao) {
    // Seed 120 players in diff=4 so pagination and MAX_PAGE_SIZE=100 clamping are exercised.
    for (int i = 1; i <= 120; i++) {
      check(L025ChaosTowerRankService.recordClearAtomic(
          dao, 4, 1000 + i, "Climber_" + i, i % 10, 70, 19, 10_000 - i, 30_000L + i * 10L, 5000L),
          "seed diff=4 climber " + i);
    }

    // Truncated / null / malformed payloads must not throw and must fallback safely.
    ChaosTowerRankRequest reqNull = L025ChaosTowerRankService.parseRequest(null, 100);
    check(reqNull.difficulty() == 4 && reqNull.page() == 1 && reqNull.pageSize() == 100,
        "null body fallback");
    ChaosTowerRankRequest reqShort =
        L025ChaosTowerRankService.parseRequest(new byte[] {0x01, 0x02}, 100);
    check(reqShort.difficulty() == 4 && reqShort.page() == 1 && reqShort.pageSize() == 100,
        "2-byte truncated body fallback");
    ChaosTowerRankRequest reqBadAll =
        L025ChaosTowerRankService.parseRequest(encodeInts(777, -50, 999_999), 100);
    check(reqBadAll.difficulty() == 4 && reqBadAll.page() == 1 && reqBadAll.pageSize() == 100,
        "invalid difficulty + negative page + oversized pageSize clamped");
    ChaosTowerRankRequest reqMinVals = L025ChaosTowerRankService.parseRequest(
        encodeInts(109, Integer.MIN_VALUE, Integer.MIN_VALUE), 50);
    check(reqMinVals.difficulty() == 109 && reqMinVals.page() == 1 && reqMinVals.pageSize() == 50,
        "Integer.MIN_VALUE page and pageSize clamped safely");

    // Huge pageSize and Integer.MAX_VALUE page via queryPage and wire adapter
    ChaosTowerRankPage maxPage = L025ChaosTowerRankService.queryPage(
        dao, 4, 201, Integer.MAX_VALUE, Integer.MAX_VALUE);
    check(maxPage.totalRankCount() == 121 && maxPage.pageCount() == 2
        && maxPage.pageIndex() == 2 && maxPage.entries().size() == 21,
        "oversized page and pageSize clamped to last page of 100-item pages");

    byte[] clampedWire = encodeReply(
        dao, 201, L025ChaosTowerRankService.OP_CHAOS_TOP100,
        encodeInts(999, 1, 500_000));
    PacketReader clampedReader = new PacketReader(clampedWire);
    clampedReader.u16();
    clampedReader.u16();
    check(clampedReader.u32() == 100L, "wire oversized pageSize clamped to 100");
  }

  private static void verifySqliteRestartPersistence(Path dbPath) {
    try (Database reopened = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(reopened);
      ChaosTowerRankPage p4 = L025ChaosTowerRankService.queryPage(dao, 4, 201, 1, 100);
      ChaosTowerRankPage p109 = L025ChaosTowerRankService.queryPage(dao, 109, 201, 1, 100);
      ChaosTowerRankPage p1009 = L025ChaosTowerRankService.queryPage(dao, 1009, 201, 1, 100);
      check(p4.totalRankCount() == 121 && p4.myEntry() != null && p4.myEntry().rank() == 1,
          "reopened DB diff=4 persisted");
      check(p109.totalRankCount() == 3 && p109.myEntry() != null && p109.myEntry().rank() == 3
          && p109.myEntry().clearTimeMs() == 90_000L, "reopened DB diff=109 persisted");
      check(p1009.totalRankCount() == 1 && p1009.myEntry() != null
          && p1009.myEntry().clearFloor() == 18, "reopened DB diff=1009 persisted");

      byte[] myReopened =
          encodeReply(dao, 201, L025ChaosTowerRankService.OP_CHAOS_MY, encodeInts(109));
      PacketReader reader = new PacketReader(myReopened);
      reader.u16();
      reader.u16();
      check(reader.u32() == 1L, "reopened 0x86CA count == 1");
      reader.u16();
      reader.u16();
      check(reader.u32() == 3L && reader.u64() == 201L, "reopened 0x86CA rank & charId exact");
    }
  }

  private static void verifyReadOnlySnapshotDatabase(Path dbPath) {
    try (Database roDb = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA)) {
      P12WaveStateDao dao = new P12WaveStateDao(roDb);
      ChaosTowerRankPage page = L025ChaosTowerRankService.queryPage(dao, 109, 201, 1, 10);
      check(page.totalRankCount() == 3 && page.pageCount() == 1 && page.pageIndex() == 1
          && page.entries().size() == 3 && page.myEntry() != null && page.myEntry().rank() == 3,
          "readOnlySnapshot queryPage returns consistent page");
      ChaosTowerRankEntry mine = L025ChaosTowerRankService.queryMyRank(dao, 109, 201);
      check(mine != null && mine.rank() == 3 && "Runner".equals(mine.playerName()),
          "readOnlySnapshot queryMyRank exact");
    }
  }

  private static void verifyRecordClearFromCharacterAtomic(Path tempDir) throws Exception {
    Path charDbPath = tempDir.resolve("l025_char_profile.db");
    try (Database db = new Database(charDbPath.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE game_character ("
                + "id INTEGER PRIMARY KEY, "
                + "name TEXT NOT NULL, "
                + "class_id INTEGER NOT NULL DEFAULT 0, "
                + "level INTEGER NOT NULL DEFAULT 1)");
        st.execute(
            "INSERT INTO game_character (id, name, class_id, level) VALUES "
                + "(301, 'ShadowBlade', 7, 70), "
                + "(302, 'FrostMage', 4, 68)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);

      check(L025ChaosTowerRankService.recordClearFromCharacterAtomic(
          dao, 4, 301, 50, 20, 9500, 42_000L, 22_000L), "char 301 diff=4 recorded from game_character");
      check(L025ChaosTowerRankService.recordClearFromCharacterAtomic(
          dao, 109, 301, 50, 20, 8800, 55_000L, 19_000L), "char 301 diff=109 recorded from game_character");
      check(L025ChaosTowerRankService.recordClearFromCharacterAtomic(
          dao, 1009, 302, 50, 20, 9900, 61_000L, 25_000L), "char 302 diff=1009 recorded from game_character");

      // Worse score for char 301 in diff=4 must not overwrite
      check(!L025ChaosTowerRankService.recordClearFromCharacterAtomic(
          dao, 4, 301, 50, 20, 9000, 30_000L, 30_000L), "char 301 worse score rejected");
      // Better score for char 301 in diff=4 must overwrite
      check(L025ChaosTowerRankService.recordClearFromCharacterAtomic(
          dao, 4, 301, 50, 20, 9800, 41_000L, 24_000L), "char 301 better score accepted");

      ChaosTowerRankEntry e4 = L025ChaosTowerRankService.queryMyRank(dao, 4, 301);
      ChaosTowerRankEntry e109 = L025ChaosTowerRankService.queryMyRank(dao, 109, 301);
      ChaosTowerRankEntry e1009 = L025ChaosTowerRankService.queryMyRank(dao, 1009, 302);
      check(e4 != null && "ShadowBlade".equals(e4.playerName()) && e4.classType() == 7
          && e4.level() == 70 && e4.clearFloor() == 20 && e4.scorePoint() == 9800,
          "char 301 diff=4 profile loaded from game_character");
      check(e109 != null && "ShadowBlade".equals(e109.playerName()) && e109.classType() == 7
          && e109.level() == 70 && e109.scorePoint() == 8800,
          "char 301 diff=109 isolated from diff=4");
      check(e1009 != null && "FrostMage".equals(e1009.playerName()) && e1009.classType() == 4
          && e1009.level() == 68 && e1009.clearFloor() == 20,
          "char 302 diff=1009 profile loaded from game_character");
      check(L025ChaosTowerRankService.queryMyRank(dao, 1009, 301) == null,
          "char 301 absent in diff=1009");

      // Invalid difficulty / sub-second time rejected
      check(!L025ChaosTowerRankService.recordClearFromCharacterAtomic(
          dao, 1, 301, 70, 20, 5000, 20_000L, 1000L), "invalid diff=1 rejected");
      check(!L025ChaosTowerRankService.recordClearFromCharacterAtomic(
          dao, 4, 301, 70, 20, 5000, 999L, 1000L), "sub-second clearTimeMs rejected");
    }

    // Minimal test DB with reduced game_character columns (no class_id / level columns)
    Path minimalDbPath = tempDir.resolve("l025_minimal_char.db");
    try (Database db = new Database(minimalDbPath.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT NOT NULL)");
        st.execute("INSERT INTO game_character (id, name) VALUES (401, 'MinimalHero')");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      check(L025ChaosTowerRankService.recordClearFromCharacterAtomic(
          dao, 4, 401, 65, 20, 7777, 35_000L, 15_000L), "minimal game_character fallback accepted");
      ChaosTowerRankEntry entry = L025ChaosTowerRankService.queryMyRank(dao, 4, 401);
      check(entry != null && "MinimalHero".equals(entry.playerName()) && entry.classType() == 0
          && entry.level() == 65 && entry.clearFloor() == 20,
          "minimal game_character name + fallbackLevel applied");
    }
  }

  private static void verifyBatchEngineConcurrentSnapshotConsistency(Path tempDir)
      throws Exception {
    Path batchDbPath = tempDir.resolve("l025_batch_concurrent.db");
    try (Database db = new Database(batchDbPath.toString());
        SqliteWriteBatchEngine batchEngine = new SqliteWriteBatchEngine(db, 10, 4)) {
      P12WaveStateDao dao = new P12WaveStateDao(db, batchEngine);
      check(dao.usesBatchEngine(), "P12WaveStateDao bound to SqliteWriteBatchEngine");

      // Seed initial records so pagination has multiple pages from the start
      for (int i = 1; i <= 25; i++) {
        check(L025ChaosTowerRankService.recordClearAtomic(
            dao, 4, 5000 + i, "Seed_" + i, i % 6, 70, 20, 5000 + i * 10, 40_000L + i * 100L, 8000L),
            "batch seed " + i);
      }

      AtomicBoolean stop = new AtomicBoolean(false);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      CountDownLatch startLatch = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(4);
      List<Future<?>> futures = new ArrayList<>();
      try {
        // 2 writer threads continuously inserting/updating records via batchEngine
        for (int w = 0; w < 2; w++) {
          final int writerId = w;
          futures.add(pool.submit(() -> {
            try {
              startLatch.await();
              for (int i = 1; i <= 60 && !stop.get(); i++) {
                int cid = 6000 + writerId * 1000 + i;
                L025ChaosTowerRankService.recordClearAtomic(
                    dao, 4, cid, "W" + writerId + "_" + i, (i % 5) + 1, 70, 20,
                    6000 + i * 15, 35_000L + (i % 20) * 100L, 12_000L + i);
              }
            } catch (Throwable t) {
              failure.compareAndSet(null, t);
              stop.set(true);
            }
          }));
        }

        // 2 reader threads continuously querying pages & self rank under snapshot isolation
        for (int r = 0; r < 2; r++) {
          final int readerId = r;
          futures.add(pool.submit(() -> {
            try {
              startLatch.await();
              int pageSize = 10;
              for (int iter = 0; iter < 80 && !stop.get(); iter++) {
                int reqPage = (iter % 5) + 1;
                int selfCid = 5001 + (iter % 25);
                ChaosTowerRankPage page =
                    L025ChaosTowerRankService.queryPage(dao, 4, selfCid, reqPage, pageSize);
                if (page.totalRankCount() <= 0) {
                  throw new AssertionError("Expected non-empty snapshot page");
                }
                int expectedPages = (page.totalRankCount() + pageSize - 1) / pageSize;
                if (page.pageCount() != expectedPages) {
                  throw new AssertionError(
                      "Snapshot pageCount mismatch: " + page.pageCount() + " vs " + expectedPages);
                }
                if (page.pageIndex() < 1 || page.pageIndex() > page.pageCount()) {
                  throw new AssertionError("Snapshot pageIndex out of bounds: " + page.pageIndex());
                }
                int expectedEntries = page.pageIndex() < page.pageCount()
                    ? pageSize
                    : page.totalRankCount() - (page.pageIndex() - 1) * pageSize;
                if (page.entries().size() != expectedEntries) {
                  throw new AssertionError(
                      "Snapshot entries size mismatch: " + page.entries().size()
                          + " vs " + expectedEntries + " (reader=" + readerId + ")");
                }
                if (page.myEntry() == null
                    || page.myEntry().rank() < 1
                    || page.myEntry().rank() > page.totalRankCount()) {
                  throw new AssertionError("Snapshot myEntry rank inconsistent: " + page.myEntry());
                }
              }
            } catch (Throwable t) {
              failure.compareAndSet(null, t);
              stop.set(true);
            }
          }));
        }

        startLatch.countDown();
        for (Future<?> f : futures) {
          f.get();
        }
      } finally {
        stop.set(true);
        pool.shutdownNow();
      }

      check(failure.get() == null,
          "concurrent batchEngine snapshot queries had no errors: " + failure.get());
      dao.flush();
      ChaosTowerRankPage finalPage = L025ChaosTowerRankService.queryPage(dao, 4, 5001, 1, 100);
      check(finalPage.totalRankCount() == 145 && finalPage.pageCount() == 2,
          "batchEngine final row count exact: " + finalPage.totalRankCount());
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l025-chaos-tower-rank-");
    Path dbPath = tempDir.resolve("l025_rank.db");
    try {
      try (Database db = new Database(dbPath.toString())) {
        P12WaveStateDao dao = new P12WaveStateDao(db);
        verifyEmptyDatabaseReadOnly(db, dao);
        verifyAntiCheatRejections(dao);
        verifyBetterOverwriteSemantics(dao);
        verifyDifficultyIsolationAndWire(dao);
        verifyMalformedPayloadAndPaginationClamping(dao);
      }
      verifySqliteRestartPersistence(dbPath);
      verifyReadOnlySnapshotDatabase(dbPath);
      verifyRecordClearFromCharacterAtomic(tempDir);
      verifyBatchEngineConcurrentSnapshotConsistency(tempDir);
      System.out.println(
          "{\"l025ChaosTowerRankAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      try (var stream = Files.walk(tempDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
          try {
            Files.deleteIfExists(path);
          } catch (Exception ignored) {
            // Cleanup best-effort for temp test directory
          }
        });
      }
    }
  }
}
