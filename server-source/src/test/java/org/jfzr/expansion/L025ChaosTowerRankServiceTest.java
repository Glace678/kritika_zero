// 【模块职责】验证 L025ChaosTowerRankService 分难度隔离、优胜覆盖、防伪拦截、畸形分页裁剪与重启持久化。
// 【上游入口与下游输出】在独立临时 SQLite 库中直接调用 L025ChaosTowerRankService 并校对 0x5E0B/0x86CA 线格式回包。
// 【线程模型与不变量】单 JVM 隔离临时目录，测试结束删除临时库，不修改生产数据或既有回归行为。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L025 排行榜逻辑后运行本测试与 StageRankingHardeningRegression。

package org.jfzr.expansion;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l025.L025ChaosTowerRankService;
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
