// 【模块职责】红队安全与功能回归测试：验证 L004 奇雷诺斯领奖的并发幂等、跨重启拦截、防篡改与跨赛季追溯。
// 【上游入口与下游输出】直接驱动 L004KirenosRewardService 与独立临时 SQLite 库，校验真实背包/金币与 0x08EA 推送。
// 【线程模型与不变量】包含 16 线程并发门闩压测与重开 Database 模拟重启，所有临时库测试后清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 org.jfzr.expansion.l004 任意类后必须运行本测试确保全绿。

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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.expansion.l004.L004KirenosRewardLedgerStore;
import org.jfzr.expansion.l004.L004KirenosRewardLedgerStore.LedgerEntry;
import org.jfzr.expansion.l004.L004KirenosRewardService;
import org.jfzr.expansion.l004.L004KirenosRewardService.ClaimOutcome;
import org.jfzr.expansion.l004.L004KirenosTierTable;
import org.jfzr.expansion.l004.L004KirenosTierTable.GrantedItemReceipt;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;

public final class L004KirenosRewardSecurityTest {
  private static int assertions;

  private L004KirenosRewardSecurityTest() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l004-kirenos-sec-");
    Path dbPath = dir.resolve("l004_kirenos.db");
    try {
      verifyTierTableInvariants();
      verifyConcurrent16ThreadsAndRestartReplay(dbPath);
      verifyTamperingAndEligibilityGuards(dbPath);
      verifyMultiSeasonBackfillAndKnightsSync(dbPath);
      verifyCatalogMissingRollbackAndRetry(dbPath);
      verifyLegacyPendingItemReplayIdempotency(dbPath);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir.resolve("l004_kirenos.db-wal"));
      Files.deleteIfExists(dir.resolve("l004_kirenos.db-shm"));
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: L004KirenosRewardSecurityTest assertions=" + assertions);
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L004KirenosRewardSecurityTest failed: " + message);
    }
  }

  private static void verifyTierTableInvariants() {
    check(L004KirenosTierTable.resolve(1, 100_000L).get().knightsLevel() == 10, "rank 1 lv10");
    check(L004KirenosTierTable.resolve(2, 100_000L).get().knightsLevel() == 9, "rank 2 lv9");
    check(L004KirenosTierTable.resolve(3, 100_000L).get().knightsLevel() == 8, "rank 3 lv8");
    check(L004KirenosTierTable.resolve(50, 100_000L).get().knightsLevel() == 6, "rank 50 lv6");
    check(L004KirenosTierTable.resolve(51, 100_000L).get().knightsLevel() == 4, "rank 51 lv4");
    check(L004KirenosTierTable.resolve(1, 0L).isEmpty(), "dps=0 rejected");
    check(L004KirenosTierTable.resolve(0, 100_000L).isEmpty(), "rank=0 rejected");
    check(L004KirenosTierTable.resolve(101, 100_000L).isEmpty(), "rank=101 rejected");
    check(L004KirenosRewardService.supportsOpcode(0x2359), "supports canonical 0x2359");
    check(L004KirenosRewardService.supportsOpcode(0x9914), "supports legacy 0x9914");
    check(!L004KirenosRewardService.supportsOpcode(0x1234), "rejects unrelated opcode");
  }

  private static void verifyConcurrent16ThreadsAndRestartReplay(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      seedAccountAndCharacter(db, 1, "acc_hero", 0, 1001, "KnightHero", 1, 75, 10_000L, null);
      seedDpsRow(db, 1001, "KnightHero", 1, "KIRENOS", 950_000L, 12_000L, "S2026_C1", 1000L);
      seedDpsRow(db, 1002, "KnightRunner", 2, "KIRENOS", 800_000L, 15_000L, "S2026_C1", 1000L);

      L004KirenosRewardService service = new L004KirenosRewardService(db);
      byte[] reqBody = L004KirenosRewardService.encodeRequest("S2026_C1", 1);

      int threads = 16;
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      CountDownLatch ready = new CountDownLatch(threads);
      CountDownLatch start = new CountDownLatch(1);
      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger dupCount = new AtomicInteger();
      List<Packet> allPackets = Collections.synchronizedList(new ArrayList<>());
      List<Future<?>> futures = new ArrayList<>(threads);
      try {
        for (int i = 0; i < threads; i++) {
          futures.add(pool.submit(() -> {
            ready.countDown();
            try {
              start.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              return;
            }
            ClaimOutcome res = service.handleReceiveReward(1001, reqBody, allPackets::add);
            if (res.resultCode() == L004KirenosRewardService.RESULT_OK) {
              okCount.incrementAndGet();
            } else if (res.resultCode() == L004KirenosRewardService.RESULT_ALREADY_CLAIMED) {
              dupCount.incrementAndGet();
            } else {
              throw new AssertionError("Unexpected concurrent resultCode=" + res.resultCode());
            }
          }));
        }
        check(ready.await(5, TimeUnit.SECONDS), "all 16 worker threads ready");
        start.countDown();
        for (Future<?> f : futures) {
          f.get(15, TimeUnit.SECONDS);
        }
      } finally {
        pool.shutdownNow();
      }

      check(okCount.get() == 1, "16-thread race succeeds exactly once, got " + okCount.get());
      check(dupCount.get() == 15, "16-thread race rejects 15 duplicates, got " + dupCount.get());
      check(scalarLong(db, "SELECT COUNT(*) FROM l004_kirenos_reward_ledger WHERE character_id=1001")
          == 1L, "ledger persisted single row");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=1001") == 510_000L,
          "gold credited exactly once (+500000)");
      check(scalarLong(db,
          "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
              + "WHERE character_id=1001 AND item_id='CN_Reward_Box_Kirenos_01_Bind'") == 1L,
          "rank1 reward box delivered once");
      check(scalarLong(db,
          "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
              + "WHERE character_id=1001 AND item_id='CN_Emblem_Kirenos_01_Bind'") == 1L,
          "rank1 emblem delivered once");

      List<Packet> syncPackets = filterByOpcode(
          allPackets, L004KirenosRewardService.OP_S2C_SYNC_KIRENOS_KNIGHTS_INFO);
      check(syncPackets.size() == 1, "0x08EA pushed exactly once during 16-thread race");
      Map<String, Object> decodedSync = P12BinaryWireCodec.decodeS2c(
          L004KirenosRewardService.OP_S2C_SYNC_KIRENOS_KNIGHTS_INFO, syncPackets.get(0).body());
      check(((Number) decodedSync.get("KirenosKnightsLevel")).intValue() == 10,
          "0x08EA carries KirenosKnightsLevel=10 for GOLD_KNIGHTS");
    }

    // 模拟服务重启：重新打开 Database 并新建 Service 实例重放 0x2359
    try (Database restartedDb = new Database(dbPath.toString())) {
      L004KirenosRewardService restartedService = new L004KirenosRewardService(restartedDb);
      List<Packet> replayPackets = new ArrayList<>();
      byte[] replayBody = L004KirenosRewardService.encodeRequest("S2026_C1", 1);
      ClaimOutcome replay = restartedService.handleReceiveReward(1001, replayBody, replayPackets::add);
      check(replay.resultCode() == L004KirenosRewardService.RESULT_ALREADY_CLAIMED,
          "post-restart replay rejected with RESULT_ALREADY_CLAIMED");
      check(filterByOpcode(replayPackets,
          L004KirenosRewardService.OP_S2C_SYNC_KIRENOS_KNIGHTS_INFO).isEmpty(),
          "post-restart replay emits no 0x08EA");
      check(scalarLong(restartedDb, "SELECT gold FROM game_character WHERE id=1001") == 510_000L,
          "post-restart replay does not mutate gold");
    }
  }

  private static void verifyTamperingAndEligibilityGuards(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      L004KirenosRewardService service = new L004KirenosRewardService(db);

      // 角色 2001：正常活跃角色，仅拥有 GLOBAL 榜高分（无 KIRENOS 榜记录）
      seedAccountAndCharacter(db, 2, "acc_global", 0, 2001, "GlobalOnly", 3, 75, 1_000L, null);
      seedDpsRow(db, 2001, "GlobalOnly", 3, "GLOBAL", 9_999_999L, 5_000L, "S2026_G1", 2000L);

      // 角色 2002：KIRENOS 榜零积分
      seedAccountAndCharacter(db, 3, "acc_zero", 0, 2002, "ZeroDps", 3, 75, 1_000L, null);
      seedDpsRow(db, 2002, "ZeroDps", 3, "KIRENOS", 0L, 0L, "S2026_G1", 2000L);

      // 角色 2003：封禁账号但拥有 KIRENOS 榜第一
      seedAccountAndCharacter(db, 4, "acc_banned", 1, 2003, "BannedKing", 2, 75, 1_000L, null);
      seedDpsRow(db, 2003, "BannedKing", 2, "KIRENOS", 888_888L, 10_000L, "S2026_G1", 2000L);

      // 角色 2004：已软删除角色但拥有 KIRENOS 榜第二
      seedAccountAndCharacter(
          db, 5, "acc_deleted", 0, 2004, "DeletedHero", 2, 75, 1_000L, "2026-12-01 00:00:00");
      seedDpsRow(db, 2004, "DeletedHero", 2, "KIRENOS", 777_777L, 10_000L, "S2026_G1", 2000L);

      // 角色 2005：合法参战角色，测试参数篡改 + 存量旧表已领交叉核验
      seedAccountAndCharacter(db, 6, "acc_tamper", 0, 2005, "TamperTest", 4, 75, 1_000L, null);
      seedDpsRow(db, 2005, "TamperTest", 4, "KIRENOS", 555_555L, 12_000L, "S2026_G1", 2000L);
      seedDpsRow(db, 2005, "TamperTest", 4, "KIRENOS", 555_555L, 12_000L, "S2026_LEGACY", 1500L);
      seedLegacyClaim(db, "S2026_LEGACY", 2005, 1);

      // 1) GLOBAL 榜跨榜泄露拦截
      List<Packet> sink = new ArrayList<>();
      ClaimOutcome globalRes = service.handleReceiveReward(
          2001, L004KirenosRewardService.encodeRequest("S2026_G1", 3), sink::add);
      check(globalRes.resultCode() == L004KirenosRewardService.RESULT_INELIGIBLE,
          "GLOBAL-only record rejected");

      // 2) 零积分拦截
      ClaimOutcome zeroRes = service.handleReceiveReward(
          2002, L004KirenosRewardService.encodeRequest("S2026_G1", 3), sink::add);
      check(zeroRes.resultCode() == L004KirenosRewardService.RESULT_INELIGIBLE,
          "zero DPS record rejected");

      // 3) 封禁账号拦截
      ClaimOutcome bannedRes = service.handleReceiveReward(
          2003, L004KirenosRewardService.encodeRequest("S2026_G1", 2), sink::add);
      check(bannedRes.resultCode() == L004KirenosRewardService.RESULT_ACCOUNT_RESTRICTED,
          "banned account rejected");

      // 4) 已软删除角色拦截
      ClaimOutcome deletedRes = service.handleReceiveReward(
          2004, L004KirenosRewardService.encodeRequest("S2026_G1", 2), sink::add);
      check(deletedRes.resultCode() == L004KirenosRewardService.RESULT_ACCOUNT_RESTRICTED,
          "soft-deleted character rejected");

      // 5) 篡改赛季号拦截（CURRENT 与非法注入字符）
      ClaimOutcome curSeason = service.handleReceiveReward(
          2005, L004KirenosRewardService.encodeRequest("CURRENT", 4), sink::add);
      check(curSeason.resultCode() == L004KirenosRewardService.RESULT_INVALID_SEASON,
          "CURRENT season rejected");
      ClaimOutcome badSeason = service.handleReceiveReward(
          2005, L004KirenosRewardService.encodeRequest("S2026;DROP TABLE", 4), sink::add);
      check(badSeason.resultCode() == L004KirenosRewardService.RESULT_INVALID_SEASON,
          "malicious season string rejected");
      ClaimOutcome malformed = service.handleReceiveReward(
          2005, new byte[] {0x05, 0x00, 0x41}, sink::add);
      check(malformed.resultCode() == L004KirenosRewardService.RESULT_INVALID_REQUEST,
          "truncated malformed payload rejected");
      ClaimOutcome badOpcode = service.handleReceiveReward(
          0x1234, 2005, new byte[0], sink::add);
      check(badOpcode.resultCode() == L004KirenosRewardService.RESULT_INVALID_REQUEST,
          "unsupported opcode rejected");

      // 6) 篡改职业枚举拦截（真实职业=4，攻击者伪造=7）
      ClaimOutcome badClass = service.handleReceiveReward(
          2005, L004KirenosRewardService.encodeRequest("S2026_G1", 7), sink::add);
      check(badClass.resultCode() == L004KirenosRewardService.RESULT_CLASS_MISMATCH,
          "spoofed classType rejected");

      // 7) 存量旧表 rank_kirenos_reward_claim 只读交叉核验拦截
      ClaimOutcome legacyDup = service.handleReceiveReward(
          2005, L004KirenosRewardService.encodeRequest("S2026_LEGACY", 4), sink::add);
      check(legacyDup.resultCode() == L004KirenosRewardService.RESULT_ALREADY_CLAIMED,
          "legacy rank_kirenos_reward_claim cross-check blocks duplicate");

      // 8) 超 100 名（第 101 名）严禁发保底奖励
      seedAccountAndCharacter(db, 7, "acc_rank101", 0, 2006, "Rank101", 1, 75, 1_000L, null);
      for (int i = 1; i <= 100; i++) {
        seedDpsRow(db, 8000 + i, "Top" + i, 1, "KIRENOS", 200_000L - i, 10_000L, "S2026_R101", 2100L);
      }
      seedDpsRow(db, 2006, "Rank101", 1, "KIRENOS", 10_000L, 10_000L, "S2026_R101", 2100L);
      ClaimOutcome rank101 = service.handleReceiveReward(
          2006, L004KirenosRewardService.encodeRequest("S2026_R101", 1), sink::add);
      check(rank101.resultCode() == L004KirenosRewardService.RESULT_INELIGIBLE,
          "rank 101 rejected with zero fallback tier");

      check(filterByOpcode(sink, L004KirenosRewardService.OP_S2C_SYNC_KIRENOS_KNIGHTS_INFO).isEmpty(),
          "all rejected requests emit zero 0x08EA packets");
      check(scalarLong(db,
          "SELECT COUNT(*) FROM l004_kirenos_reward_ledger WHERE character_id IN (2001,2002,2003,2004,2005,2006)")
          == 0L, "rejected requests write zero ledger rows");
    }
  }

  private static void verifyMultiSeasonBackfillAndKnightsSync(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedAccountAndCharacter(db, 8, "acc_multi", 0, 3001, "MultiSeasonHero", 5, 75, 0L, null);

      // 赛季 0 (t=2000): 第 101 名（无档位），空赛季追溯必须跳过它直接领 M1 -> M2 -> M3
      for (int i = 1; i <= 100; i++) {
        seedDpsRow(db, 9000 + i, "M0_" + i, 1, "KIRENOS", 500_000L - i, 10_000L, "S2026_M0_OUT", 2000L);
      }
      seedDpsRow(db, 3001, "MultiSeasonHero", 5, "KIRENOS", 10_000L, 10_000L, "S2026_M0_OUT", 2000L);

      // 赛季 1 (t=3000): 第 1 名 -> GOLD_KNIGHTS (Lv10, +500_000 gold)
      seedDpsRow(db, 3001, "MultiSeasonHero", 5, "KIRENOS", 990_000L, 10_000L, "S2026_M1", 3000L);

      // 赛季 2 (t=4000): 第 4 名 -> SILVER_KNIGHTS (Lv6, +120_000 gold)
      seedDpsRow(db, 9101, "M2_1", 1, "KIRENOS", 900_000L, 10_000L, "S2026_M2", 4000L);
      seedDpsRow(db, 9102, "M2_2", 1, "KIRENOS", 800_000L, 10_000L, "S2026_M2", 4000L);
      seedDpsRow(db, 9103, "M2_3", 1, "KIRENOS", 700_000L, 10_000L, "S2026_M2", 4000L);
      seedDpsRow(db, 3001, "MultiSeasonHero", 5, "KIRENOS", 600_000L, 10_000L, "S2026_M2", 4000L);

      // 赛季 3 (t=5000): 第 55 名 -> BRONZE_KNIGHTS (Lv4, +50_000 gold)
      for (int i = 1; i <= 54; i++) {
        seedDpsRow(db, 9200 + i, "M3_" + i, 1, "KIRENOS", 500_000L - i, 10_000L, "S2026_M3", 5000L);
      }
      seedDpsRow(db, 3001, "MultiSeasonHero", 5, "KIRENOS", 100_000L, 10_000L, "S2026_M3", 5000L);

      L004KirenosRewardService service = new L004KirenosRewardService(db);

      // 连续 3 次空赛季入参领取：应按 M1 -> M2 -> M3 顺序逐季追溯并每次推送对应 0x08EA
      assertBackfillClaim(service, 3001, "S2026_M1", "GOLD_KNIGHTS", 1, 10, 500_000L);
      assertBackfillClaim(service, 3001, "S2026_M2", "SILVER_KNIGHTS", 4, 6, 120_000L);
      assertBackfillClaim(service, 3001, "S2026_M3", "BRONZE_KNIGHTS", 55, 4, 50_000L);

      // 第 4 次领取：全部历史赛季已领完 -> RESULT_ALREADY_CLAIMED，无 0x08EA
      List<Packet> fourthPackets = new ArrayList<>();
      ClaimOutcome fourth = service.handleReceiveReward(3001, new byte[0], fourthPackets::add);
      check(fourth.resultCode() == L004KirenosRewardService.RESULT_ALREADY_CLAIMED,
          "4th claim after all seasons claimed returns RESULT_ALREADY_CLAIMED");
      check(filterByOpcode(fourthPackets,
          L004KirenosRewardService.OP_S2C_SYNC_KIRENOS_KNIGHTS_INFO).isEmpty(),
          "4th claim emits no 0x08EA");

      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=3001") == 670_000L,
          "cumulative gold across 3 seasons equals 670000");
      check(service.ledgerStore().listEntries(3001).size() == 3,
          "ledger contains exactly 3 season entries for character 3001");
    }
  }

  private static void verifyCatalogMissingRollbackAndRetry(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedAccountAndCharacter(db, 9, "acc_cat", 0, 4001, "CatalogHero", 1, 75, 2_000L, null);
      seedDpsRow(db, 4001, "CatalogHero", 1, "KIRENOS", 999_000L, 10_000L, "S2026_CAT", 6000L);
      execSql(db, "DELETE FROM ItemInfo WHERE Id='CN_Emblem_Kirenos_01_Bind'");

      L004KirenosRewardService service = new L004KirenosRewardService(db);
      List<Packet> failPackets = new ArrayList<>();
      ClaimOutcome failed = service.handleReceiveReward(
          L004KirenosRewardService.OP_C2S_LEGACY_KIRENOS_REWARD,
          4001,
          L004KirenosRewardService.encodeRequest("S2026_CAT", 1),
          failPackets::add);
      check(failed.resultCode() == L004KirenosRewardService.RESULT_REWARD_CATALOG_UNAVAILABLE,
          "missing catalog item returns RESULT_REWARD_CATALOG_UNAVAILABLE");
      check(filterByOpcode(failPackets,
          L004KirenosRewardService.OP_S2C_SYNC_KIRENOS_KNIGHTS_INFO).isEmpty(),
          "catalog failure emits no 0x08EA");
      check(scalarLong(db,
          "SELECT COUNT(*) FROM l004_kirenos_reward_ledger WHERE character_id=4001") == 0L,
          "catalog failure rolls back ledger (no lock-and-swallow)");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=4001") == 2_000L,
          "catalog failure rolls back gold");
      check(scalarLong(db,
          "SELECT COUNT(*) FROM character_inventory WHERE character_id=4001") == 0L,
          "catalog failure delivers zero partial items");

      execSql(db,
          "INSERT INTO ItemInfo VALUES(101,'CN_Emblem_Kirenos_01_Bind','CONSUME','99','99','LEGEND','0')");
      List<Packet> okPackets = new ArrayList<>();
      ClaimOutcome recovered = service.handleReceiveReward(
          L004KirenosRewardService.OP_C2S_RECEIVE_KIRENOS_REWARD,
          4001,
          L004KirenosRewardService.encodeRequest("S2026_CAT", 1),
          okPackets::add);
      check(recovered.succeeded(), "retry 0x2359 after catalog restore succeeds");
      check(filterByOpcode(okPackets,
          L004KirenosRewardService.OP_S2C_SYNC_KIRENOS_KNIGHTS_INFO).size() == 1,
          "retry emits 0x08EA once");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=4001") == 502_000L,
          "retry credits gold exactly once");
      check(scalarLong(db,
          "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
              + "WHERE character_id=4001 AND item_id='CN_Reward_Box_Kirenos_01_Bind'") == 1L,
          "retry delivers reward box once");
      check(scalarLong(db,
          "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
              + "WHERE character_id=4001 AND item_id='CN_Emblem_Kirenos_01_Bind'") == 1L,
          "retry delivers emblem once");
      ClaimOutcome dup = service.handleReceiveReward(
          4001, L004KirenosRewardService.encodeRequest("S2026_CAT", 1), null);
      check(dup.resultCode() == L004KirenosRewardService.RESULT_ALREADY_CLAIMED,
          "second retry blocked as already claimed");
    }
  }

  private static void verifyLegacyPendingItemReplayIdempotency(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedAccountAndCharacter(db, 10, "acc_pend", 0, 4002, "PendingHero", 1, 75, 505_000L, null);
      L004KirenosRewardService service = new L004KirenosRewardService(db);
      service.ledgerStore().ensureSchema();
      String legacyPartialJson = L004KirenosTierTable.toRewardPayloadJson(
          L004KirenosTierTable.resolve(1, 900_000L).orElseThrow(),
          1,
          900_000L,
          1,
          500_000L,
          List.of(
              new GrantedItemReceipt("CN_Reward_Box_Kirenos_01_Bind", 1, true),
              new GrantedItemReceipt("CN_Emblem_Kirenos_01_Bind", 1, false)));
      try (Connection conn = db.open()) {
        org.jfzr.data.dao.RewardInventory.give(conn, 4002, "CN_Reward_Box_Kirenos_01_Bind", 1);
        service.ledgerStore().tryInsertClaim(conn, new LedgerEntry(
            4002, "S2026_PEND", "GOLD_KNIGHTS", 10, legacyPartialJson, 7000L));
      }

      execSql(db, "DELETE FROM ItemInfo WHERE Id='CN_Emblem_Kirenos_01_Bind'");
      ClaimOutcome stillMissing = service.replayPendingItems(4002, "S2026_PEND");
      check(stillMissing.resultCode() == L004KirenosRewardService.RESULT_REWARD_CATALOG_UNAVAILABLE,
          "replay fails closed while pending item still absent");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=4002") == 505_000L,
          "failed replay does not alter gold");

      execSql(db,
          "INSERT INTO ItemInfo VALUES(101,'CN_Emblem_Kirenos_01_Bind','CONSUME','99','99','LEGEND','0')");
      int threads = 8;
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      CountDownLatch ready = new CountDownLatch(threads);
      CountDownLatch go = new CountDownLatch(1);
      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger doneCount = new AtomicInteger();
      List<Future<?>> futures = new ArrayList<>(threads);
      try {
        for (int i = 0; i < threads; i++) {
          futures.add(pool.submit(() -> {
            ready.countDown();
            try {
              go.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              return;
            }
            ClaimOutcome res = service.replayPendingItems(4002, "S2026_PEND");
            if (res.resultCode() == L004KirenosRewardService.RESULT_OK) {
              check(res.goldGranted() == 0L, "replay never grants gold");
              okCount.incrementAndGet();
            } else if (res.resultCode() == L004KirenosRewardService.RESULT_ALREADY_CLAIMED) {
              doneCount.incrementAndGet();
            } else {
              throw new AssertionError("Unexpected replay resultCode=" + res.resultCode());
            }
          }));
        }
        check(ready.await(5, TimeUnit.SECONDS), "all 8 replay workers ready");
        go.countDown();
        for (Future<?> f : futures) {
          f.get(15, TimeUnit.SECONDS);
        }
      } finally {
        pool.shutdownNow();
      }

      check(okCount.get() == 1, "8-thread replay succeeds exactly once, got " + okCount.get());
      check(doneCount.get() == 7, "7 concurrent replays return ALREADY_CLAIMED");
      check(scalarLong(db, "SELECT gold FROM game_character WHERE id=4002") == 505_000L,
          "replay never double-grants gold");
      check(scalarLong(db,
          "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
              + "WHERE character_id=4002 AND item_id='CN_Reward_Box_Kirenos_01_Bind'") == 1L,
          "already-delivered box not duplicated during replay");
      check(scalarLong(db,
          "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
              + "WHERE character_id=4002 AND item_id='CN_Emblem_Kirenos_01_Bind'") == 1L,
          "pending emblem replayed strictly once");
      LedgerEntry updated = service.ledgerStore().findEntry(4002, "S2026_PEND").orElseThrow();
      check(!L004KirenosTierTable.hasPendingItems(
          L004KirenosTierTable.parseGrantedItemReceipts(updated.rewardPayloadJson())),
          "ledger JSON updated so zero pending items remain");
    }

    try (Database restartedDb = new Database(dbPath.toString())) {
      L004KirenosRewardService restartedService = new L004KirenosRewardService(restartedDb);
      ClaimOutcome postRestart = restartedService.replayPendingItems(4002, "S2026_PEND");
      check(postRestart.resultCode() == L004KirenosRewardService.RESULT_ALREADY_CLAIMED,
          "post-restart replay returns ALREADY_CLAIMED");
      check(scalarLong(restartedDb,
          "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
              + "WHERE character_id=4002 AND item_id='CN_Emblem_Kirenos_01_Bind'") == 1L,
          "post-restart replay does not duplicate emblem");
    }
  }

  private static void assertBackfillClaim(
      L004KirenosRewardService service,
      int charId,
      String expectedSeason,
      String expectedTier,
      int expectedRank,
      int expectedKnightsLevel,
      long expectedGold) {
    List<Packet> packets = new ArrayList<>();
    ClaimOutcome outcome = service.handleReceiveReward(charId, new byte[0], packets::add);
    check(outcome.succeeded(), "backfill claim succeeded for " + expectedSeason);
    check(expectedSeason.equals(outcome.seasonKey()),
        "backfill season=" + expectedSeason + ", got=" + outcome.seasonKey());
    check(expectedTier.equals(outcome.tierId()),
        "backfill tier=" + expectedTier + ", got=" + outcome.tierId());
    check(outcome.rank() == expectedRank,
        "backfill rank=" + expectedRank + ", got=" + outcome.rank());
    check(outcome.knightsLevel() == expectedKnightsLevel,
        "backfill knightsLevel=" + expectedKnightsLevel + ", got=" + outcome.knightsLevel());
    check(outcome.goldGranted() == expectedGold,
        "backfill gold=" + expectedGold + ", got=" + outcome.goldGranted());

    List<Packet> syncs = filterByOpcode(
        packets, L004KirenosRewardService.OP_S2C_SYNC_KIRENOS_KNIGHTS_INFO);
    check(syncs.size() == 1, "backfill emitted single 0x08EA for " + expectedSeason);
    Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(
        L004KirenosRewardService.OP_S2C_SYNC_KIRENOS_KNIGHTS_INFO, syncs.get(0).body());
    check(((Number) decoded.get("KirenosKnightsLevel")).intValue() == expectedKnightsLevel,
        "0x08EA KirenosKnightsLevel matches " + expectedKnightsLevel);
  }

  private static List<Packet> filterByOpcode(List<Packet> packets, int opcode) {
    List<Packet> out = new ArrayList<>();
    for (Packet p : packets) {
      if (p.opcode() == opcode) {
        out.add(p);
      }
    }
    return out;
  }

  private static void seedBaseSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS account ("
          + "id INTEGER PRIMARY KEY, login TEXT NOT NULL, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
          + "class_id INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 1, "
          + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, delete_at TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS rank_dps_record ("
          + "character_id INTEGER NOT NULL, player_name TEXT NOT NULL DEFAULT '', "
          + "class_type INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 1, "
          + "stage_group_id TEXT NOT NULL DEFAULT 'GLOBAL', guild_name TEXT NOT NULL DEFAULT '', "
          + "dps INTEGER NOT NULL DEFAULT 0, clear_time_ms INTEGER NOT NULL DEFAULT 0, "
          + "is_overcome INTEGER NOT NULL DEFAULT 0, season_key TEXT NOT NULL DEFAULT 'CURRENT', "
          + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, stage_group_id, season_key))");
      st.execute("CREATE TABLE IF NOT EXISTS rank_kirenos_reward_claim ("
          + "season_key TEXT NOT NULL, character_id INTEGER NOT NULL, "
          + "claimed_rank INTEGER NOT NULL, claimed_at INTEGER NOT NULL, "
          + "PRIMARY KEY (season_key, character_id))");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map ("
          + "code TEXT PRIMARY KEY, tab_value INTEGER NOT NULL, scope TEXT NOT NULL DEFAULT 'COMMON')");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map(code, tab_value, scope) "
          + "VALUES('CONSUME', 2, 'COMMON')");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo ("
          + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT NOT NULL, "
          + "MaxStackCount TEXT, MaxPossessionLimit TEXT, Grade TEXT, EquipInfo_MaxDurability TEXT)");
      seedKirenosCatalogItems(st);
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
          + "slot_key TEXT NOT NULL, slot_index INTEGER NOT NULL, "
          + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
          + "item_row_id INTEGER NOT NULL, item_id TEXT NOT NULL, "
          + "stack_count INTEGER NOT NULL DEFAULT 1, enhance_level INTEGER NOT NULL DEFAULT 0, "
          + "tab INTEGER NOT NULL DEFAULT 0, equipped INTEGER NOT NULL DEFAULT 0, "
          + "option_choice TEXT NOT NULL DEFAULT '', grade TEXT NOT NULL DEFAULT '', "
          + "durability REAL NOT NULL DEFAULT 0, expire_time TEXT)");
    }
  }

  private static void seedKirenosCatalogItems(Statement st) throws Exception {
    String[] items = {
        "CN_Reward_Box_Kirenos_01_Bind", "CN_Emblem_Kirenos_01_Bind",
        "CN_Reward_Box_Kirenos_02_Bind", "CN_Emblem_Kirenos_02_Bind",
        "CN_Reward_Box_Kirenos_03_Bind", "CN_Emblem_Kirenos_03_Bind",
        "CN_Reward_Box_Kirenos_04_Bind", "CN_Emblem_Kirenos_04_Bind",
        "CN_Kirenos_RankTitle_Item_Top50",
        "CN_Reward_Box_Kirenos_05_Bind", "CN_Emblem_Kirenos_05_Bind",
        "CN_Kirenos_RankTitle_Item_Top100"
    };
    for (int i = 0; i < items.length; i++) {
      st.execute("INSERT OR IGNORE INTO ItemInfo VALUES("
          + (100 + i) + ",'" + items[i] + "','CONSUME','99','99','LEGEND','0')");
    }
  }

  private static void seedAccountAndCharacter(
      Database db, int accountId, String login, int banned,
      int charId, String name, int classId, int level, long gold, String deleteAt)
      throws Exception {
    try (Connection conn = db.open()) {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO account(id, login, banned) VALUES(?, ?, ?)")) {
        ps.setInt(1, accountId);
        ps.setString(2, login);
        ps.setInt(3, banned);
        ps.executeUpdate();
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO game_character(id, account_id, name, class_id, level, gold, dia, delete_at) "
              + "VALUES(?, ?, ?, ?, ?, ?, 0, ?)")) {
        ps.setInt(1, charId);
        ps.setInt(2, accountId);
        ps.setString(3, name);
        ps.setInt(4, classId);
        ps.setInt(5, level);
        ps.setLong(6, gold);
        ps.setString(7, deleteAt);
        ps.executeUpdate();
      }
    }
  }

  private static void seedDpsRow(
      Database db, int charId, String name, int classType, String stageGroup,
      long dps, long clearMs, String seasonKey, long updatedAt) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO rank_dps_record("
                + "character_id, player_name, class_type, level, stage_group_id, guild_name, "
                + "dps, clear_time_ms, is_overcome, season_key, updated_at) "
                + "VALUES(?, ?, ?, 75, ?, '', ?, ?, 1, ?, ?)")) {
      ps.setInt(1, charId);
      ps.setString(2, name);
      ps.setInt(3, classType);
      ps.setString(4, stageGroup);
      ps.setLong(5, dps);
      ps.setLong(6, clearMs);
      ps.setString(7, seasonKey);
      ps.setLong(8, updatedAt);
      ps.executeUpdate();
    }
  }

  private static void seedLegacyClaim(
      Database db, String seasonKey, int charId, int rank) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT OR REPLACE INTO rank_kirenos_reward_claim("
                + "season_key, character_id, claimed_rank, claimed_at) VALUES(?, ?, ?, ?)")) {
      ps.setString(1, seasonKey);
      ps.setInt(2, charId);
      ps.setInt(3, rank);
      ps.setLong(4, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalarLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }
}
