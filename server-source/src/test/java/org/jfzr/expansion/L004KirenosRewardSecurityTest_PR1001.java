/* 【模块职责】验证奇雷诺斯领奖并发幂等、跨重启防重放、篡改拦截、跨榜/封禁守卫及多赛季追溯闭环。
 * 【上游入口与下游输出】直接驱动 org.jfzr.expansion.l004 服务与真实临时 SQLite 库，校验金币/背包/账本与 0x08EA。
 * 【线程模型与不变量】包含 16 线程并发压测与跨 Database 重开测试；零触碰生产库，退出前清理临时文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L004 任意类后必须全量运行本测试并确保 0 失败。
 */

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.expansion.l004.L004KirenosRewardLedgerStore_PR1001;
import org.jfzr.expansion.l004.L004KirenosRewardService_PR1001;
import org.jfzr.expansion.l004.L004KirenosRewardService_PR1001.ClaimOutcome;
import org.jfzr.expansion.l004.L004KirenosTierTable_PR1001;
import org.jfzr.expansion.l004.L004KirenosTierTable_PR1001.RewardItem;
import org.jfzr.expansion.l004.L004KirenosTierTable_PR1001.TierSpec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;

/** Security and functional acceptance suite for L004 Kirenos reward ledger and settlement. */
public final class L004KirenosRewardSecurityTest_PR1001 {
  private static int assertions;

  private L004KirenosRewardSecurityTest_PR1001() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l004-kirenos-security-");
    Path dbPath = dir.resolve("kirenos_l004.db");
    try {
      try (Database db = new Database(dbPath.toString())) {
        seedBaseSchema(db);
        verifyTierTableInvariants();
        verifyConcurrency16Threads(db);
      }
      verifyCrossRestartReplay(dbPath);
      try (Database db = new Database(dbPath.toString())) {
        verifyTamperedSeasonAndClassRejected(db);
        verifyIneligibleBannedDeletedGlobalRejected(db);
        verifyLegacyClaimCrossCheck(db);
        verifyMultiSeasonChronologicalScanAndSync(db);
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir.resolve("kirenos_l004.db-wal"));
      Files.deleteIfExists(dir.resolve("kirenos_l004.db-shm"));
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: L004KirenosRewardSecurityTest_PR1001 assertions=" + assertions);
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L004KirenosRewardSecurityTest_PR1001 failed: " + message);
    }
  }

  private static void seedBaseSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE account("
              + "id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
              + "class_id INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL DEFAULT 0, "
              + "delete_at TEXT, level INTEGER NOT NULL DEFAULT 70)");
      st.execute(
          "CREATE TABLE rank_dps_record("
              + "character_id INTEGER NOT NULL, player_name TEXT NOT NULL DEFAULT '', "
              + "class_type INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 70, "
              + "stage_group_id TEXT NOT NULL DEFAULT 'GLOBAL', guild_name TEXT NOT NULL DEFAULT '', "
              + "dps INTEGER NOT NULL DEFAULT 0, clear_time_ms INTEGER NOT NULL DEFAULT 0, "
              + "is_overcome INTEGER NOT NULL DEFAULT 0, season_key TEXT NOT NULL DEFAULT 'CURRENT', "
              + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, stage_group_id, season_key))");
      st.execute("CREATE TABLE character_inventory_expansion(character_id INT, paid_expand_level INT)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
              + "MaxStackCount INT, MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, "
              + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
              + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, "
              + "option_choice TEXT, UNIQUE(character_id, tab, slot_index))");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      seedTierCatalogItems(st);
    }
  }

  private static void seedTierCatalogItems(Statement st) throws Exception {
    int rowId = 1000;
    for (TierSpec tier : L004KirenosTierTable_PR1001.allTiers()) {
      for (RewardItem item : tier.items()) {
        rowId++;
        st.execute(
            "INSERT INTO ItemInfo VALUES("
                + rowId
                + ", '"
                + item.itemId()
                + "', 'CONSUME_TAB', 99, 0, 'LEGEND', 0.0)");
      }
    }
  }

  private static void verifyTierTableInvariants() {
    check(L004KirenosTierTable_PR1001.resolve(1, 100_000L).isPresent(), "rank 1 eligible");
    check(L004KirenosTierTable_PR1001.resolve(1, 0L).isEmpty(), "dps=0 rejected");
    check(L004KirenosTierTable_PR1001.resolve(0, 100_000L).isEmpty(), "rank=0 rejected");
    check(L004KirenosTierTable_PR1001.resolve(101, 100_000L).isEmpty(), "rank=101 rejected (no fallback)");
    check(L004KirenosTierTable_PR1001.resolve(50, 50_000L).get().knightsLevel() == 2, "rank 50 silver lv2");
    check(L004KirenosTierTable_PR1001.resolve(51, 50_000L).get().knightsLevel() == 1, "rank 51 bronze lv1");
  }

  private static void verifyConcurrency16Threads(Database db) throws Exception {
    exec(db, "INSERT INTO account VALUES(101, 'concur_user', 0)");
    exec(db, "INSERT INTO game_character(id,account_id,name,class_id,gold,delete_at) VALUES(1001, 101, 'ConcurKnight', 1, 1000, NULL)");
    exec(
        db,
        "INSERT INTO rank_dps_record VALUES"
            + "(1001, 'ConcurKnight', 1, 70, 'KIRENOS', 'Dawn', 950000, 15000, 1, 'S2026_C1', 1000)");

    L004KirenosRewardService_PR1001 service = new L004KirenosRewardService_PR1001(db);
    byte[] req = L004KirenosRewardService_PR1001.encodeRequest("S2026_C1", 1);
    int threads = 16;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch go = new CountDownLatch(1);
    AtomicInteger okCount = new AtomicInteger();
    AtomicInteger dupCount = new AtomicInteger();
    List<Packet> emitted = Collections.synchronizedList(new ArrayList<>());

    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<?>> futures = new ArrayList<>(threads);
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  awaitLatch(go);
                  ClaimOutcome out = service.claimReward(1001L, req, emitted::add);
                  if (out.resultCode() == L004KirenosRewardService_PR1001.RESULT_OK) {
                    okCount.incrementAndGet();
                  } else if (out.resultCode() == L004KirenosRewardService_PR1001.RESULT_ALREADY_CLAIMED) {
                    dupCount.incrementAndGet();
                  }
                }));
      }
      ready.await();
      go.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }

    check(okCount.get() == 1, "16-thread 0x2359 flood succeeds strictly once, got=" + okCount.get());
    check(dupCount.get() == 15, "15 concurrent replays return RESULT_ALREADY_CLAIMED");
    check(emitted.size() == 1, "0x08EA pushed strictly once under 16-thread contention");
    verifySyncPacket(emitted.get(0), 5L);
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=1001") == 501_000L,
        "gold credited once (+500000)");
    check(
        queryLong(
                db,
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                    + "WHERE character_id=1001 AND item_id='CN_Reward_Box_Kirenos_01_Bind'")
            == 1L,
        "gold tier box physically granted once");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM l004_kirenos_reward_ledger "
                    + "WHERE character_id=1001 AND season_key='S2026_C1'")
            == 1L,
        "ledger persisted single row");
  }

  private static void verifyCrossRestartReplay(Path dbPath) throws Exception {
    try (Database reopenedDb = new Database(dbPath.toString())) {
      L004KirenosRewardService_PR1001 freshService = new L004KirenosRewardService_PR1001(reopenedDb);
      List<Packet> sink = new ArrayList<>();
      ClaimOutcome replayExplicit =
          freshService.claimReward(
              1001L, L004KirenosRewardService_PR1001.encodeRequest("S2026_C1", 1), sink::add);
      ClaimOutcome replayScan = freshService.claimReward(1001L, new byte[0], sink::add);
      check(
          replayExplicit.resultCode() == L004KirenosRewardService_PR1001.RESULT_ALREADY_CLAIMED,
          "cross-restart explicit replay blocked");
      check(
          replayScan.resultCode() == L004KirenosRewardService_PR1001.RESULT_ALREADY_CLAIMED,
          "cross-restart empty-season scan replay blocked");
      check(sink.isEmpty(), "cross-restart replay emits no 0x08EA");
      check(
          queryLong(reopenedDb, "SELECT gold FROM game_character WHERE id=1001") == 501_000L,
          "cross-restart replay does not re-credit gold");
    }
  }

  private static void verifyTamperedSeasonAndClassRejected(Database db) throws Exception {
    exec(db, "INSERT INTO account VALUES(102, 'tamper_user', 0)");
    exec(db, "INSERT INTO game_character(id,account_id,name,class_id,gold,delete_at) VALUES(1002, 102, 'TamperKnight', 3, 2000, NULL)");
    exec(
        db,
        "INSERT INTO rank_dps_record VALUES"
            + "(1002, 'TamperKnight', 3, 70, 'KIRENOS', 'Dawn', 700000, 18000, 1, 'S2026_T1', 2000),"
            + "(1002, 'TamperKnight', 3, 70, 'KIRENOS', 'Dawn', 800000, 17000, 1, 'CURRENT', 3000)");

    L004KirenosRewardService_PR1001 service = new L004KirenosRewardService_PR1001(db);
    List<Packet> sink = new ArrayList<>();

    ClaimOutcome currentSeason =
        service.claimReward(1002L, L004KirenosRewardService_PR1001.encodeRequest("CURRENT", 3), sink::add);
    check(
        currentSeason.resultCode() == L004KirenosRewardService_PR1001.RESULT_INVALID_SEASON,
        "CURRENT season rejected");

    ClaimOutcome badSeasonChars =
        service.claimReward(
            1002L, L004KirenosRewardService_PR1001.encodeRequest("../S2026_T1", 3), sink::add);
    check(
        badSeasonChars.resultCode() == L004KirenosRewardService_PR1001.RESULT_INVALID_SEASON,
        "path-traversal season rejected");

    ClaimOutcome malformedPayload = service.claimReward(1002L, new byte[] {0x05, 0x00, 0x41}, sink::add);
    check(
        malformedPayload.resultCode() == L004KirenosRewardService_PR1001.RESULT_INVALID_SEASON,
        "truncated malformed payload rejected");

    ClaimOutcome spoofedClass =
        service.claimReward(1002L, L004KirenosRewardService_PR1001.encodeRequest("S2026_T1", 99), sink::add);
    check(
        spoofedClass.resultCode() == L004KirenosRewardService_PR1001.RESULT_CLASS_MISMATCH,
        "tampered class enum rejected");

    ClaimOutcome validClaim =
        service.claimReward(1002L, L004KirenosRewardService_PR1001.encodeRequest("S2026_T1", 3), sink::add);
    check(validClaim.succeeded(), "legitimate class claim succeeds");
    check(sink.size() == 1, "legitimate claim emits 0x08EA once");

    ClaimOutcome crossClassReplay =
        service.claimReward(1002L, L004KirenosRewardService_PR1001.encodeRequest("S2026_T1", 4), sink::add);
    check(
        crossClassReplay.resultCode() == L004KirenosRewardService_PR1001.RESULT_CLASS_MISMATCH,
        "cross-class replay rejected");
    check(
        queryLong(db, "SELECT COUNT(*) FROM l004_kirenos_reward_ledger WHERE character_id=1002")
            == 1L,
        "tamper attempts wrote no extra ledger rows");
  }

  private static void verifyIneligibleBannedDeletedGlobalRejected(Database db) throws Exception {
    exec(
        db,
        "INSERT INTO account VALUES"
            + "(201, 'global_only', 0),"
            + "(202, 'zero_dps', 0),"
            + "(203, 'banned_acc', 1),"
            + "(204, 'deleted_acc', 0),"
            + "(205, 'rank101_acc', 0)");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,name,class_id,gold,delete_at) VALUES"
            + "(2001, 201, 'GlobalOnly', 1, 0, NULL),"
            + "(2002, 202, 'ZeroDps', 1, 0, NULL),"
            + "(2003, 203, 'BannedChar', 1, 0, NULL),"
            + "(2004, 204, 'DeletedChar', 1, 0, '2026-01-01T00:00:00Z'),"
            + "(2005, 205, 'Rank101Char', 1, 0, NULL)");
    exec(
        db,
        "INSERT INTO rank_dps_record VALUES"
            + "(2001, 'GlobalOnly', 1, 70, 'GLOBAL', '', 9999999, 10000, 1, 'S2026_G1', 1000),"
            + "(2002, 'ZeroDps', 1, 70, 'KIRENOS', '', 0, 10000, 1, 'S2026_G1', 1000),"
            + "(2003, 'BannedChar', 1, 70, 'KIRENOS', '', 888888, 10000, 1, 'S2026_G1', 1000),"
            + "(2004, 'DeletedChar', 1, 70, 'KIRENOS', '', 777777, 10000, 1, 'S2026_G1', 1000)");
    seedTop100AheadOf(db, "S2026_R101", 2005L);

    L004KirenosRewardService_PR1001 service = new L004KirenosRewardService_PR1001(db);
    List<Packet> sink = new ArrayList<>();

    check(
        service.claimReward(2001L, new byte[0], sink::add).resultCode()
            == L004KirenosRewardService_PR1001.RESULT_NOT_ELIGIBLE,
        "GLOBAL-only record strictly blocked");
    check(
        service.claimReward(2002L, new byte[0], sink::add).resultCode()
            == L004KirenosRewardService_PR1001.RESULT_NOT_ELIGIBLE,
        "zero DPS KIRENOS record strictly blocked");
    check(
        service.claimReward(2003L, new byte[0], sink::add).resultCode()
            == L004KirenosRewardService_PR1001.RESULT_INVALID_CHARACTER,
        "banned account strictly blocked");
    check(
        service.claimReward(2004L, new byte[0], sink::add).resultCode()
            == L004KirenosRewardService_PR1001.RESULT_INVALID_CHARACTER,
        "deleted character strictly blocked");
    check(
        service.claimReward(2005L, new byte[0], sink::add).resultCode()
            == L004KirenosRewardService_PR1001.RESULT_NOT_ELIGIBLE,
        "rank 101 strictly blocked without consolation tier");
    check(sink.isEmpty(), "ineligible attempts emit zero 0x08EA packets");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM l004_kirenos_reward_ledger WHERE character_id IN (2001,2002,2003,2004,2005)")
            == 0L,
        "ineligible attempts write zero ledger rows");
  }

  private static void verifyLegacyClaimCrossCheck(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS rank_kirenos_reward_claim("
            + "season_key TEXT NOT NULL, character_id INTEGER NOT NULL, "
            + "claimed_rank INTEGER NOT NULL, claimed_at INTEGER NOT NULL, "
            + "PRIMARY KEY (season_key, character_id))");
    exec(db, "INSERT INTO account VALUES(206, 'legacy_user', 0)");
    exec(db, "INSERT INTO game_character(id,account_id,name,class_id,gold,delete_at) VALUES(2006, 206, 'LegacyChar', 1, 0, NULL)");
    exec(
        db,
        "INSERT INTO rank_dps_record VALUES"
            + "(2006, 'LegacyChar', 1, 70, 'KIRENOS', '', 500000, 15000, 1, 'S2025_OLD', 500)");
    exec(db, "INSERT INTO rank_kirenos_reward_claim VALUES('S2025_OLD', 2006, 1, 600)");

    L004KirenosRewardService_PR1001 service = new L004KirenosRewardService_PR1001(db);
    ClaimOutcome blocked = service.claimReward(2006L, new byte[0], null);
    check(
        blocked.resultCode() == L004KirenosRewardService_PR1001.RESULT_ALREADY_CLAIMED,
        "legacy rank_kirenos_reward_claim cross-check blocks double claim");
  }

  private static void verifyMultiSeasonChronologicalScanAndSync(Database db) throws Exception {
    exec(db, "INSERT INTO account VALUES(301, 'multi_user', 0)");
    exec(db, "INSERT INTO game_character(id,account_id,name,class_id,gold,delete_at) VALUES(3001, 301, 'MultiKnight', 2, 0, NULL)");
    exec(
        db,
        "INSERT INTO rank_dps_record VALUES"
            + "(3001, 'MultiKnight', 2, 70, 'KIRENOS', '', 900000, 10000, 1, 'S2026_W1', 1000),"
            + "(3002, 'RivalA', 2, 70, 'KIRENOS', '', 990000, 10000, 1, 'S2026_W2', 2000),"
            + "(3001, 'MultiKnight', 2, 70, 'KIRENOS', '', 850000, 10000, 1, 'S2026_W2', 2000),"
            + "(3002, 'RivalA', 2, 70, 'KIRENOS', '', 990000, 10000, 1, 'S2026_W3', 3000),"
            + "(3003, 'RivalB', 2, 70, 'KIRENOS', '', 950000, 10000, 1, 'S2026_W3', 3000),"
            + "(3001, 'MultiKnight', 2, 70, 'KIRENOS', '', 800000, 10000, 1, 'S2026_W3', 3000),"
            + "(3001, 'MultiKnight', 2, 70, 'KIRENOS', '', 999999, 10000, 1, 'CURRENT', 4000)");

    L004KirenosRewardService_PR1001 service = new L004KirenosRewardService_PR1001(db);
    List<Packet> sink = new ArrayList<>();

    ClaimOutcome c1 = service.claimReward(3001L, new byte[0], sink::add);
    ClaimOutcome c2 = service.claimReward(3001L, new byte[0], sink::add);
    ClaimOutcome c3 = service.claimReward(3001L, new byte[0], sink::add);
    ClaimOutcome c4 = service.claimReward(3001L, new byte[0], sink::add);

    check(c1.succeeded() && "S2026_W1".equals(c1.seasonKey()) && c1.rank() == 1 && c1.knightsLevel() == 5,
        "1st scan claims earliest season S2026_W1 rank=1 lv=5");
    check(c2.succeeded() && "S2026_W2".equals(c2.seasonKey()) && c2.rank() == 2 && c2.knightsLevel() == 4,
        "2nd scan claims S2026_W2 rank=2 lv=4");
    check(c3.succeeded() && "S2026_W3".equals(c3.seasonKey()) && c3.rank() == 3 && c3.knightsLevel() == 3,
        "3rd scan claims S2026_W3 rank=3 lv=3");
    check(c4.resultCode() == L004KirenosRewardService_PR1001.RESULT_ALREADY_CLAIMED,
        "4th scan returns ALREADY_CLAIMED and never claims CURRENT");

    check(sink.size() == 3, "each claimed season triggers 0x08EA sync");
    verifySyncPacket(sink.get(0), 5L);
    verifySyncPacket(sink.get(1), 4L);
    verifySyncPacket(sink.get(2), 3L);
    check(
        queryLong(db, "SELECT gold FROM game_character WHERE id=3001") == 1_000_000L,
        "cumulative gold across 3 seasons == 500k + 300k + 200k");
    try (Connection conn = db.open()) {
      check(
          L004KirenosRewardLedgerStore_PR1001.listClaims(conn, 3001L).size() == 3,
          "ledger recorded all 3 seasons");
    }
  }

  private static void seedTop100AheadOf(Database db, String seasonKey, long charId)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO rank_dps_record VALUES(?,?,1,70,'KIRENOS','',?,10000,1,?,1000)")) {
      for (int i = 1; i <= 100; i++) {
        ps.setLong(1, 50_000L + i);
        ps.setString(2, "Top" + i);
        ps.setLong(3, 1_000_000L - i);
        ps.setString(4, seasonKey);
        ps.addBatch();
      }
      ps.setLong(1, charId);
      ps.setString(2, "Rank101Char");
      ps.setLong(3, 100L);
      ps.setString(4, seasonKey);
      ps.addBatch();
      ps.executeBatch();
    }
  }

  private static void verifySyncPacket(Packet packet, long expectedKnightsLevel) {
    check(
        packet.opcode() == L004KirenosRewardService_PR1001.OP_S2C_SYNC_KIRENOS_KNIGHTS_INFO,
        "packet opcode is 0x08EA");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(
            L004KirenosRewardService_PR1001.OP_S2C_SYNC_KIRENOS_KNIGHTS_INFO, packet.body());
    Object lvObj = decoded.get("KirenosKnightsLevel");
    long actual = lvObj instanceof Number num ? num.longValue() : -1L;
    check(actual == expectedKnightsLevel, "0x08EA KirenosKnightsLevel==" + expectedKnightsLevel);
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Test thread interrupted", interrupted);
    }
  }
}
