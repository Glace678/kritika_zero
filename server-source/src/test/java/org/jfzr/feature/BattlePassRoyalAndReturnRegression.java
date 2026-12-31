/* 【模块职责】在隔离 SQLite 上验证战令尊享绑定(0xF250)、战令分档领奖(0x9ECF)与回归到期(0x2DAA)的全部门禁与状态流转。
 * 【上游入口与下游输出】创建临时 Database，经 P12WaveRouter 派发并解码 S2C 线帧，校验数据库持久态与金币/强化石产出。
 * 【线程模型与不变量】单测独占临时库并在结束时清理；不读取真实存档，所有断言基于真实 SQLite 事务回读与线协议解码。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 build.py 后编译并执行 org.jfzr.feature.BattlePassRoyalAndReturnRegression。
 */

package org.jfzr.feature;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.world.zenithboss.WorldBossQueries;

public final class BattlePassRoyalAndReturnRegression {
  private static final byte[] EMPTY = new byte[0];
  private static final int OP_ROYAL = P12ProgressionMiscService.OP_SELECT_BP_ROYAL;
  private static final int OP_REWARD = P12ProgressionMiscService.OP_REWARD_BATTLE_PASS;
  private static final int OP_EXPIRE = P12ProgressionMiscService.OP_EXPIRE_RETURN;

  private final Database db;
  private final P12WaveStateDao dao;
  private int assertions;

  private BattlePassRoyalAndReturnRegression(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INT, paid_expand_level INT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, "
              + "slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, "
              + "item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, "
              + "tab INT, enhance_level INT DEFAULT 0, option_choice TEXT, "
              + "UNIQUE(character_id, tab, slot_index))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, "
              + "MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL, "
              + "EquipInfo_EquipPart TEXT, ItemLevel TEXT, UsableInfo_UseEffect TEXT, "
              + "EquipInfo_InitialEnhanceLevel TEXT, EnhanceInfo_InitialEnhanceLevel TEXT)");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES('MATERIAL_TAB',3,'ROLE')");
      st.execute(
          "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo VALUES("
              + "1,'Event_Bind_EnhanceStone','MATERIAL_TAB',999,999,'NORMAL',0,'','1','','','')");
      for (int id = 101; id <= 129; id++) {
        st.execute(
            "INSERT INTO account(id,login,cash_point) VALUES(" + id + ",'bp_user_" + id + "',2000)");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,level,gold) VALUES("
                + id
                + ","
                + id
                + ",0,'Hero"
                + id
                + "',50,10000)");
      }
    }
    this.dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
  }

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("battle-pass-royal-return-", ".db");
    try (Database database = new Database(dbFile.toString())) {
      BattlePassRoyalAndReturnRegression suite = new BattlePassRoyalAndReturnRegression(database);
      suite.runAll();
      P12WaveRouter.shutdownBatchEngine(database);
      System.out.println(
          "BattlePassRoyalAndReturnRegression PASS (" + suite.assertions + " assertions)");
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private void runAll() throws Exception {
    testUnpaidRoyalRejected();
    testActiveEntitlementRoyalAccepted();
    testExpiredEntitlementRoyalRejected();
    testPreferenceFallbackWithoutEntitlementRejected();
    testBattlePassPurchaseUnlocksPaidAndRoyalInSingleTx();
    testBattlePassFreeAndPaidTierGating();
    testExpiredEntitlementWithPreferenceRejectedForRoyalAndPaidClaim();
    testUnboundRoyalPaidClaimRejectedFreeAllowed();
    testFiniteTrackBoundsAndDeadCodeRemoved();
    testNonS1ActiveSeasonEndToEnd();
    testExpireReturnAbsentAndNotDueRejected();
    testExpireReturnDueTransitionAndIdempotency();
    testExpireReturnMalformedAndMismatchRejected();
    testEmptyProbeNoSideEffects();
    testMissingDailyMissionTableGracefulDegradation();
    testDailyPointsAutoAdvanceAndSyncPush();
    testRoyalSelectSyncsDailyPointsAndPush();
    testDailySyncMonotonicNonRegression();
    testExpiredOrDepletedEntitlementBlocksPaidClaim();
    testExpiredEntitlementBlocksPreferenceFallback();
    testRoyalNotUnlockedBlocksPaidClaim();
    testOnlineChannelEmitsSyncPushAndDowngradesOnExpiry();
    testPutSyncBattlePassOverridesAppendsPushPackets();
    testRoyalActivationBindsActiveSeasonAndRejectsNoActiveSeason();
    testCrossSeasonEntitlementIsolationRepurchaseAndInactiveSeasonPurchaseReject();
    testCrossSeasonEntitlementAndDailyPointsIsolation();
    testSoftDeletedCharacterRejectedForRoyalAndReward();
    testOnlineCorruptedEnvelopeAndSessionMismatchRejected();
  }

  private void testUnpaidRoyalRejected() throws Exception {
    Session unpaid = offlineSession(101, 1001);
    Map<String, Object> reply = decodeSingleReply(unpaid, OP_ROYAL, EMPTY);
    check(intVal(reply, "Result") == 1, "unpaid 0xF250 must return Result=1");
    check(longVal(reply, "RoyalPlayerSerial") == 0L, "unpaid 0xF250 RoyalPlayerSerial=0");
    check(
        countRows(
                "SELECT count(*) FROM p12_progression_state "
                    + "WHERE character_id=101 AND state_key='battle_pass_royal'")
            == 0,
        "unpaid 0xF250 must not write battle_pass_royal");
  }

  private void testActiveEntitlementRoyalAccepted() throws Exception {
    Session legacyEternal = offlineSession(102, 1002);
    dao.grantEntitlement(102, "battle_pass:1001", 1, 0L);
    dao.grantEntitlement(102, "battle_pass:S1:1001", 1, 0L);
    Map<String, Object> legacyReply = decodeSingleReply(legacyEternal, OP_ROYAL, EMPTY);
    check(
        intVal(legacyReply, "Result") == 1,
        "legacy unscoped or zero-expiry battle_pass entitlement must be rejected");
    check(
        countRows(
                "SELECT count(*) FROM p12_progression_state "
                    + "WHERE character_id=102 AND state_key='battle_pass_royal'")
            == 0,
        "rejected zero-expiry entitlement must not write battle_pass_royal");

    Session future = offlineSession(103, 1003);
    dao.grantEntitlement(103, "battle_pass:S1:2002", 1, System.currentTimeMillis() + 3_600_000L);
    Map<String, Object> futureReply = decodeSingleReply(future, OP_ROYAL, EMPTY);
    check(intVal(futureReply, "Result") == 0, "future season-scoped entitlement 0xF250 Result=0");
    check(
        longVal(futureReply, "RoyalPlayerSerial") == 1003L,
        "future season-scoped 0xF250 RoyalPlayerSerial");
    check(
        "SELECTED".equals(dao.loadProgressionValue(103, "battle_pass_royal", "")),
        "future entitlement writes battle_pass_royal=SELECTED");
  }

  private void testExpiredEntitlementRoyalRejected() throws Exception {
    Session expired = offlineSession(104, 1004);
    dao.grantEntitlement(104, "battle_pass:S1:1001", 1, System.currentTimeMillis() - 60_000L);
    Map<String, Object> reply = decodeSingleReply(expired, OP_ROYAL, EMPTY);
    check(intVal(reply, "Result") == 1, "expired entitlement 0xF250 must return Result=1");
    check(longVal(reply, "RoyalPlayerSerial") == 0L, "expired 0xF250 RoyalPlayerSerial=0");
    check(
        countRows(
                "SELECT count(*) FROM p12_progression_state "
                    + "WHERE character_id=104 AND state_key='battle_pass_royal'")
            == 0,
        "expired entitlement must not write battle_pass_royal");
  }

  private void testPreferenceFallbackWithoutEntitlementRejected() throws Exception {
    Session prefOnly = offlineSession(105, 1005);
    dao.putPreference(105, "battle_pass_purchased", "true");
    Map<String, Object> reply = decodeSingleReply(prefOnly, OP_ROYAL, EMPTY);
    check(intVal(reply, "Result") == 1, "preference-only without entitlement must return Result=1");
    check(longVal(reply, "RoyalPlayerSerial") == 0L, "preference-only RoyalPlayerSerial=0");
    check(
        countRows(
                "SELECT count(*) FROM p12_progression_state "
                    + "WHERE character_id=105 AND state_key='battle_pass_royal'")
            == 0,
        "preference-only must not write battle_pass_royal");
  }

  private void testBattlePassPurchaseUnlocksPaidAndRoyalInSingleTx() throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS cash_product("
              + "product_id TEXT PRIMARY KEY, oid_product INTEGER NOT NULL DEFAULT 0,"
              + " category TEXT NOT NULL DEFAULT '', price_point INTEGER NOT NULL DEFAULT 0,"
              + " discount_price INTEGER NOT NULL DEFAULT 0, on_shelf INTEGER NOT NULL DEFAULT 1,"
              + " is_cash_usable INTEGER NOT NULL DEFAULT 1, is_gold_usable INTEGER NOT NULL DEFAULT 0,"
              + " purchase_limit INTEGER NOT NULL DEFAULT 0, account_max_quantity INTEGER NOT NULL DEFAULT 0,"
              + " limit_product_count INTEGER NOT NULL DEFAULT 0, sold_count INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS cash_purchase_log("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER,"
              + " character_id INTEGER, product_id TEXT, price_point INTEGER,"
              + " cash_point_after INTEGER, result TEXT)");
      st.execute(
          "INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,is_cash_usable)"
              + " VALUES('bp_single_tx_9099',9099,'BATTLE_PASS',500,1,1)");
    }
    Session buyer = offlineSession(109, 1009);
    byte[] buyBody = new PacketWriter().u32(9099).toByteArray();
    Map<String, Object> buyOut = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        dao,
        109,
        buyer,
        "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, buyBody),
        buyOut);
    check(Integer.valueOf(9099).equals(buyOut.get("OidProduct")), "0xE58D purchase returns OidProduct=9099");
    check(
        countRows("SELECT cash_point FROM account WHERE id=109") == 1500,
        "0xE58D purchase deducts 500 cash_point");
    check(
        countRows(
                "SELECT max_unlocked_grade FROM battle_pass_progress "
                    + "WHERE character_id=109 AND season_id='S1'")
            == BattlePassRewardService.PAID_GRADE,
        "0xE58D unlocks PAID_GRADE in same tx");
    check(
        countRows(
                "SELECT royal_unlocked FROM battle_pass_progress "
                    + "WHERE character_id=109 AND season_id='S1'")
            == 1,
        "0xE58D sets royal_unlocked=1 in same tx");

    BattlePassRewardService.advanceProgress(dao, 109, BattlePassRewardService.DEFAULT_SEASON, 5);
    Map<String, Object> royalReply = decodeSingleReply(buyer, OP_ROYAL, EMPTY);
    check(intVal(royalReply, "Result") == 0, "0xF250 succeeds after 0xE58D purchase");
    byte[] paidReq = new PacketWriter().u32(2).u32(5).toByteArray();
    Map<String, Object> paidClaim = invokeDirect(buyer, 109, OP_REWARD, paidReq);
    check(
        intVal(paidClaim, "Result") == 0 && Boolean.TRUE.equals(paidClaim.get("RewardGranted")),
        "0x9ECF paid tier claim succeeds after 0xE58D purchase");
  }

  private void testBattlePassFreeAndPaidTierGating() throws Exception {
    Session unpaid = offlineSession(106, 1006);
    BattlePassRewardService.advanceProgress(dao, 106, BattlePassRewardService.DEFAULT_SEASON, 5);
    long goldBefore = queryGold(106);
    byte[] freeReq = new PacketWriter().u32(1).u32(1).toByteArray();
    Map<String, Object> freeFirst = invokeDirect(unpaid, 106, OP_REWARD, freeReq);
    check(
        intVal(freeFirst, "Result") == 0 && Boolean.TRUE.equals(freeFirst.get("RewardGranted")),
        "unpaid free tier grade=1 first claim succeeds");
    long goldAfterFree = queryGold(106);
    check(goldAfterFree > goldBefore, "free tier increases gold");
    Map<String, Object> freeDup = invokeDirect(unpaid, 106, OP_REWARD, freeReq);
    check(
        Boolean.FALSE.equals(freeDup.get("RewardGranted"))
            && Boolean.TRUE.equals(freeDup.get("DuplicateClaim")),
        "free tier duplicate claim blocked");
    check(queryGold(106) == goldAfterFree, "free tier duplicate claim adds no gold");

    byte[] paidReq = new PacketWriter().u32(2).u32(5).toByteArray();
    Map<String, Object> unpaidPaidWire = decodeSingleReply(unpaid, OP_REWARD, paidReq);
    check(
        intVal(unpaidPaidWire, "Result") == BattlePassRewardService.RESULT_GRADE_LOCKED,
        "unpaid grade=2 wire Result=RESULT_GRADE_LOCKED");
    Map<String, Object> unpaidPaidOv = invokeDirect(unpaid, 106, OP_REWARD, paidReq);
    check(
        intVal(unpaidPaidOv, "Result") == BattlePassRewardService.RESULT_GRADE_LOCKED
            && Boolean.FALSE.equals(unpaidPaidOv.get("RewardGranted")),
        "unpaid grade=2 direct RewardGranted=false");
    check(queryGold(106) == goldAfterFree, "unpaid grade=2 leaves gold unchanged");
    check(
        countRows(
                "SELECT count(*) FROM progression_reward_claim "
                    + "WHERE character_id=106 AND reward_key='S1_g2_s5'")
            == 0,
        "unpaid grade=2 leaves no progression_reward_claim row");

    Session purchasedNoRoyal = offlineSession(107, 1007);
    BattlePassRewardService.advanceProgress(dao, 107, BattlePassRewardService.DEFAULT_SEASON, 5);
    dao.grantEntitlement(107, "battle_pass:S1:3001", 1, System.currentTimeMillis() + 3_600_000L);
    long gold107Before = queryGold(107);
    Map<String, Object> noRoyalWire = decodeSingleReply(purchasedNoRoyal, OP_REWARD, paidReq);
    check(
        intVal(noRoyalWire, "Result") == BattlePassRewardService.RESULT_GRADE_LOCKED,
        "purchased without royal grade=2 Result=RESULT_GRADE_LOCKED");
    check(queryGold(107) == gold107Before, "purchased without royal leaves gold unchanged");
    check(
        countRows(
                "SELECT count(*) FROM progression_reward_claim "
                    + "WHERE character_id=107 AND reward_key='S1_g2_s5'")
            == 0,
        "purchased without royal leaves no progression_reward_claim row");

    Map<String, Object> royalOk = decodeSingleReply(purchasedNoRoyal, OP_ROYAL, EMPTY);
    check(intVal(royalOk, "Result") == 0, "0xF250 activates royal before paid claim");
    Map<String, Object> paidClaim = invokeDirect(purchasedNoRoyal, 107, OP_REWARD, paidReq);
    check(
        intVal(paidClaim, "Result") == 0
            && Boolean.TRUE.equals(paidClaim.get("RewardGranted"))
            && longVal(paidClaim, "GoldGranted") > 0L,
        "purchased + royal grade=2 claim succeeds");
    long gold107After = queryGold(107);
    check(
        gold107After == gold107Before + 3000L,
        "paid claim credits static track gold (grade=2, step=5 -> 3000)");
    check(
        countRows(
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                    + "WHERE character_id=107 AND item_id='Event_Bind_EnhanceStone'")
            == 4,
        "paid claim credits static track Event_Bind_EnhanceStone (grade=2, step=5 -> 4 stones)");
    check(
        countRows(
                "SELECT count(*) FROM progression_reward_claim "
                    + "WHERE character_id=107 AND reward_key='S1_g2_s5'")
            == 1,
        "paid claim records progression_reward_claim");
    Map<String, Object> paidDup = invokeDirect(purchasedNoRoyal, 107, OP_REWARD, paidReq);
    check(
        Boolean.FALSE.equals(paidDup.get("RewardGranted"))
            && Boolean.TRUE.equals(paidDup.get("DuplicateClaim")),
        "paid claim duplicate returns DuplicateClaim=true");
    check(queryGold(107) == gold107After, "paid duplicate credits no extra gold");
    check(
        countRows(
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                    + "WHERE character_id=107 AND item_id='Event_Bind_EnhanceStone'")
            == 4,
        "paid duplicate credits no extra Event_Bind_EnhanceStone");
  }

  private void testExpiredEntitlementWithPreferenceRejectedForRoyalAndPaidClaim() throws Exception {
    Session expired = offlineSession(110, 1010);
    dao.grantEntitlement(110, "battle_pass:S1:4001", 1, System.currentTimeMillis() - 60_000L);
    dao.putPreference(110, "battle_pass_purchased", "true");
    BattlePassRewardService.unlockGrade(dao, 110, BattlePassRewardService.DEFAULT_SEASON, 2, true);
    BattlePassRewardService.advanceProgress(dao, 110, BattlePassRewardService.DEFAULT_SEASON, 5);
    long goldBefore = queryGold(110);

    Map<String, Object> royalReply = decodeSingleReply(expired, OP_ROYAL, EMPTY);
    check(intVal(royalReply, "Result") == 1, "expired entitlement + pref 0xF250 must return 1");
    check(longVal(royalReply, "RoyalPlayerSerial") == 0L, "expired 0xF250 RoyalPlayerSerial=0");

    byte[] paidReq = new PacketWriter().u32(2).u32(5).toByteArray();
    Map<String, Object> paidReply = invokeDirect(expired, 110, OP_REWARD, paidReq);
    check(
        intVal(paidReply, "Result") == BattlePassRewardService.RESULT_GRADE_LOCKED
            && Boolean.FALSE.equals(paidReply.get("RewardGranted")),
        "expired entitlement + pref 0x9ECF grade=2 must return RESULT_GRADE_LOCKED");
    check(queryGold(110) == goldBefore, "expired paid claim must not add gold");
    check(
        countRows(
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=110")
            == 0,
        "expired paid claim must not grant items");
    check(
        countRows("SELECT count(*) FROM progression_reward_claim WHERE character_id=110") == 0,
        "expired paid claim must not insert claim row");
  }

  private void testUnboundRoyalPaidClaimRejectedFreeAllowed() throws Exception {
    Session unbound = offlineSession(111, 1011);
    dao.grantEntitlement(111, "battle_pass:S1:4002", 1, System.currentTimeMillis() + 3_600_000L);
    BattlePassRewardService.unlockGrade(dao, 111, BattlePassRewardService.DEFAULT_SEASON, 2, false);
    BattlePassRewardService.advanceProgress(dao, 111, BattlePassRewardService.DEFAULT_SEASON, 5);
    long goldBefore = queryGold(111);

    byte[] paidReq = new PacketWriter().u32(2).u32(5).toByteArray();
    Map<String, Object> paidReply = invokeDirect(unbound, 111, OP_REWARD, paidReq);
    check(
        intVal(paidReply, "Result") == BattlePassRewardService.RESULT_GRADE_LOCKED
            && Boolean.FALSE.equals(paidReply.get("RewardGranted")),
        "active entitlement with royal_unlocked=0 must reject grade=2");
    check(queryGold(111) == goldBefore, "unbound royal paid rejection leaves gold unchanged");

    byte[] freeReq = new PacketWriter().u32(1).u32(1).toByteArray();
    Map<String, Object> freeReply = invokeDirect(unbound, 111, OP_REWARD, freeReq);
    check(
        intVal(freeReply, "Result") == 0
            && Boolean.TRUE.equals(freeReply.get("RewardGranted"))
            && longVal(freeReply, "GoldGranted") == 500L,
        "unbound royal still allows free track grade=1 claim with static track gold=500");
    check(queryGold(111) == goldBefore + 500L, "free track gold credited");
  }

  private void testFiniteTrackBoundsAndDeadCodeRemoved() throws Exception {
    Session actor = offlineSession(112, 1012);
    dao.grantEntitlement(112, "battle_pass:S1:4003", 1, System.currentTimeMillis() + 3_600_000L);
    BattlePassRewardService.unlockGrade(dao, 112, BattlePassRewardService.DEFAULT_SEASON, 2, true);
    BattlePassRewardService.advanceProgress(dao, 112, BattlePassRewardService.DEFAULT_SEASON, 50);

    byte[] badGrade = new PacketWriter().u32(5).u32(1).toByteArray();
    Map<String, Object> badGradeReply = invokeDirect(actor, 112, OP_REWARD, badGrade);
    check(
        intVal(badGradeReply, "Result") == BattlePassRewardService.RESULT_INVALID_REQUEST
            && Boolean.FALSE.equals(badGradeReply.get("RewardGranted")),
        "out-of-bounds grade=5 rejected with RESULT_INVALID_REQUEST");

    byte[] badStep = new PacketWriter().u32(1).u32(100).toByteArray();
    Map<String, Object> badStepReply = invokeDirect(actor, 112, OP_REWARD, badStep);
    check(
        intVal(badStepReply, "Result") == BattlePassRewardService.RESULT_INVALID_REQUEST
            && Boolean.FALSE.equals(badStepReply.get("RewardGranted")),
        "out-of-bounds step=100 rejected with RESULT_INVALID_REQUEST");

    check(BattlePassRewardService.MAX_GRADE == 2 && BattlePassRewardService.MAX_STEP == 50,
        "finite default limits MAX_GRADE=2, MAX_STEP=50");
    check(BattlePassTrackTable.lookup(1, 5).gold() != BattlePassTrackTable.lookup(2, 5).gold(),
        "free and paid tracks define distinct rewards");
    check(BattlePassTrackTable.lookup(2, 51) == null && BattlePassTrackTable.lookup(3, 1) == null,
        "track table returns null outside finite bounds");

    for (var m : BattlePassRoyalAndReturnService.class.getDeclaredMethods()) {
      String name = m.getName();
      check(
          !name.equals("handleBattlePassReward")
              && !name.equals("claimBattlePassAtomic")
              && !name.equals("hasPaidRoyalAccess")
              && !name.equals("nextBattlePassStep")
              && !name.equals("recordBattlePassProgress")
              && !name.equals("markBattlePassRejected"),
          "dead method must be removed from BattlePassRoyalAndReturnService: " + name);
    }
  }

  private void testNonS1ActiveSeasonEndToEnd() throws Exception {
    BattlePassRewardService.configureSeason(dao, "S1", false, 50, 2);
    BattlePassRewardService.configureSeason(dao, "S2", true, 50, 2);

    Session actor = offlineSession(113, 1013);
    dao.grantEntitlement(113, "battle_pass:S2:5001", 1, System.currentTimeMillis() + 3_600_000L);
    // Simulate external P12CashShop callback passing DEFAULT_SEASON ("S1") while "S2" is active.
    BattlePassRewardService.unlockGrade(dao, 113, BattlePassRewardService.DEFAULT_SEASON, 2, true);
    check(
        countRows(
                "SELECT max_unlocked_grade FROM battle_pass_progress "
                    + "WHERE character_id=113 AND season_id='S2'")
            == 2,
        "unlockGrade with DEFAULT_SEASON syncs to active season S2");

    Map<String, Object> royalReply = decodeSingleReply(actor, OP_ROYAL, EMPTY);
    check(intVal(royalReply, "Result") == 0, "0xF250 succeeds on active season S2");
    check(
        countRows(
                "SELECT royal_unlocked FROM battle_pass_progress "
                    + "WHERE character_id=113 AND season_id='S2'")
            == 1,
        "0xF250 sets royal_unlocked=1 on active season S2");

    BattlePassRewardService.advanceProgress(dao, 113, "S2", 10);
    byte[] paidReq = new PacketWriter().u32(2).u32(10).toByteArray();
    Map<String, Object> first = invokeDirect(actor, 113, OP_REWARD, paidReq);
    check(
        intVal(first, "Result") == 0
            && Boolean.TRUE.equals(first.get("RewardGranted"))
            && longVal(first, "GoldGranted") == 5000L,
        "0x9ECF paid claim on S2 step=10 succeeds with static track gold=5000");
    check(
        countRows(
                "SELECT count(*) FROM progression_reward_claim "
                    + "WHERE character_id=113 AND reward_key='S2_g2_s10'")
            == 1,
        "0x9ECF records S2_g2_s10 claim");
    Map<String, Object> dup = invokeDirect(actor, 113, OP_REWARD, paidReq);
    check(
        intVal(dup, "Result") == BattlePassRewardService.RESULT_ALREADY_CLAIMED
            && Boolean.FALSE.equals(dup.get("RewardGranted"))
            && Boolean.TRUE.equals(dup.get("DuplicateClaim")),
        "0x9ECF S2 duplicate claim is idempotently rejected");
    BattlePassRewardService.configureSeason(dao, "S2", false, 50, 2);
    BattlePassRewardService.configureSeason(dao, "S1", true, 50, 2);
  }

  private void testExpireReturnAbsentAndNotDueRejected() throws Exception {
    EmbeddedChannel live = new EmbeddedChannel();
    try {
      Session online = onlineSession(101, 1101, live);
      List<Packet> onlineAbsent = dispatch(online, OP_EXPIRE, wrapNativeEnvelope(OP_EXPIRE, EMPTY, 1));
      check(onlineAbsent.isEmpty(), "online 0x2DAA without return_benefit must suppress reply");
      check(
          countRows(
                  "SELECT count(*) FROM p12_progression_state "
                      + "WHERE character_id=101 AND state_key='return_benefit'")
              == 0,
          "0x2DAA without return_benefit must not write row");

      int futureExpiry = (int) (System.currentTimeMillis() / 1000L + 3600L);
      dao.upsertProgressionState(101, "return_benefit", "RETURN_USER", futureExpiry);
      List<Packet> onlineNotDue = dispatch(online, OP_EXPIRE, wrapNativeEnvelope(OP_EXPIRE, EMPTY, 2));
      check(onlineNotDue.isEmpty(), "online 0x2DAA before expiry must suppress reply");
      check(
          "RETURN_USER".equals(dao.loadProgressionValue(101, "return_benefit", ""))
              && dao.loadProgressionLevel(101, "return_benefit", 0) == futureExpiry,
          "not-due 0x2DAA must not overwrite return_benefit");

      Session offline = offlineSession(101, 1101);
      Map<String, Object> probeReply = decodeSingleReply(offline, OP_EXPIRE, EMPTY);
      check("".equals(probeReply.get("BenefitType")), "offline rejected 0x853C has empty wstring");
    } finally {
      live.finishAndReleaseAll();
    }
  }

  private void testExpireReturnDueTransitionAndIdempotency() throws Exception {
    int pastExpiry = (int) (System.currentTimeMillis() / 1000L - 60L);
    dao.upsertProgressionState(102, "return_benefit", "RETURN_USER", pastExpiry);
    Session actor = offlineSession(102, 1102);
    Map<String, Object> reply = decodeSingleReply(actor, OP_EXPIRE, EMPTY);
    check(
        "RETURN_USER".equals(reply.get("BenefitType")),
        "due 0x2DAA must encode non-empty wstring BenefitType=RETURN_USER, got="
            + reply.get("BenefitType"));
    check(
        "EXPIRED".equals(dao.loadProgressionValue(102, "return_benefit", ""))
            && dao.loadProgressionLevel(102, "return_benefit", -1) == 0,
        "due 0x2DAA must atomically transition return_benefit to EXPIRED/0");

    EmbeddedChannel live = new EmbeddedChannel();
    try {
      Session online = onlineSession(102, 1102, live);
      List<Packet> replay = dispatch(online, OP_EXPIRE, wrapNativeEnvelope(OP_EXPIRE, EMPTY, 3));
      check(replay.isEmpty(), "second 0x2DAA after EXPIRED must be rejected/suppressed");
    } finally {
      live.finishAndReleaseAll();
    }
  }

  private void testExpireReturnMalformedAndMismatchRejected() throws Exception {
    int pastExpiry = (int) (System.currentTimeMillis() / 1000L - 120L);
    dao.upsertProgressionState(103, "return_benefit", "RETURN_USER", pastExpiry);
    EmbeddedChannel live = new EmbeddedChannel();
    try {
      Session online = onlineSession(103, 1103, live);
      byte[] rawExactWithoutEnvelope = RoleListBuilder.wstr("RETURN_USER");
      check(
          dispatch(online, OP_EXPIRE, rawExactWithoutEnvelope).isEmpty(),
          "online 0x2DAA raw payload without 3B native envelope must be rejected");
      check(
          "RETURN_USER".equals(dao.loadProgressionValue(103, "return_benefit", ""))
              && dao.loadProgressionLevel(103, "return_benefit", 0) == pastExpiry,
          "raw payload rejection must keep return_benefit unchanged");

      byte[] trailing =
          wrapNativeEnvelope(
              OP_EXPIRE,
              new PacketWriter()
                  .bytes(RoleListBuilder.wstr("RETURN_USER"))
                  .u32(0x1234)
                  .toByteArray(),
              4);
      check(
          dispatch(online, OP_EXPIRE, trailing).isEmpty(),
          "online enveloped 0x2DAA with trailing bytes must be rejected");
      check(
          "RETURN_USER".equals(dao.loadProgressionValue(103, "return_benefit", ""))
              && dao.loadProgressionLevel(103, "return_benefit", 0) == pastExpiry,
          "trailing bytes rejection must keep return_benefit unchanged");

      byte[] mismatched =
          wrapNativeEnvelope(OP_EXPIRE, RoleListBuilder.wstr("OTHER_RETURN_TYPE"), 5);
      check(
          dispatch(online, OP_EXPIRE, mismatched).isEmpty(),
          "online enveloped 0x2DAA with mismatched BenefitType must be rejected");
      check(
          "RETURN_USER".equals(dao.loadProgressionValue(103, "return_benefit", ""))
              && dao.loadProgressionLevel(103, "return_benefit", 0) == pastExpiry,
          "mismatched BenefitType must keep return_benefit unchanged");

      byte[] exact = wrapNativeEnvelope(OP_EXPIRE, RoleListBuilder.wstr("RETURN_USER"), 6);
      Map<String, Object> ok = decodeSingleReply(online, OP_EXPIRE, exact);
      check("RETURN_USER".equals(ok.get("BenefitType")), "online enveloped matching wstring 0x2DAA succeeds");
      check(
          "EXPIRED".equals(dao.loadProgressionValue(103, "return_benefit", "")),
          "online enveloped matching wstring 0x2DAA marks EXPIRED");

      dao.upsertProgressionState(104, "return_benefit", "RETURN_USER", pastExpiry);
      Session onlineEmpty = onlineSession(104, 1104, live);
      Map<String, Object> emptyOk =
          decodeSingleReply(onlineEmpty, OP_EXPIRE, wrapNativeEnvelope(OP_EXPIRE, EMPTY, 7));
      check("RETURN_USER".equals(emptyOk.get("BenefitType")), "online enveloped empty 0x2DAA succeeds");
      check(
          "EXPIRED".equals(dao.loadProgressionValue(104, "return_benefit", "")),
          "online enveloped empty 0x2DAA marks EXPIRED");
    } finally {
      live.finishAndReleaseAll();
    }
  }

  private void testEmptyProbeNoSideEffects() throws Exception {
    Session probe = offlineSession(108, 1008);
    long goldBefore = queryGold(108);
    Map<String, Object> royal = decodeSingleReply(probe, OP_ROYAL, EMPTY);
    Map<String, Object> reward = decodeSingleReply(probe, OP_REWARD, EMPTY);
    Map<String, Object> expire = decodeSingleReply(probe, OP_EXPIRE, EMPTY);
    check(intVal(royal, "Result") == 1, "empty probe 0xF250 rejected");
    check(intVal(reward, "Result") == 1, "empty probe 0x9ECF rejected");
    check("".equals(expire.get("BenefitType")), "empty probe 0x2DAA empty BenefitType");
    check(queryGold(108) == goldBefore, "empty probe grants zero gold");
    check(
        countRows("SELECT count(*) FROM p12_progression_state WHERE character_id=108") == 0,
        "empty probe writes zero progression_state rows");
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int sequence) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) sequence;
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int polynomial = (checksum & 32768) == 0 ? 0 : 0x8005;
        checksum = (checksum << 1 ^ polynomial) & 65535;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return body;
  }

  private void testMissingDailyMissionTableGracefulDegradation() throws Exception {
    Session noTableUser = offlineSession(114, 1014);
    BattlePassRewardService.DailySyncResult synced =
        BattlePassRewardService.syncProgressFromDailyTodo(dao, 114L, null);
    check(
        synced.bpPoints() == 0 && synced.unlockedStep() == 0,
        "missing p4_daily_mission table degrades cleanly to bp=0 step=0");
    byte[] req = new PacketWriter().u32(1).u32(1).toByteArray();
    Map<String, Object> ov = invokeDirect(noTableUser, 114, OP_REWARD, req);
    check(
        intVal(ov, "Result") == BattlePassRewardService.RESULT_STEP_LOCKED,
        "0x9ECF without p4_daily_mission returns RESULT_STEP_LOCKED without SQL error");
    Packet push = P12ProgressionMiscService.buildSyncBattlePassPush(dao, 114L);
    check(
        push.opcode() == P12ProgressionMiscService.S2C_SYNC_BATTLE_PASS,
        "buildSyncBattlePassPush opcode must be 0xF95E");
    Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(push.opcode(), push.body());
    check(longVal(decoded, "Bp") == 0L, "missing-table 0xF95E Bp=0");
    check(longVal(decoded, "Grade") == 1L, "missing-table 0xF95E Grade=1");
    check(longVal(decoded, "RewardedLevel") == 0L, "missing-table 0xF95E empty RewardedLevel");
    check(longVal(decoded, "RoyalOidPlayer") == 0L, "missing-table 0xF95E RoyalOidPlayer=0");
    check(longVal(decoded, "SeasonExpiry") > 0L, "missing-table 0xF95E SeasonExpiry > 0");
  }

  private void testDailyPointsAutoAdvanceAndSyncPush() throws Exception {
    ensureDailyMissionTable();
    long nowSec = System.currentTimeMillis() / 1000L;
    insertDailyMission(115L, "daily_a", "2026-12-29", nowSec, nowSec + 10L, 200);
    insertDailyMission(115L, "daily_b", "2026-12-29", nowSec, nowSec + 20L, 150);
    insertDailyMission(115L, "daily_unclaimed_null", "2026-12-29", nowSec, null, 500);
    insertDailyMission(115L, "daily_unclaimed_zero", "2026-12-29", nowSec, 0L, 400);

    Session player = offlineSession(115, 1015);
    long goldBefore = queryGold(115);
    byte[] freeStep3 = new PacketWriter().u32(1).u32(3).toByteArray();
    Map<String, Object> ov = invokeDirect(player, 115, OP_REWARD, freeStep3);
    check(
        intVal(ov, "Result") == BattlePassRewardService.RESULT_OK
            && Boolean.TRUE.equals(ov.get("RewardGranted")),
        "0x9ECF auto-advances unlocked_step from p4_daily_mission and grants grade=1 step=3");
    check(queryGold(115) > goldBefore, "auto-advanced free claim credits gold");
    check(
        countRows("SELECT unlocked_step FROM battle_pass_progress WHERE character_id=115 AND season_id='S1'")
            == 3,
        "battle_pass_progress.unlocked_step persisted as 3");
    check(
        countRows("SELECT max_unlocked_grade FROM battle_pass_progress WHERE character_id=115 AND season_id='S1'")
            == 1,
        "daily sync must not elevate max_unlocked_grade");
    check(
        intVal(ov, BattlePassRewardService.OVERRIDE_SYNC_BP_OPCODE) == 0xF95E
            && intVal(ov, BattlePassRewardService.OVERRIDE_SYNC_BP_POINTS) == 350
            && intVal(ov, BattlePassRewardService.OVERRIDE_SYNC_BP_STEP) == 3,
        "0x9ECF overrides include 0xF95E sync metadata");
    String pushHex = (String) ov.get(BattlePassRewardService.OVERRIDE_SYNC_BP_PUSH_HEX);
    check(pushHex != null && !pushHex.isEmpty(), "0x9ECF overrides include non-empty push hex");
    verifySyncBattlePassWire(
        HexFormat.of().parseHex(pushHex), 350L, 1L, Map.of(1, 3), 0L);

    Map<String, Object> dup = invokeDirect(player, 115, OP_REWARD, freeStep3);
    check(
        intVal(dup, "Result") == BattlePassRewardService.RESULT_ALREADY_CLAIMED
            && Boolean.TRUE.equals(dup.get("DuplicateClaim")),
        "auto-advanced claim remains idempotent");

    byte[] paidStep3 = new PacketWriter().u32(2).u32(3).toByteArray();
    Map<String, Object> paidDenied = invokeDirect(player, 115, OP_REWARD, paidStep3);
    check(
        intVal(paidDenied, "Result") == BattlePassRewardService.RESULT_GRADE_LOCKED
            && Boolean.FALSE.equals(paidDenied.get("RewardGranted")),
        "unpaid player with daily points still rejected on grade=2");

    byte[] freeStep4 = new PacketWriter().u32(1).u32(4).toByteArray();
    Map<String, Object> stepDenied = invokeDirect(player, 115, OP_REWARD, freeStep4);
    check(
        intVal(stepDenied, "Result") == BattlePassRewardService.RESULT_STEP_LOCKED,
        "step beyond derived daily step still returns RESULT_STEP_LOCKED");
  }

  private void testRoyalSelectSyncsDailyPointsAndPush() throws Exception {
    ensureDailyMissionTable();
    long nowSec = System.currentTimeMillis() / 1000L;
    insertDailyMission(116L, "daily_r1", "2026-12-29", nowSec, nowSec + 10L, 520);
    dao.grantEntitlement(116, "battle_pass:S1:4001", 1, System.currentTimeMillis() + 3_600_000L);
    Session royalUser = offlineSession(116, 1016);

    Map<String, Object> royalOv = invokeDirect(royalUser, 116, OP_ROYAL, EMPTY);
    check(intVal(royalOv, "Result") == 0, "0xF250 succeeds for entitled character 116");
    check(
        countRows("SELECT unlocked_step FROM battle_pass_progress WHERE character_id=116 AND season_id='S1'")
            == 5,
        "0xF250 syncs unlocked_step=5 from p4_daily_mission in same tx");
    check(
        intVal(royalOv, BattlePassRewardService.OVERRIDE_SYNC_BP_OPCODE) == 0xF95E
            && intVal(royalOv, BattlePassRewardService.OVERRIDE_SYNC_BP_POINTS) == 520
            && intVal(royalOv, BattlePassRewardService.OVERRIDE_SYNC_BP_STEP) == 5,
        "0xF250 overrides contain 0xF95E sync metadata");
    String royalPushHex = (String) royalOv.get(BattlePassRewardService.OVERRIDE_SYNC_BP_PUSH_HEX);
    check(royalPushHex != null && !royalPushHex.isEmpty(), "0xF250 push hex non-empty");
    Map<String, Object> decodedPreClaim =
        P12BinaryWireCodec.decodeS2c(0xF95E, HexFormat.of().parseHex(royalPushHex));
    check(longVal(decodedPreClaim, "Bp") == 520L, "0xF250 0xF95E Bp=520");
    check(longVal(decodedPreClaim, "Grade") == 2L, "0xF250 0xF95E Grade=2");
    check(longVal(decodedPreClaim, "RoyalOidPlayer") == 116L, "0xF250 0xF95E RoyalOidPlayer=116");
    check(longVal(decodedPreClaim, "SeasonExpiry") > 0L, "0xF250 0xF95E SeasonExpiry > 0");

    byte[] paidStep5 = new PacketWriter().u32(2).u32(5).toByteArray();
    Map<String, Object> claimOv = invokeDirect(royalUser, 116, OP_REWARD, paidStep5);
    check(
        intVal(claimOv, "Result") == BattlePassRewardService.RESULT_OK
            && Boolean.TRUE.equals(claimOv.get("RewardGranted")),
        "paid grade=2 step=5 claim succeeds immediately after 0xF250 daily sync");
    Packet facadePush = P12ProgressionMiscService.buildSyncBattlePassPush(dao, 116L);
    check(facadePush.opcode() == 0xF95E, "P12ProgressionMiscService facade emits 0xF95E");
    verifySyncBattlePassWire(facadePush.body(), 520L, 2L, Map.of(2, 5), 116L);
  }

  private void testDailySyncMonotonicNonRegression() throws Exception {
    ensureDailyMissionTable();
    long nowSec = System.currentTimeMillis() / 1000L;
    BattlePassRewardService.advanceProgress(dao, 117, BattlePassRewardService.DEFAULT_SEASON, 10);
    insertDailyMission(117L, "daily_m1", "2026-12-29", nowSec, nowSec + 40L, 200);
    BattlePassRewardService.DailySyncResult synced =
        BattlePassRewardService.syncProgressFromDailyTodo(dao, 117L, null);
    check(
        synced.bpPoints() == 200 && synced.unlockedStep() == 10,
        "daily sync must never regress unlocked_step below existing 10");
    check(
        countRows("SELECT unlocked_step FROM battle_pass_progress WHERE character_id=117 AND season_id='S1'")
            == 10,
        "DB unlocked_step remains 10 after lower daily points sync");
  }

  private void ensureDailyMissionTable() throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_daily_mission("
              + "owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL, "
              + "accepted_at INTEGER NOT NULL, claimed_at INTEGER, "
              + "points INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(owner, mission, period))");
    }
  }

  private void insertDailyMission(
      long owner, String mission, String period, long acceptedAt, Long claimedAt, int points)
      throws Exception {
    String sql =
        "INSERT OR REPLACE INTO p4_daily_mission(owner,mission,period,accepted_at,claimed_at,points) "
            + "VALUES(?,?,?,?,?,?)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setString(2, mission);
      ps.setString(3, period);
      ps.setLong(4, acceptedAt);
      if (claimedAt == null) {
        ps.setNull(5, java.sql.Types.INTEGER);
      } else {
        ps.setLong(5, claimedAt);
      }
      ps.setInt(6, points);
      ps.executeUpdate();
    }
  }

  private void verifySyncBattlePassWire(
      byte[] body, long expectedBp, long expectedGrade, Map<Integer, Integer> expectedMap, long expectedRoyalOid) {
    PacketReader reader = new PacketReader(body);
    check(reader.u16() == 16655 && reader.u16() == 17110, "0xF95E Info struct_hdr 16655:17110");
    check(reader.u32() == expectedBp, "0xF95E Bp=" + expectedBp);
    check(reader.u32() == expectedGrade, "0xF95E Grade=" + expectedGrade);
    check(
        reader.u16() == 65431 && reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG,
        "0xF95E RewardedLevel map header 65431:52878");
    int count = (int) reader.u32();
    check(count == expectedMap.size(), "0xF95E RewardedLevel entry count=" + expectedMap.size());
    Map<Integer, Integer> actual = new LinkedHashMap<>();
    for (int i = 0; i < count; i++) {
      actual.put((int) reader.u32(), (int) reader.u32());
    }
    check(expectedMap.equals(actual), "0xF95E RewardedLevel map matches " + expectedMap);
    check(reader.u64() == expectedRoyalOid, "0xF95E RoyalOidPlayer=" + expectedRoyalOid);
    check(
        reader.u16() == 34328 && reader.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG,
        "0xF95E SeasonExpiry date_time header 34328:30425");
    check(reader.u64() > 0L, "0xF95E SeasonExpiry timestamp > 0");
    check(reader.remaining() == 0, "0xF95E frame has zero unread trailing bytes");
  }

  private void testExpiredOrDepletedEntitlementBlocksPaidClaim() throws Exception {
    long now = System.currentTimeMillis();
    Session expiredUser = offlineSession(118, 1018);
    dao.grantEntitlement(118, "battle_pass:S1:4001", 1, now + 3_600_000L);
    Map<String, Object> royalReply = decodeSingleReply(expiredUser, OP_ROYAL, EMPTY);
    check(intVal(royalReply, "Result") == 0, "timed entitlement activates royal before expiry");
    BattlePassRewardService.advanceProgress(dao, 118, BattlePassRewardService.DEFAULT_SEASON, 5);
    execUpdate(
        "UPDATE p12_cashshop_entitlement SET expires_at=? "
            + "WHERE character_id=118 AND product_key='battle_pass:S1:4001'",
        now - 60_000L);

    long goldBefore = queryGold(118);
    byte[] paidReq = new PacketWriter().u32(2).u32(5).toByteArray();
    Map<String, Object> expiredPaid = invokeDirect(expiredUser, 118, OP_REWARD, paidReq);
    check(
        intVal(expiredPaid, "Result") == BattlePassRewardService.RESULT_GRADE_LOCKED
            && Boolean.FALSE.equals(expiredPaid.get("RewardGranted")),
        "expired entitlement blocks 0x9ECF grade=2 with RESULT_GRADE_LOCKED");
    check(queryGold(118) == goldBefore, "expired entitlement leaves gold unchanged");
    check(
        countRows(
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                    + "WHERE character_id=118")
            == 0,
        "expired entitlement leaves inventory unchanged");
    check(
        countRows(
                "SELECT count(*) FROM progression_reward_claim "
                    + "WHERE character_id=118 AND reward_key='S1_g2_s5'")
            == 0,
        "expired entitlement writes no progression_reward_claim row");

    byte[] freeReq = new PacketWriter().u32(1).u32(1).toByteArray();
    Map<String, Object> freeAfterExpiry = invokeDirect(expiredUser, 118, OP_REWARD, freeReq);
    check(
        intVal(freeAfterExpiry, "Result") == 0
            && Boolean.TRUE.equals(freeAfterExpiry.get("RewardGranted")),
        "expired entitlement still allows free grade=1 claim");
    check(queryGold(118) > goldBefore, "free grade=1 after expiry credits gold");

    Session depletedUser = offlineSession(119, 1019);
    dao.grantEntitlement(119, "battle_pass:S1:4002", 1, now + 3_600_000L);
    Map<String, Object> depletedRoyal = decodeSingleReply(depletedUser, OP_ROYAL, EMPTY);
    check(intVal(depletedRoyal, "Result") == 0, "entitlement activates royal before quantity=0");
    BattlePassRewardService.advanceProgress(dao, 119, BattlePassRewardService.DEFAULT_SEASON, 5);
    execUpdate(
        "UPDATE p12_cashshop_entitlement SET quantity=0 "
            + "WHERE character_id=119 AND product_key='battle_pass:S1:4002'",
        null);
    long gold119Before = queryGold(119);
    Map<String, Object> depletedPaid = invokeDirect(depletedUser, 119, OP_REWARD, paidReq);
    check(
        intVal(depletedPaid, "Result") == BattlePassRewardService.RESULT_GRADE_LOCKED
            && Boolean.FALSE.equals(depletedPaid.get("RewardGranted")),
        "quantity=0 entitlement blocks 0x9ECF grade=2 with RESULT_GRADE_LOCKED");
    check(queryGold(119) == gold119Before, "quantity=0 entitlement leaves gold unchanged");
    check(
        countRows(
                "SELECT count(*) FROM progression_reward_claim "
                    + "WHERE character_id=119 AND reward_key='S1_g2_s5'")
            == 0,
        "quantity=0 entitlement writes no progression_reward_claim row");
  }

  private void testExpiredEntitlementBlocksPreferenceFallback() throws Exception {
    Session user = offlineSession(120, 1020);
    dao.grantEntitlement(120, "battle_pass:S1:4003", 1, System.currentTimeMillis() - 60_000L);
    dao.putPreference(120, "battle_pass_purchased", "true");
    Map<String, Object> reply = decodeSingleReply(user, OP_ROYAL, EMPTY);
    check(
        intVal(reply, "Result") == 1,
        "expired entitlement must not fall back to battle_pass_purchased preference");
    check(longVal(reply, "RoyalPlayerSerial") == 0L, "blocked fallback RoyalPlayerSerial=0");
    check(
        countRows(
                "SELECT count(*) FROM p12_progression_state "
                    + "WHERE character_id=120 AND state_key='battle_pass_royal'")
            == 0,
        "blocked fallback writes no battle_pass_royal row");
    check(
        countRows("SELECT count(*) FROM battle_pass_progress WHERE character_id=120") == 0,
        "blocked fallback writes no battle_pass_progress row");
  }

  private void testRoyalNotUnlockedBlocksPaidClaim() throws Exception {
    Session user = offlineSession(121, 1021);
    BattlePassRewardService.unlockGrade(dao, 121, BattlePassRewardService.DEFAULT_SEASON, 2, false);
    BattlePassRewardService.advanceProgress(dao, 121, BattlePassRewardService.DEFAULT_SEASON, 5);
    long goldBefore = queryGold(121);
    byte[] paidReq = new PacketWriter().u32(2).u32(5).toByteArray();
    Map<String, Object> claim = invokeDirect(user, 121, OP_REWARD, paidReq);
    check(
        intVal(claim, "Result") == BattlePassRewardService.RESULT_GRADE_LOCKED
            && Boolean.FALSE.equals(claim.get("RewardGranted")),
        "royal_unlocked=0 blocks 0x9ECF grade=2 with RESULT_GRADE_LOCKED");
    check(queryGold(121) == goldBefore, "royal_unlocked=0 leaves gold unchanged");
    check(
        countRows(
                "SELECT count(*) FROM progression_reward_claim "
                    + "WHERE character_id=121 AND reward_key='S1_g2_s5'")
            == 0,
        "royal_unlocked=0 writes no progression_reward_claim row");
  }

  private void testOnlineChannelEmitsSyncPushAndDowngradesOnExpiry() throws Exception {
    ensureDailyMissionTable();
    long now = System.currentTimeMillis();
    long nowSec = now / 1000L;
    insertDailyMission(124L, "daily_online_1", "2026-12-29", nowSec, nowSec + 10L, 520);
    dao.grantEntitlement(124, "battle_pass:S1:6001", 1, now + 3_600_000L);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session onlineUser = onlineSession(124, 1024, channel);
      List<Packet> royalFrames =
          dispatch(onlineUser, OP_ROYAL, wrapNativeEnvelope(OP_ROYAL, EMPTY, 1));
      check(royalFrames.size() == 2, "online 0xF250 emits 2 frames [0x16BB, 0xF95E]");
      check(royalFrames.get(0).opcode() == 0x16BB, "online 0xF250 frame[0] is 0x16BB");
      check(royalFrames.get(1).opcode() == 0xF95E, "online 0xF250 frame[1] is 0xF95E");
      Map<String, Object> royalReply =
          P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_ROYAL), royalFrames.get(0).body());
      check(intVal(royalReply, "Result") == 0, "online 0xF250 Result=0");
      check(longVal(royalReply, "RoyalPlayerSerial") == 1024L, "online 0xF250 RoyalPlayerSerial=1024");
      verifySyncBattlePassWire(royalFrames.get(1).body(), 520L, 2L, Map.of(), 124L);

      byte[] paidStep5 = new PacketWriter().u32(2).u32(5).toByteArray();
      List<Packet> claimFrames =
          dispatch(onlineUser, OP_REWARD, wrapNativeEnvelope(OP_REWARD, paidStep5, 2));
      check(claimFrames.size() == 2, "online 0x9ECF emits 2 frames [0x28B5, 0xF95E]");
      check(claimFrames.get(0).opcode() == 0x28B5, "online 0x9ECF frame[0] is 0x28B5");
      check(claimFrames.get(1).opcode() == 0xF95E, "online 0x9ECF frame[1] is 0xF95E");
      Map<String, Object> claimReply =
          P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_REWARD), claimFrames.get(0).body());
      check(intVal(claimReply, "Result") == BattlePassRewardService.RESULT_OK, "online 0x9ECF Result=0");
      verifySyncBattlePassWire(claimFrames.get(1).body(), 520L, 2L, Map.of(2, 5), 124L);

      execUpdate(
          "UPDATE p12_cashshop_entitlement SET expires_at=? "
              + "WHERE character_id=124 AND product_key='battle_pass:S1:6001'",
          now - 60_000L);
      byte[] paidStep4 = new PacketWriter().u32(2).u32(4).toByteArray();
      List<Packet> expiredFrames =
          dispatch(onlineUser, OP_REWARD, wrapNativeEnvelope(OP_REWARD, paidStep4, 3));
      check(expiredFrames.size() == 2, "expired online 0x9ECF emits 2 frames [0x28B5, 0xF95E]");
      check(expiredFrames.get(0).opcode() == 0x28B5, "expired online 0x9ECF frame[0] is 0x28B5");
      check(expiredFrames.get(1).opcode() == 0xF95E, "expired online 0x9ECF frame[1] is 0xF95E");
      Map<String, Object> expiredReply =
          P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(OP_REWARD), expiredFrames.get(0).body());
      check(
          intVal(expiredReply, "Result") == BattlePassRewardService.RESULT_GRADE_LOCKED,
          "expired online 0x9ECF returns Result=4 (RESULT_GRADE_LOCKED)");
      verifySyncBattlePassWire(expiredFrames.get(1).body(), 520L, 1L, Map.of(2, 5), 0L);

      Packet standalonePush = P12ProgressionMiscService.buildSyncBattlePassPush(dao, 124L);
      check(standalonePush.opcode() == 0xF95E, "expired standalone buildSyncBattlePassPush opcode=0xF95E");
      verifySyncBattlePassWire(standalonePush.body(), 520L, 1L, Map.of(2, 5), 0L);
    } finally {
      execUpdate(
          "DELETE FROM p4_daily_mission WHERE owner=124 AND mission='daily_online_1'", null);
      channel.finishAndReleaseAll();
    }
  }

  private void testPutSyncBattlePassOverridesAppendsPushPackets() {
    Packet prior = new Packet(0x1234, new byte[] {1, 2});
    Packet sync = new Packet(BattlePassRewardService.S2C_SYNC_BATTLE_PASS, new byte[] {3, 4});
    Map<String, Object> overrides = new LinkedHashMap<>();
    overrides.put(WorldBossQueries.PUSH_PACKETS_KEY, List.of(prior));
    BattlePassRewardService.putSyncBattlePassOverrides(overrides, 100, 1, sync);
    Object raw = overrides.get(WorldBossQueries.PUSH_PACKETS_KEY);
    check(raw instanceof List<?> list && list.size() == 2, "existing immutable PUSH_PACKETS_KEY preserved");
    List<?> list = (List<?>) raw;
    check(list.get(0) == prior && list.get(1) == sync, "sync push appended after prior packet");
  }

  private void testRoyalActivationBindsActiveSeasonAndRejectsNoActiveSeason() throws Exception {
    BattlePassRewardService.configureSeason(dao, "S1", false, 50, 2);
    BattlePassRewardService.configureSeason(dao, "S2", true, 50, 2);

    Session season2User = offlineSession(122, 1022);
    dao.grantEntitlement(122, "battle_pass:S2:5001", 1, System.currentTimeMillis() + 3_600_000L);
    Map<String, Object> s2Royal = decodeSingleReply(season2User, OP_ROYAL, EMPTY);
    check(intVal(s2Royal, "Result") == 0, "0xF250 succeeds when S2 is active");
    check(longVal(s2Royal, "RoyalPlayerSerial") == 1022L, "S2 0xF250 RoyalPlayerSerial");
    check(
        countRows(
                "SELECT royal_unlocked FROM battle_pass_progress "
                    + "WHERE character_id=122 AND season_id='S2'")
            == 1,
        "0xF250 writes royal_unlocked=1 for active season S2");
    check(
        countRows(
                "SELECT max_unlocked_grade FROM battle_pass_progress "
                    + "WHERE character_id=122 AND season_id='S2'")
            == BattlePassRewardService.PAID_GRADE,
        "0xF250 writes max_unlocked_grade=2 for active season S2");
    check(
        countRows(
                "SELECT count(*) FROM battle_pass_progress "
                    + "WHERE character_id=122 AND season_id='S1'")
            == 0,
        "0xF250 must not write inactive season S1");

    BattlePassRewardService.advanceProgress(dao, 122, "S2", 5);
    long gold122Before = queryGold(122);
    byte[] paidReq = new PacketWriter().u32(2).u32(5).toByteArray();
    Map<String, Object> s2Claim = invokeDirect(season2User, 122, OP_REWARD, paidReq);
    check(
        intVal(s2Claim, "Result") == 0 && Boolean.TRUE.equals(s2Claim.get("RewardGranted")),
        "0x9ECF grade=2 succeeds on active season S2");
    check(queryGold(122) > gold122Before, "S2 paid claim credits gold");
    check(
        countRows(
                "SELECT count(*) FROM progression_reward_claim "
                    + "WHERE character_id=122 AND reward_key='S2_g2_s5'")
            == 1,
        "S2 paid claim records S2_g2_s5");

    BattlePassRewardService.configureSeason(dao, "S2", false, 50, 2);
    Session noSeasonUser = offlineSession(123, 1023);
    dao.grantEntitlement(123, "battle_pass:S2:5002", 1, System.currentTimeMillis() + 3_600_000L);
    Map<String, Object> inactiveReply = decodeSingleReply(noSeasonUser, OP_ROYAL, EMPTY);
    check(intVal(inactiveReply, "Result") == 1, "0xF250 rejected when no season is active");
    check(longVal(inactiveReply, "RoyalPlayerSerial") == 0L, "inactive season RoyalPlayerSerial=0");
    check(
        countRows(
                "SELECT count(*) FROM p12_progression_state "
                    + "WHERE character_id=123 AND state_key='battle_pass_royal'")
            == 0,
        "inactive season writes no battle_pass_royal row");
    check(
        countRows("SELECT count(*) FROM battle_pass_progress WHERE character_id=123") == 0,
        "inactive season writes no battle_pass_progress row");
  }

  private void testCrossSeasonEntitlementIsolationRepurchaseAndInactiveSeasonPurchaseReject()
      throws Exception {
    BattlePassRewardService.configureSeason(dao, "S2", false, 50, 2);
    BattlePassRewardService.configureSeason(dao, "S1", true, 50, 2);
    Session buyer = offlineSession(124, 1024);
    byte[] buyBody = new PacketWriter().u32(9099).toByteArray();
    long beforeBuy = System.currentTimeMillis();
    Map<String, Object> s1Buy = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        dao, 124, buyer, "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, buyBody), s1Buy);
    check(Integer.valueOf(9099).equals(s1Buy.get("OidProduct")), "S1 0xE58D succeeds");
    check(countRows("SELECT cash_point FROM account WHERE id=124") == 1500, "S1 0xE58D debits 500");
    check(
        queryLong(
                "SELECT expires_at FROM p12_cashshop_entitlement "
                    + "WHERE character_id=124 AND product_key='battle_pass:S1:9099'")
            > beforeBuy,
        "S1 0xE58D writes battle_pass:S1:9099 with future expires_at");

    // 停用 S1 并启用 S2：S1 战令权益不得跨赛季解锁 S2
    BattlePassRewardService.configureSeason(dao, "S1", false, 50, 2);
    BattlePassRewardService.configureSeason(dao, "S2", true, 50, 2);
    BattlePassRewardService.advanceProgress(dao, 124, "S2", 5);
    Map<String, Object> s2RoyalDenied = decodeSingleReply(buyer, OP_ROYAL, EMPTY);
    check(intVal(s2RoyalDenied, "Result") == 1, "S1 entitlement must not unlock S2 via 0xF250");
    check(
        countRows(
                "SELECT max_unlocked_grade FROM battle_pass_progress "
                    + "WHERE character_id=124 AND season_id='S2'")
            == BattlePassRewardService.FREE_GRADE,
        "denied 0xF250 keeps S2 max_unlocked_grade at FREE_GRADE");
    check(
        countRows(
                "SELECT royal_unlocked FROM battle_pass_progress "
                    + "WHERE character_id=124 AND season_id='S2'")
            == 0,
        "denied 0xF250 keeps S2 royal_unlocked=0");
    byte[] paidReq = new PacketWriter().u32(2).u32(5).toByteArray();
    Map<String, Object> s2PaidDenied = invokeDirect(buyer, 124, OP_REWARD, paidReq);
    check(
        intVal(s2PaidDenied, "Result") == BattlePassRewardService.RESULT_GRADE_LOCKED
            && Boolean.FALSE.equals(s2PaidDenied.get("RewardGranted")),
        "S1 entitlement must be rejected on S2 paid claim with RESULT_GRADE_LOCKED");

    // 在 S2 使用同一 productId 复购：应正常扣款并仅解锁 S2
    long beforeS2Buy = System.currentTimeMillis();
    Map<String, Object> s2Buy = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        dao, 124, buyer, "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, buyBody), s2Buy);
    check(Integer.valueOf(9099).equals(s2Buy.get("OidProduct")), "S2 repurchase of 9099 succeeds");
    check(countRows("SELECT cash_point FROM account WHERE id=124") == 1000, "S2 0xE58D debits 500");
    check(
        queryLong(
                "SELECT expires_at FROM p12_cashshop_entitlement "
                    + "WHERE character_id=124 AND product_key='battle_pass:S2:9099'")
            > beforeS2Buy,
        "S2 0xE58D writes battle_pass:S2:9099 with future expires_at");
    Map<String, Object> s2PaidOk = invokeDirect(buyer, 124, OP_REWARD, paidReq);
    check(
        intVal(s2PaidOk, "Result") == 0 && Boolean.TRUE.equals(s2PaidOk.get("RewardGranted")),
        "S2 repurchase unlocks S2 paid reward claim");

    // 将 S2 权益置为过期后，0xF250 与 0x9ECF 付费档均应被拒绝
    execUpdate(
        "UPDATE p12_cashshop_entitlement SET expires_at=? "
            + "WHERE character_id=124 AND product_key='battle_pass:S2:9099'",
        System.currentTimeMillis() - 60_000L);
    check(
        intVal(decodeSingleReply(buyer, OP_ROYAL, EMPTY), "Result") == 1,
        "expired S2 entitlement rejects 0xF250");
    byte[] paidStep6 = new PacketWriter().u32(2).u32(6).toByteArray();
    BattlePassRewardService.advanceProgress(dao, 124, "S2", 6);
    check(
        intVal(invokeDirect(buyer, 124, OP_REWARD, paidStep6), "Result")
            == BattlePassRewardService.RESULT_GRADE_LOCKED,
        "expired S2 entitlement rejects 0x9ECF paid claim");

    // 停用全部赛季后，0xE58D 必须 fail-closed 拒绝且不扣款
    BattlePassRewardService.configureSeason(dao, "S2", false, 50, 2);
    Session noSeasonBuyer = offlineSession(125, 1025);
    Map<String, Object> inactiveBuy = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        dao, 125, noSeasonBuyer, "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, buyBody), inactiveBuy);
    check(
        Integer.valueOf(1).equals(inactiveBuy.get("Result"))
            && Integer.valueOf(0).equals(inactiveBuy.get("OidProduct")),
        "0xE58D rejected when no active season exists");
    check(
        countRows("SELECT cash_point FROM account WHERE id=125") == 2000,
        "inactive-season 0xE58D rejection deducts zero cash_point");
    check(
        countRows("SELECT count(*) FROM p12_cashshop_entitlement WHERE character_id=125") == 0,
        "inactive-season 0xE58D writes no entitlement row");
    check(
        countRows("SELECT count(*) FROM battle_pass_progress WHERE character_id=125") == 0,
        "inactive-season 0xE58D writes no battle_pass_progress row");
  }

  private void testCrossSeasonEntitlementAndDailyPointsIsolation() throws Exception {
    ensureDailyMissionTable();
    long nowSec = System.currentTimeMillis() / 1000L;
    long nowMillis = nowSec * 1000L;

    BattlePassRewardService.configureSeason(dao, "S1", true, 50, 2);
    BattlePassRewardService.configureSeason(dao, "S2", false, 50, 2);
    execUpdate(
        "UPDATE battle_pass_season SET started_at=?, ends_at=" + (nowSec + 86_400L)
            + " WHERE season_id='S1'",
        nowSec - 7_200L);

    Session veteran = offlineSession(126, 1026);
    dao.grantEntitlement(126, "battle_pass:S1:8001", 1, nowMillis + 86_400_000L);
    dao.grantEntitlement(126, "battle_pass:8002", 1, 0L);
    insertDailyMission(126L, "s1_daily_hist", "2026-12-28", nowSec - 3_700L, nowSec - 3_600L, 5000);

    BattlePassRewardService.configureSeason(dao, "S1", false, 50, 2);
    BattlePassRewardService.configureSeason(dao, "S2", true, 50, 2);
    execUpdate(
        "UPDATE battle_pass_season SET started_at=?, ends_at=" + (nowSec + 86_400L)
            + " WHERE season_id='S2'",
        nowSec - 60L);

    long goldBefore = queryGold(126);
    long stonesBefore =
        countRows(
            "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                + "WHERE character_id=126 AND item_id='Event_Bind_EnhanceStone'");

    Map<String, Object> crossRoyal = decodeSingleReply(veteran, OP_ROYAL, EMPTY);
    check(intVal(crossRoyal, "Result") == 1, "S1/unscoped entitlement must not unlock S2 0xF250");
    check(longVal(crossRoyal, "RoyalPlayerSerial") == 0L, "cross-season 0xF250 RoyalPlayerSerial=0");
    check(
        countRows(
                "SELECT count(*) FROM battle_pass_progress "
                    + "WHERE character_id=126 AND season_id='S2' AND royal_unlocked=1")
            == 0,
        "cross-season 0xF250 must not unlock S2 paid grade");

    byte[] paidStep50 = new PacketWriter().u32(2).u32(50).toByteArray();
    Map<String, Object> crossPaid = invokeDirect(veteran, 126, OP_REWARD, paidStep50);
    check(
        intVal(crossPaid, "Result") == BattlePassRewardService.RESULT_GRADE_LOCKED
            && Boolean.FALSE.equals(crossPaid.get("RewardGranted")),
        "S1 entitlement must return RESULT_GRADE_LOCKED on S2 grade=2 step=50");

    byte[] freeStep1 = new PacketWriter().u32(1).u32(1).toByteArray();
    Map<String, Object> crossFree = invokeDirect(veteran, 126, OP_REWARD, freeStep1);
    check(
        intVal(crossFree, "Result") == BattlePassRewardService.RESULT_STEP_LOCKED
            && Boolean.FALSE.equals(crossFree.get("RewardGranted")),
        "S1 daily points must not advance S2 step (RESULT_STEP_LOCKED on grade=1 step=1)");
    check(
        countRows(
                "SELECT COALESCE(MAX(unlocked_step),0) FROM battle_pass_progress "
                    + "WHERE character_id=126 AND season_id='S2'")
            == 0,
        "S2 unlocked_step must remain 0 after cross-season sync");
    check(queryGold(126) == goldBefore, "cross-season rejections leave gold unchanged");
    check(
        countRows(
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                    + "WHERE character_id=126 AND item_id='Event_Bind_EnhanceStone'")
            == stonesBefore,
        "cross-season rejections leave enhance stones unchanged");

    byte[] buyBody = new PacketWriter().u32(9099).toByteArray();
    Map<String, Object> buyOut = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        dao,
        126,
        veteran,
        "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, buyBody),
        buyOut);
    check(Integer.valueOf(9099).equals(buyOut.get("OidProduct")), "S2 0xE58D purchase succeeds");
    check(
        countRows(
                "SELECT count(*) FROM p12_cashshop_entitlement "
                    + "WHERE character_id=126 AND product_key='battle_pass:S2:9099' "
                    + "AND expires_at > " + nowMillis)
            == 1,
        "S2 0xE58D writes battle_pass:S2:9099 with future expires_at");

    insertDailyMission(126L, "s2_daily_new", "2026-12-30", nowSec, nowSec + 10L, 100);
    BattlePassRewardService.configureSeason(dao, "S2", true, 50, 2);
    check(
        countRows("SELECT started_at FROM battle_pass_season WHERE season_id='S2'")
            == nowSec - 60L,
        "configureSeason ON CONFLICT preserves existing started_at");

    Map<String, Object> s2Royal = decodeSingleReply(veteran, OP_ROYAL, EMPTY);
    check(intVal(s2Royal, "Result") == 0, "0xF250 succeeds after S2 purchase");
    byte[] paidStep1 = new PacketWriter().u32(2).u32(1).toByteArray();
    Map<String, Object> s2Paid = invokeDirect(veteran, 126, OP_REWARD, paidStep1);
    check(
        intVal(s2Paid, "Result") == BattlePassRewardService.RESULT_OK
            && Boolean.TRUE.equals(s2Paid.get("RewardGranted")),
        "0x9ECF(grade=2, step=1) succeeds after S2 purchase and S2 daily mission");
    check(queryGold(126) > goldBefore, "S2 legitimate paid claim credits gold");

    BattlePassRewardService.configureSeason(dao, "S2", false, 50, 2);
    Session noSeasonBuyer = offlineSession(125, 1025);
    long cashBefore = countRows("SELECT cash_point FROM account WHERE id=125");
    Map<String, Object> inactiveBuyOut = new LinkedHashMap<>();
    P12EconomyService.handleWave2(
        dao,
        125,
        noSeasonBuyer,
        "CashShopSystem",
        new Packet(P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS, buyBody),
        inactiveBuyOut);
    check(
        intVal(inactiveBuyOut, "Result") == 1 && intVal(inactiveBuyOut, "OidProduct") == 0,
        "0xE58D rejects purchase when no season is active");
    check(
        countRows("SELECT cash_point FROM account WHERE id=125") == cashBefore,
        "inactive season 0xE58D does not deduct cash_point");

    // 额外复核独立角色 127 在 S1 领取的日常积分不会泄漏进 S2 的 syncProgressFromDailyTodo 或 0x9ECF
    BattlePassRewardService.configureSeason(dao, "S1", false, 50, 2);
    BattlePassRewardService.configureSeason(dao, "S2", true, 50, 2);
    execUpdate(
        "UPDATE battle_pass_season SET started_at=?, ends_at=" + (nowSec + 86_400L)
            + " WHERE season_id='S2'",
        nowSec - 60L);
    insertDailyMission(127L, "s1_only_pts", "2026-12-28", nowSec - 7_200L, nowSec - 3_600L, 600);
    BattlePassRewardService.DailySyncResult s2Sync =
        BattlePassRewardService.syncProgressFromDailyTodo(dao, 127L, null);
    check(
        s2Sync.bpPoints() == 0 && s2Sync.unlockedStep() == 0,
        "S1 daily points must not leak into S2 syncProgressFromDailyTodo");
    Session freshS2 = offlineSession(127, 1027);
    long gold127Before = queryGold(127);
    Map<String, Object> leakAttempt =
        invokeDirect(freshS2, 127, OP_REWARD, new PacketWriter().u32(1).u32(1).toByteArray());
    check(
        intVal(leakAttempt, "Result") == BattlePassRewardService.RESULT_STEP_LOCKED
            && Boolean.FALSE.equals(leakAttempt.get("RewardGranted"))
            && longVal(leakAttempt, "GoldGranted") == 0L,
        "S1 daily points must not unlock S2 0x9ECF claim");
    check(queryGold(127) == gold127Before, "blocked S1->S2 leak grants zero gold");
  }

  private void testSoftDeletedCharacterRejectedForRoyalAndReward() throws Exception {
    long now = System.currentTimeMillis();
    BattlePassRewardService.configureSeason(dao, "S1", true, 50, 2);
    BattlePassRewardService.configureSeason(dao, "S2", false, 50, 2);
    dao.grantEntitlement(128, "battle_pass:S1:9101", 1, now + 3_600_000L);
    BattlePassRewardService.advanceProgress(dao, 128, "S1", 5);
    execUpdate(
        "UPDATE game_character SET delete_at='2026-12-30T00:00:00Z' WHERE id=128", null);

    Session deletedActor = offlineSession(128, 1028);
    long goldBefore = queryGold(128);

    Map<String, Object> royalReply = decodeSingleReply(deletedActor, OP_ROYAL, EMPTY);
    check(intVal(royalReply, "Result") == 1, "soft-deleted character 0xF250 must return Result=1");
    check(longVal(royalReply, "RoyalPlayerSerial") == 0L, "soft-deleted 0xF250 RoyalPlayerSerial=0");
    check(
        countRows(
                "SELECT count(*) FROM p12_progression_state "
                    + "WHERE character_id=128 AND state_key='battle_pass_royal'")
            == 0,
        "soft-deleted character 0xF250 must not write battle_pass_royal");

    byte[] freeStep1 = new PacketWriter().u32(1).u32(1).toByteArray();
    Map<String, Object> rewardOv = invokeDirect(deletedActor, 128, OP_REWARD, freeStep1);
    check(
        intVal(rewardOv, "Result") == BattlePassRewardService.RESULT_INVALID_REQUEST
            && Boolean.FALSE.equals(rewardOv.get("RewardGranted"))
            && longVal(rewardOv, "GoldGranted") == 0L,
        "soft-deleted character 0x9ECF must return RESULT_INVALID_REQUEST");
    check(queryGold(128) == goldBefore, "soft-deleted character 0x9ECF leaves gold unchanged");
    check(
        countRows("SELECT count(*) FROM progression_reward_claim WHERE character_id=128") == 0,
        "soft-deleted character 0x9ECF writes no progression_reward_claim row");
  }

  private void testOnlineCorruptedEnvelopeAndSessionMismatchRejected() throws Exception {
    long now = System.currentTimeMillis();
    BattlePassRewardService.configureSeason(dao, "S1", true, 50, 2);
    BattlePassRewardService.configureSeason(dao, "S2", false, 50, 2);
    dao.grantEntitlement(129, "battle_pass:S1:9201", 1, now + 3_600_000L);
    BattlePassRewardService.advanceProgress(dao, 129, "S1", 5);
    long goldBefore = queryGold(129);

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session online = onlineSession(129, 1029, channel);

      // 损坏 NativeRequestEnvelope 尾字节的 0x9ECF 必须被拒绝
      byte[] freeStep1 = new PacketWriter().u32(1).u32(1).toByteArray();
      byte[] corruptedReward = wrapNativeEnvelope(OP_REWARD, freeStep1, 1);
      corruptedReward[corruptedReward.length - 1] ^= 0x5A;
      Map<String, Object> badRewardReply = decodeSingleReply(online, OP_REWARD, corruptedReward);
      check(
          intVal(badRewardReply, "Result") == 1,
          "online 0x9ECF with corrupted NativeRequestEnvelope trailing byte must be rejected");
      check(queryGold(129) == goldBefore, "corrupted envelope 0x9ECF grants zero gold");
      check(
          countRows("SELECT count(*) FROM progression_reward_claim WHERE character_id=129") == 0,
          "corrupted envelope 0x9ECF writes no claim row");

      // 无信封裸包 0x9ECF 在线上通道必须被拒绝
      Map<String, Object> rawRewardReply = decodeSingleReply(online, OP_REWARD, freeStep1);
      check(
          intVal(rawRewardReply, "Result") == 1,
          "online raw 0x9ECF without NativeRequestEnvelope must be rejected");
      check(queryGold(129) == goldBefore, "raw online 0x9ECF grants zero gold");

      // 损坏 NativeRequestEnvelope 尾字节的 0xF250 必须被拒绝
      byte[] corruptedRoyal = wrapNativeEnvelope(OP_ROYAL, EMPTY, 2);
      corruptedRoyal[corruptedRoyal.length - 1] ^= (byte) 0xA5;
      Map<String, Object> badRoyalReply = decodeSingleReply(online, OP_ROYAL, corruptedRoyal);
      check(
          intVal(badRoyalReply, "Result") == 1,
          "online 0xF250 with corrupted NativeRequestEnvelope trailing byte must be rejected");
      check(
          countRows(
                  "SELECT count(*) FROM p12_progression_state "
                      + "WHERE character_id=129 AND state_key='battle_pass_royal'")
              == 0,
          "corrupted envelope 0xF250 must not write battle_pass_royal");

      // 会话角色与传入 characterId 不一致时必须拒绝
      Session otherActor = offlineSession(127, 1027);
      Map<String, Object> mismatchReward = invokeDirect(otherActor, 129, OP_REWARD, freeStep1);
      check(
          intVal(mismatchReward, "Result") == 1,
          "session character mismatch on 0x9ECF must be rejected");
      Map<String, Object> mismatchRoyal = invokeDirect(otherActor, 129, OP_ROYAL, EMPTY);
      check(
          intVal(mismatchRoyal, "Result") == 1,
          "session character mismatch on 0xF250 must be rejected");
      check(queryGold(129) == goldBefore, "session mismatch grants zero gold");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private void execUpdate(String sql, Long longParam) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      if (longParam != null) {
        ps.setLong(1, longParam);
      }
      ps.executeUpdate();
    }
  }
  private Session offlineSession(int characterId, int serial) {
    Session session = new Session("bp-offline-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(characterId);
    session.account("bp_user_" + characterId);
    session.playerSerial(serial);
    return session;
  }

  private Session onlineSession(int characterId, int serial, EmbeddedChannel channel) {
    Session session = new Session("bp-online-" + characterId, channel, null);
    session.characterId(characterId);
    session.accountId(characterId);
    session.account("bp_user_" + characterId);
    session.playerSerial(serial);
    return session;
  }

  private List<Packet> dispatch(Session session, int opcode, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled =
        P12WaveRouter.dispatch(
            db, P12WaveRouter.batchEngineFor(db), session, new Packet(opcode, body), emitted::add);
    check(handled, "route must be handled for 0x" + Integer.toHexString(opcode));
    return emitted;
  }

  private Map<String, Object> decodeSingleReply(Session session, int opcode, byte[] body) {
    List<Packet> emitted = dispatch(session, opcode, body);
    check(emitted.size() == 1, "expected 1 S2C frame for 0x" + Integer.toHexString(opcode));
    P12BinaryWireCodec.RouteSchema route = P12BinaryWireCodec.route(opcode);
    check(emitted.getFirst().opcode() == route.s2cOpcode(), "S2C opcode mismatch");
    return P12BinaryWireCodec.decodeReply(route, emitted.getFirst().body());
  }

  private Map<String, Object> invokeDirect(
      Session session, int characterId, int opcode, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    overrides.put("Result", 0);
    P12ProgressionMiscService.handleWave4(
        dao, characterId, session, "DailyTodoSystem", new Packet(opcode, body), overrides);
    return overrides;
  }

  private long queryGold(int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "character gold row missing for " + characterId);
        return rs.getLong(1);
      }
    }
  }

  private int countRows(String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "count query returned empty: " + sql);
      return rs.getInt(1);
    }
  }

  private long queryLong(String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "long query returned empty: " + sql);
      return rs.getLong(1);
    }
  }

  private static int intVal(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private static long longVal(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).longValue();
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("BattlePassRoyalAndReturnRegression failed: " + message);
    }
    assertions++;
  }
}
