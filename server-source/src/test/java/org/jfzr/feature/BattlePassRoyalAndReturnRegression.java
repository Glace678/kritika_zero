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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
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
      for (int id = 101; id <= 115; id++) {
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
    testExpiredOrDepletedEntitlementBlocksPaidClaim();
    testExpiredEntitlementBlocksPreferenceFallback();
    testRoyalNotUnlockedBlocksPaidClaim();
    testRoyalActivationBindsActiveSeasonAndRejectsNoActiveSeason();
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

  private void testExpiredOrDepletedEntitlementBlocksPaidClaim() throws Exception {
    long now = System.currentTimeMillis();
    Session expiredUser = offlineSession(110, 1010);
    dao.grantEntitlement(110, "battle_pass:4001", 1, now + 3_600_000L);
    Map<String, Object> royalReply = decodeSingleReply(expiredUser, OP_ROYAL, EMPTY);
    check(intVal(royalReply, "Result") == 0, "timed entitlement activates royal before expiry");
    BattlePassRewardService.advanceProgress(dao, 110, BattlePassRewardService.DEFAULT_SEASON, 5);
    execUpdate(
        "UPDATE p12_cashshop_entitlement SET expires_at=? "
            + "WHERE character_id=110 AND product_key='battle_pass:4001'",
        now - 60_000L);

    long goldBefore = queryGold(110);
    byte[] paidReq = new PacketWriter().u32(2).u32(5).toByteArray();
    Map<String, Object> expiredPaid = invokeDirect(expiredUser, 110, OP_REWARD, paidReq);
    check(
        intVal(expiredPaid, "Result") == BattlePassRewardService.RESULT_GRADE_LOCKED
            && Boolean.FALSE.equals(expiredPaid.get("RewardGranted")),
        "expired entitlement blocks 0x9ECF grade=2 with RESULT_GRADE_LOCKED");
    check(queryGold(110) == goldBefore, "expired entitlement leaves gold unchanged");
    check(
        countRows(
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                    + "WHERE character_id=110")
            == 0,
        "expired entitlement leaves inventory unchanged");
    check(
        countRows(
                "SELECT count(*) FROM progression_reward_claim "
                    + "WHERE character_id=110 AND reward_key='S1_g2_s5'")
            == 0,
        "expired entitlement writes no progression_reward_claim row");

    byte[] freeReq = new PacketWriter().u32(1).u32(1).toByteArray();
    Map<String, Object> freeAfterExpiry = invokeDirect(expiredUser, 110, OP_REWARD, freeReq);
    check(
        intVal(freeAfterExpiry, "Result") == 0
            && Boolean.TRUE.equals(freeAfterExpiry.get("RewardGranted")),
        "expired entitlement still allows free grade=1 claim");
    check(queryGold(110) > goldBefore, "free grade=1 after expiry credits gold");

    Session depletedUser = offlineSession(111, 1011);
    dao.grantEntitlement(111, "battle_pass:4002", 1, 0L);
    Map<String, Object> depletedRoyal = decodeSingleReply(depletedUser, OP_ROYAL, EMPTY);
    check(intVal(depletedRoyal, "Result") == 0, "entitlement activates royal before quantity=0");
    BattlePassRewardService.advanceProgress(dao, 111, BattlePassRewardService.DEFAULT_SEASON, 5);
    execUpdate(
        "UPDATE p12_cashshop_entitlement SET quantity=0 "
            + "WHERE character_id=111 AND product_key='battle_pass:4002'",
        null);
    long gold111Before = queryGold(111);
    Map<String, Object> depletedPaid = invokeDirect(depletedUser, 111, OP_REWARD, paidReq);
    check(
        intVal(depletedPaid, "Result") == BattlePassRewardService.RESULT_GRADE_LOCKED
            && Boolean.FALSE.equals(depletedPaid.get("RewardGranted")),
        "quantity=0 entitlement blocks 0x9ECF grade=2 with RESULT_GRADE_LOCKED");
    check(queryGold(111) == gold111Before, "quantity=0 entitlement leaves gold unchanged");
    check(
        countRows(
                "SELECT count(*) FROM progression_reward_claim "
                    + "WHERE character_id=111 AND reward_key='S1_g2_s5'")
            == 0,
        "quantity=0 entitlement writes no progression_reward_claim row");
  }

  private void testExpiredEntitlementBlocksPreferenceFallback() throws Exception {
    Session user = offlineSession(112, 1012);
    dao.grantEntitlement(112, "battle_pass:4003", 1, System.currentTimeMillis() - 60_000L);
    dao.putPreference(112, "battle_pass_purchased", "true");
    Map<String, Object> reply = decodeSingleReply(user, OP_ROYAL, EMPTY);
    check(
        intVal(reply, "Result") == 1,
        "expired entitlement must not fall back to battle_pass_purchased preference");
    check(longVal(reply, "RoyalPlayerSerial") == 0L, "blocked fallback RoyalPlayerSerial=0");
    check(
        countRows(
                "SELECT count(*) FROM p12_progression_state "
                    + "WHERE character_id=112 AND state_key='battle_pass_royal'")
            == 0,
        "blocked fallback writes no battle_pass_royal row");
    check(
        countRows("SELECT count(*) FROM battle_pass_progress WHERE character_id=112") == 0,
        "blocked fallback writes no battle_pass_progress row");
  }

  private void testRoyalNotUnlockedBlocksPaidClaim() throws Exception {
    Session user = offlineSession(113, 1013);
    BattlePassRewardService.unlockGrade(dao, 113, BattlePassRewardService.DEFAULT_SEASON, 2, false);
    BattlePassRewardService.advanceProgress(dao, 113, BattlePassRewardService.DEFAULT_SEASON, 5);
    long goldBefore = queryGold(113);
    byte[] paidReq = new PacketWriter().u32(2).u32(5).toByteArray();
    Map<String, Object> claim = invokeDirect(user, 113, OP_REWARD, paidReq);
    check(
        intVal(claim, "Result") == BattlePassRewardService.RESULT_GRADE_LOCKED
            && Boolean.FALSE.equals(claim.get("RewardGranted")),
        "royal_unlocked=0 blocks 0x9ECF grade=2 with RESULT_GRADE_LOCKED");
    check(queryGold(113) == goldBefore, "royal_unlocked=0 leaves gold unchanged");
    check(
        countRows(
                "SELECT count(*) FROM progression_reward_claim "
                    + "WHERE character_id=113 AND reward_key='S1_g2_s5'")
            == 0,
        "royal_unlocked=0 writes no progression_reward_claim row");
  }

  private void testRoyalActivationBindsActiveSeasonAndRejectsNoActiveSeason() throws Exception {
    BattlePassRewardService.configureSeason(dao, "S1", false, 100, 2);
    BattlePassRewardService.configureSeason(dao, "S2", true, 100, 2);

    Session season2User = offlineSession(114, 1014);
    dao.grantEntitlement(114, "battle_pass:5001", 1, 0L);
    Map<String, Object> s2Royal = decodeSingleReply(season2User, OP_ROYAL, EMPTY);
    check(intVal(s2Royal, "Result") == 0, "0xF250 succeeds when S2 is active");
    check(longVal(s2Royal, "RoyalPlayerSerial") == 1014L, "S2 0xF250 RoyalPlayerSerial");
    check(
        countRows(
                "SELECT royal_unlocked FROM battle_pass_progress "
                    + "WHERE character_id=114 AND season_id='S2'")
            == 1,
        "0xF250 writes royal_unlocked=1 for active season S2");
    check(
        countRows(
                "SELECT max_unlocked_grade FROM battle_pass_progress "
                    + "WHERE character_id=114 AND season_id='S2'")
            == BattlePassRewardService.PAID_GRADE,
        "0xF250 writes max_unlocked_grade=2 for active season S2");
    check(
        countRows(
                "SELECT count(*) FROM battle_pass_progress "
                    + "WHERE character_id=114 AND season_id='S1'")
            == 0,
        "0xF250 must not write inactive season S1");

    BattlePassRewardService.advanceProgress(dao, 114, "S2", 5);
    long gold114Before = queryGold(114);
    byte[] paidReq = new PacketWriter().u32(2).u32(5).toByteArray();
    Map<String, Object> s2Claim = invokeDirect(season2User, 114, OP_REWARD, paidReq);
    check(
        intVal(s2Claim, "Result") == 0 && Boolean.TRUE.equals(s2Claim.get("RewardGranted")),
        "0x9ECF grade=2 succeeds on active season S2");
    check(queryGold(114) > gold114Before, "S2 paid claim credits gold");
    check(
        countRows(
                "SELECT count(*) FROM progression_reward_claim "
                    + "WHERE character_id=114 AND reward_key='S2_g2_s5'")
            == 1,
        "S2 paid claim records S2_g2_s5");

    BattlePassRewardService.configureSeason(dao, "S2", false, 100, 2);
    Session noSeasonUser = offlineSession(115, 1015);
    dao.grantEntitlement(115, "battle_pass:5002", 1, 0L);
    Map<String, Object> inactiveReply = decodeSingleReply(noSeasonUser, OP_ROYAL, EMPTY);
    check(intVal(inactiveReply, "Result") == 1, "0xF250 rejected when no season is active");
    check(longVal(inactiveReply, "RoyalPlayerSerial") == 0L, "inactive season RoyalPlayerSerial=0");
    check(
        countRows(
                "SELECT count(*) FROM p12_progression_state "
                    + "WHERE character_id=115 AND state_key='battle_pass_royal'")
            == 0,
        "inactive season writes no battle_pass_royal row");
    check(
        countRows("SELECT count(*) FROM battle_pass_progress WHERE character_id=115") == 0,
        "inactive season writes no battle_pass_progress row");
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
