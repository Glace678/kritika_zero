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
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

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
      for (int id = 101; id <= 113; id++) {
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
    testPreferenceFallbackRoyalAccepted();
    testBattlePassPurchaseUnlocksPaidAndRoyalInSingleTx();
    testBattlePassFreeAndPaidTierGating();
    testExpireReturnAbsentAndNotDueRejected();
    testExpireReturnDueTransitionAndIdempotency();
    testExpireReturnMalformedAndMismatchRejected();
    testEmptyProbeNoSideEffects();
    testMissingDailyMissionTableGracefulDegradation();
    testDailyPointsAutoAdvanceAndSyncPush();
    testRoyalSelectSyncsDailyPointsAndPush();
    testDailySyncMonotonicNonRegression();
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
    Session eternal = offlineSession(102, 1002);
    dao.grantEntitlement(102, "battle_pass:1001", 1, 0L);
    Map<String, Object> reply = decodeSingleReply(eternal, OP_ROYAL, EMPTY);
    check(intVal(reply, "Result") == 0, "eternal entitlement 0xF250 Result=0");
    check(longVal(reply, "RoyalPlayerSerial") == 1002L, "eternal 0xF250 RoyalPlayerSerial");
    check(
        "SELECTED".equals(dao.loadProgressionValue(102, "battle_pass_royal", "")),
        "eternal entitlement writes battle_pass_royal=SELECTED");

    Session future = offlineSession(103, 1003);
    dao.grantEntitlement(103, "battle_pass:2002", 1, System.currentTimeMillis() + 3_600_000L);
    Map<String, Object> futureReply = decodeSingleReply(future, OP_ROYAL, EMPTY);
    check(intVal(futureReply, "Result") == 0, "future entitlement 0xF250 Result=0");
    check(
        "SELECTED".equals(dao.loadProgressionValue(103, "battle_pass_royal", "")),
        "future entitlement writes battle_pass_royal=SELECTED");
  }

  private void testExpiredEntitlementRoyalRejected() throws Exception {
    Session expired = offlineSession(104, 1004);
    dao.grantEntitlement(104, "battle_pass:1001", 1, System.currentTimeMillis() - 60_000L);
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

  private void testPreferenceFallbackRoyalAccepted() throws Exception {
    Session prefOnly = offlineSession(105, 1005);
    dao.putPreference(105, "battle_pass_purchased", "true");
    Map<String, Object> reply = decodeSingleReply(prefOnly, OP_ROYAL, EMPTY);
    check(intVal(reply, "Result") == 0, "preference fallback 0xF250 Result=0");
    check(
        "SELECTED".equals(dao.loadProgressionValue(105, "battle_pass_royal", "")),
        "preference fallback writes battle_pass_royal=SELECTED");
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
    dao.grantEntitlement(107, "battle_pass:3001", 1, 0L);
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
    check(gold107After > gold107Before, "paid claim credits real gold");
    check(
        countRows(
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                    + "WHERE character_id=107 AND item_id='Event_Bind_EnhanceStone'")
            == 3,
        "paid claim credits Event_Bind_EnhanceStone (grade=2, step=5 -> 3 stones)");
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
            == 3,
        "paid duplicate credits no extra Event_Bind_EnhanceStone");
  }

  private void testExpireReturnAbsentAndNotDueRejected() throws Exception {
    EmbeddedChannel live = new EmbeddedChannel();
    try {
      Session online = onlineSession(101, 1101, live);
      List<Packet> onlineAbsent = dispatch(online, OP_EXPIRE, EMPTY);
      check(onlineAbsent.isEmpty(), "online 0x2DAA without return_benefit must suppress reply");
      check(
          countRows(
                  "SELECT count(*) FROM p12_progression_state "
                      + "WHERE character_id=101 AND state_key='return_benefit'")
              == 0,
          "0x2DAA without return_benefit must not write row");

      int futureExpiry = (int) (System.currentTimeMillis() / 1000L + 3600L);
      dao.upsertProgressionState(101, "return_benefit", "RETURN_USER", futureExpiry);
      List<Packet> onlineNotDue = dispatch(online, OP_EXPIRE, EMPTY);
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
      List<Packet> replay = dispatch(online, OP_EXPIRE, EMPTY);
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
      byte[] trailing =
          new PacketWriter()
              .bytes(RoleListBuilder.wstr("RETURN_USER"))
              .u32(0x1234)
              .toByteArray();
      check(
          dispatch(online, OP_EXPIRE, trailing).isEmpty(),
          "0x2DAA with trailing bytes must be rejected");
      check(
          "RETURN_USER".equals(dao.loadProgressionValue(103, "return_benefit", ""))
              && dao.loadProgressionLevel(103, "return_benefit", 0) == pastExpiry,
          "trailing bytes rejection must keep return_benefit unchanged");

      byte[] mismatched = RoleListBuilder.wstr("OTHER_RETURN_TYPE");
      check(
          dispatch(online, OP_EXPIRE, mismatched).isEmpty(),
          "0x2DAA with mismatched BenefitType must be rejected");
      check(
          "RETURN_USER".equals(dao.loadProgressionValue(103, "return_benefit", ""))
              && dao.loadProgressionLevel(103, "return_benefit", 0) == pastExpiry,
          "mismatched BenefitType must keep return_benefit unchanged");

      byte[] exact = RoleListBuilder.wstr("RETURN_USER");
      Map<String, Object> ok = decodeSingleReply(online, OP_EXPIRE, exact);
      check("RETURN_USER".equals(ok.get("BenefitType")), "matching wstring 0x2DAA succeeds");
      check(
          "EXPIRED".equals(dao.loadProgressionValue(103, "return_benefit", "")),
          "matching wstring 0x2DAA marks EXPIRED");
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

  private void testMissingDailyMissionTableGracefulDegradation() throws Exception {
    Session noTableUser = offlineSession(110, 1010);
    BattlePassRewardService.DailySyncResult synced =
        BattlePassRewardService.syncProgressFromDailyTodo(dao, 110L, null);
    check(
        synced.bpPoints() == 0 && synced.unlockedStep() == 0,
        "missing p4_daily_mission table degrades cleanly to bp=0 step=0");
    byte[] req = new PacketWriter().u32(1).u32(1).toByteArray();
    Map<String, Object> ov = invokeDirect(noTableUser, 110, OP_REWARD, req);
    check(
        intVal(ov, "Result") == BattlePassRewardService.RESULT_STEP_LOCKED,
        "0x9ECF without p4_daily_mission returns RESULT_STEP_LOCKED without SQL error");
    Packet push = P12ProgressionMiscService.buildSyncBattlePassPush(dao, 110L);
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
    insertDailyMission(111L, "daily_a", "2026-12-29", 1_700_000_000L, 1_700_000_100L, 200);
    insertDailyMission(111L, "daily_b", "2026-12-29", 1_700_000_000L, 1_700_000_200L, 150);
    insertDailyMission(111L, "daily_unclaimed_null", "2026-12-29", 1_700_000_000L, null, 500);
    insertDailyMission(111L, "daily_unclaimed_zero", "2026-12-29", 1_700_000_000L, 0L, 400);

    Session player = offlineSession(111, 1011);
    long goldBefore = queryGold(111);
    byte[] freeStep3 = new PacketWriter().u32(1).u32(3).toByteArray();
    Map<String, Object> ov = invokeDirect(player, 111, OP_REWARD, freeStep3);
    check(
        intVal(ov, "Result") == BattlePassRewardService.RESULT_OK
            && Boolean.TRUE.equals(ov.get("RewardGranted")),
        "0x9ECF auto-advances unlocked_step from p4_daily_mission and grants grade=1 step=3");
    check(queryGold(111) > goldBefore, "auto-advanced free claim credits gold");
    check(
        countRows("SELECT unlocked_step FROM battle_pass_progress WHERE character_id=111 AND season_id='S1'")
            == 3,
        "battle_pass_progress.unlocked_step persisted as 3");
    check(
        countRows("SELECT max_unlocked_grade FROM battle_pass_progress WHERE character_id=111 AND season_id='S1'")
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

    Map<String, Object> dup = invokeDirect(player, 111, OP_REWARD, freeStep3);
    check(
        intVal(dup, "Result") == BattlePassRewardService.RESULT_ALREADY_CLAIMED
            && Boolean.TRUE.equals(dup.get("DuplicateClaim")),
        "auto-advanced claim remains idempotent");

    byte[] paidStep3 = new PacketWriter().u32(2).u32(3).toByteArray();
    Map<String, Object> paidDenied = invokeDirect(player, 111, OP_REWARD, paidStep3);
    check(
        intVal(paidDenied, "Result") == BattlePassRewardService.RESULT_GRADE_LOCKED
            && Boolean.FALSE.equals(paidDenied.get("RewardGranted")),
        "unpaid player with daily points still rejected on grade=2");

    byte[] freeStep4 = new PacketWriter().u32(1).u32(4).toByteArray();
    Map<String, Object> stepDenied = invokeDirect(player, 111, OP_REWARD, freeStep4);
    check(
        intVal(stepDenied, "Result") == BattlePassRewardService.RESULT_STEP_LOCKED,
        "step beyond derived daily step still returns RESULT_STEP_LOCKED");
  }

  private void testRoyalSelectSyncsDailyPointsAndPush() throws Exception {
    ensureDailyMissionTable();
    insertDailyMission(112L, "daily_r1", "2026-12-29", 1_700_000_000L, 1_700_000_300L, 520);
    dao.grantEntitlement(112, "battle_pass:4001", 1, 0L);
    Session royalUser = offlineSession(112, 1012);

    Map<String, Object> royalOv = invokeDirect(royalUser, 112, OP_ROYAL, EMPTY);
    check(intVal(royalOv, "Result") == 0, "0xF250 succeeds for entitled character 112");
    check(
        countRows("SELECT unlocked_step FROM battle_pass_progress WHERE character_id=112 AND season_id='S1'")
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
    check(longVal(decodedPreClaim, "RoyalOidPlayer") == 112L, "0xF250 0xF95E RoyalOidPlayer=112");
    check(longVal(decodedPreClaim, "SeasonExpiry") > 0L, "0xF250 0xF95E SeasonExpiry > 0");

    byte[] paidStep5 = new PacketWriter().u32(2).u32(5).toByteArray();
    Map<String, Object> claimOv = invokeDirect(royalUser, 112, OP_REWARD, paidStep5);
    check(
        intVal(claimOv, "Result") == BattlePassRewardService.RESULT_OK
            && Boolean.TRUE.equals(claimOv.get("RewardGranted")),
        "paid grade=2 step=5 claim succeeds immediately after 0xF250 daily sync");
    Packet facadePush = P12ProgressionMiscService.buildSyncBattlePassPush(dao, 112L);
    check(facadePush.opcode() == 0xF95E, "P12ProgressionMiscService facade emits 0xF95E");
    verifySyncBattlePassWire(facadePush.body(), 520L, 2L, Map.of(2, 5), 112L);
  }

  private void testDailySyncMonotonicNonRegression() throws Exception {
    ensureDailyMissionTable();
    BattlePassRewardService.advanceProgress(dao, 113, BattlePassRewardService.DEFAULT_SEASON, 10);
    insertDailyMission(113L, "daily_m1", "2026-12-29", 1_700_000_000L, 1_700_000_400L, 200);
    BattlePassRewardService.DailySyncResult synced =
        BattlePassRewardService.syncProgressFromDailyTodo(dao, 113L, null);
    check(
        synced.bpPoints() == 200 && synced.unlockedStep() == 10,
        "daily sync must never regress unlocked_step below existing 10");
    check(
        countRows("SELECT unlocked_step FROM battle_pass_progress WHERE character_id=113 AND season_id='S1'")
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
