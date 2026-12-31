// 【模块职责】验证 Loop G11 金钻交易所、赛事竞猜、幸运数字、商城持久化配额与资产守恒闭环。
// 【上游入口与下游输出】在隔离临时 SQLite 上直接分发 P12 协议并回查主表、托管表、复式账本与配额表。
// 【线程模型与不变量】单测独占临时库，验证托管守恒、封盘拒注、原子派彩防重领、灯笼词条锁定扣费与无套利环。
// 【安全修改指南】以 java -ea LoopG11EconomyRegression 运行，不得读写正式玩家存档或篡改原版经济数值。

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.zenith.EconomyWriteReplayGuard;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class LoopG11EconomyRegression {
  private static int assertions;

  private LoopG11EconomyRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("LoopG11EconomyRegression failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("g11-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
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

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long[] wallet(Database db, int charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold, dia FROM game_character WHERE id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return new long[] {rs.getLong(1), rs.getLong(2)};
      }
    }
  }

  private static Map<String, Object> dispatch(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    if (sink.isEmpty()) {
      return Map.of();
    }
    if (opcode == P12EconomyService.OP_BETTING_INFO) {
      return decodeBettingInfoReply(sink.get(0).body());
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static Map<String, Object> decodeBettingInfoReply(byte[] body) {
    PacketReader r = new PacketReader(body);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("Type", (int) r.u32());
    out.put("TotalTicketCount", r.u32());
    out.put("MyBettedTicketCount", r.u32());
    out.put("MyBettableTicketCount", r.u32());
    out.put("BettingState", (int) r.u32());
    check(r.u16() == 38225 && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "BettingCaseList header");
    int count = (int) r.u32();
    for (int i = 0; i < count; i++) {
      check(r.u16() == P12BinaryWireCodec.itemTag16(i)
          && r.u16() == P12EconomyService.BETTING_CASE_ENTRY_TYPE16, "BettingCaseList elem#" + i);
      r.u32();
      r.u32();
      r.u64();
      r.u32();
    }
    out.put("WinCaseIndex", r.u64());
    int w1 = r.u16();
    r.bytes(w1 * 2);
    int w2 = r.u16();
    r.bytes(w2 * 2);
    out.put("IsWin", r.u8() == 1);
    out.put("MyBettingTicketCount", r.u32());
    out.put("RewardRate", Double.longBitsToDouble(r.u64()));
    out.put("RewardTicketCount", r.u32());
    out.put("ReturnTicketCount", r.u32());
    out.put("RewardTicketFeeCount", r.u32());
    check(r.remaining() == 0, "0xBCE9 reply fully consumed");
    return out;
  }

  private static void seedBaseSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE cash_product(product_id TEXT PRIMARY KEY, oid_product INTEGER,"
        + " price_point INTEGER, discount_price INTEGER DEFAULT 0, on_shelf INTEGER,"
        + " is_cash_usable INTEGER, is_gold_usable INTEGER DEFAULT 0,"
        + " purchase_limit INTEGER DEFAULT 0, account_max_quantity INTEGER DEFAULT 0)");
    exec(db, "CREATE TABLE cash_purchase_log(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " account_id INTEGER, character_id INTEGER, product_id TEXT,"
        + " price_point INTEGER, cash_point_after INTEGER, result TEXT)");
    exec(db, "CREATE TABLE p12_lucky_config(round_id INTEGER PRIMARY KEY,"
        + " min_number INTEGER, max_number INTEGER, draw_cost_gold INTEGER, active INTEGER)");
    exec(db, "INSERT INTO account VALUES(1,'Alice',5000,0),(2,'Bob',5000,0),(3,'Carol',5000,0),(4,'Dave',5000,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'Alice',10000,500,NULL,'now'),"
        + "(102,2,'Bob',10000,500,NULL,'now'),"
        + "(103,3,'Carol',10000,500,NULL,'now'),"
        + "(104,4,'Dave',10000,500,NULL,'now')");
  }

  private static void verifyCashExchangeLoop(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    Session bob = makeSession(102, 2L, "Bob");
    long[] a0 = wallet(db, 101);
    long[] b0 = wallet(db, 102);

    // 1. Register 1000 gold for 100 dia (24h)
    Map<String, Object> reg = dispatch(db, alice, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
        new PacketWriter().u32(1000).u32(100).u32(24).toByteArray());
    long order1 = ((Number) reg.get("CashExchangeSerial")).longValue();
    check(order1 > 0L, "exchange register creates order");
    check(wallet(db, 101)[0] == a0[0] - 1000L, "register escrows 1000 gold");
    check(P12EconomyService.listActiveCashExchangeOrders(dao, 101, false).size() == 1, "active order listed");

    // 2. Reject bad-ratio partial buy (400 gold, 39 dia)
    Map<String, Object> badPartial = dispatch(db, bob, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(order1).u32(400).u32(39).toByteArray());
    check(((Number) badPartial.get("Result")).intValue() == 1, "non-proportional partial buy rejected");
    check(wallet(db, 102)[0] == b0[0] && wallet(db, 102)[1] == b0[1], "rejected partial leaves buyer untouched");

    // 3. Valid partial buy (400 gold, 40 dia)
    Map<String, Object> okPartial = dispatch(db, bob, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(order1).u32(400).u32(40).toByteArray());
    check(((Number) okPartial.get("Result")).intValue() == 0, "exact-ratio partial buy succeeds");
    long[] a1 = wallet(db, 101);
    long[] b1 = wallet(db, 102);
    check(P12EconomyService.verifyCashExchangeConservation(
        a0[0], a0[1], b0[0], b0[1], a1[0], a1[1], b1[0], b1[1], 600L, 0L),
        "partial fill conserves gold+dia+escrow");
    Map<String, Object> buyInfo = dispatch(db, bob, P12EconomyService.OP_CASH_EXCHANGE_BUY_INFO, new byte[0]);
    check(((Number) buyInfo.get("Gold")).longValue() == 600L
        && ((Number) buyInfo.get("SalePrice")).longValue() == 60L,
        "0xC843 reports real remaining gold=600, dia=60");

    // 4. Full match of remaining (600 gold, 60 dia) + replay block
    Map<String, Object> okFinal = dispatch(db, bob, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(order1).u32(600).u32(60).toByteArray());
    check(((Number) okFinal.get("Result")).intValue() == 0, "remaining partial fills to MATCHED");
    Map<String, Object> replay = dispatch(db, bob, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(order1).u32(600).u32(60).toByteArray());
    check(((Number) replay.get("Result")).intValue() == 1, "matched order replay rejected");
    long[] a2 = wallet(db, 101);
    long[] b2 = wallet(db, 102);
    check(P12EconomyService.verifyCashExchangeConservation(
        a0[0], a0[1], b0[0], b0[1], a2[0], a2[1], b2[0], b2[1], 0L, 0L),
        "completed order conserves total gold and dia");

    // 5. Partial fill then cancel refunds exact remainder (700 gold)
    Map<String, Object> reg2 = dispatch(db, alice, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
        new PacketWriter().u32(1000).u32(100).u32(24).toByteArray());
    long order2 = ((Number) reg2.get("CashExchangeSerial")).longValue();
    check(((Number) dispatch(db, bob, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(order2).u32(300).u32(30).toByteArray()).get("Result")).intValue() == 0,
        "partial 300/30 before cancel");
    long goldBeforeCancel = wallet(db, 101)[0];
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER,
        new PacketWriter().u64(order2).toByteArray()).get("Result")).intValue() == 0,
        "cancel after partial succeeds");
    check(wallet(db, 101)[0] == goldBeforeCancel + 700L, "cancel refunds exact 700 remaining gold");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER,
        new PacketWriter().u64(order2).toByteArray()).get("Result")).intValue() == 1,
        "duplicate cancel rejected");

    // 6. Stale order expiration sweep refunds escrowed gold and balances ledger
    Map<String, Object> reg3 = dispatch(db, alice, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
        new PacketWriter().u32(500).u32(50).u32(1).toByteArray());
    long order3 = ((Number) reg3.get("CashExchangeSerial")).longValue();
    long goldBeforeExpire = wallet(db, 101)[0];
    long futureMs = System.currentTimeMillis() + 7_200_000L;
    int swept = P12EconomyService.expireCashExchangeOrders(dao, futureMs);
    check(swept == 1, "expired 1 stale order");
    check(wallet(db, 101)[0] == goldBeforeExpire + 500L, "expiration refunds 500 escrowed gold");
    check(P12EconomyService.expireCashExchangeOrders(dao, futureMs) == 0, "second sweep does not double-refund");
    check(((Number) dispatch(db, bob, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(order3).u32(500).u32(50).toByteArray()).get("Result")).intValue() == 1,
        "expired order cannot be purchased");
    check(queryLong(db, "SELECT COUNT(*) FROM economy_cash_escrow") == 0L, "escrow table clean after sweep");
    check(queryLong(db, "SELECT COUNT(*) FROM (SELECT tx_id,pair_no FROM economy_double_entry_journal"
        + " GROUP BY tx_id,pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0)") == 0L,
        "double-entry journal strictly balanced");
  }

  private static void verifyBettingLoop(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    Session bob = makeSession(102, 2L, "Bob");
    Session carol = makeSession(103, 3L, "Carol");
    Session dave = makeSession(104, 4L, "Dave");
    long aliceBefore = wallet(db, 101)[0];
    long bobBefore = wallet(db, 102)[0];
    long carolBefore = wallet(db, 103)[0];
    long daveBefore = wallet(db, 104)[0];

    P12EconomyService.openBettingRound(dao, 10, System.currentTimeMillis() + 60_000L, 500);
    check(((Number) dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(1000).toByteArray()).get("Result")).intValue() == 0, "Alice bets 1000 opt1");
    check(((Number) dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u32(3000).toByteArray()).get("Result")).intValue() == 0, "Bob bets 3000 opt2");
    check(((Number) dispatch(db, carol, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(1000).toByteArray()).get("Result")).intValue() == 0, "Carol bets 1000 opt1");

    var pool = P12EconomyService.loadBettingPoolSummary(dao, 10, 101);
    check(pool.totalPoolStake() == 5000L && pool.totalTickets() == 3 && pool.myStake() == 1000L,
        "real betting pool totals accurate");
    Map<String, Object> info = dispatch(db, alice, P12EconomyService.OP_BETTING_INFO, new byte[0]);
    check(((Number) info.get("TotalTicketCount")).longValue() == 3L
        && ((Number) info.get("MyBettedTicketCount")).longValue() == 1L,
        "0xBCE9 reflects real total and personal ticket counts");

    // Close round (封盘) -> reject late bet
    P12EconomyService.closeBettingRound(dao, 10);
    check(((Number) dispatch(db, dave, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(500).toByteArray()).get("Result")).intValue() == 1,
        "closed round rejects late bet");
    check(wallet(db, 104)[0] == daveBefore, "rejected late bet leaves wallet untouched");

    // Reject claim before settlement
    check(Boolean.FALSE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]).get("IsSucceeded")),
        "cannot claim before round settled");

    // Settle round: option 1 wins -> distributable = 5000 - 250 = 4750, each opt1 1000 stake gets 2375
    P12EconomyService.settleBettingRound(dao, 10, 1, "ChampionA");
    check(Boolean.TRUE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]).get("IsSucceeded")),
        "Alice claims winning payout");
    check(wallet(db, 101)[0] == aliceBefore - 1000L + 2375L, "Alice received exact 2375 parimutuel payout");
    check(Boolean.FALSE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]).get("IsSucceeded")),
        "Alice double-claim blocked");
    check(wallet(db, 101)[0] == aliceBefore - 1000L + 2375L, "Alice wallet unchanged after double-claim");

    check(Boolean.TRUE.equals(dispatch(db, carol, P12EconomyService.OP_BETTING_REWARD, new byte[0]).get("IsSucceeded")),
        "Carol claims winning payout");
    check(wallet(db, 103)[0] == carolBefore - 1000L + 2375L, "Carol received exact 2375 payout");

    check(Boolean.FALSE.equals(dispatch(db, bob, P12EconomyService.OP_BETTING_REWARD, new byte[0]).get("IsSucceeded")),
        "Bob losing ticket receives no payout");
    check(wallet(db, 102)[0] == bobBefore - 3000L, "Bob wallet unchanged on losing claim");
    check(P12EconomyService.verifyBettingPoolConservation(5000L, 4750L, 250L), "betting pool conserved");
  }

  private static void verifyLuckyNumbersLoop(Database db, P12WaveStateDao dao) throws Exception {
    exec(db, "INSERT INTO p12_lucky_config VALUES(20, 1, 100, 100, 1)");
    Session alice = makeSession(101, 1L, "Alice");
    Session bob = makeSession(102, 2L, "Bob");
    long aliceGold = wallet(db, 101)[0];

    // Pick valid & out-of-range
    Map<String, Object> badPick = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 101, alice, "LuckyNumbersSystem",
        new Packet(P12EconomyService.OP_LUCKY_CHANGE_NUMBER, new PacketWriter().u32(999).toByteArray()), badPick);
    check(Integer.valueOf(1).equals(badPick.get("Result")), "out-of-range lucky pick rejected");

    // Lantern draw + lantern affix lock cost deduction
    Map<String, Object> lanternDraw = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 101, alice, "LuckyNumbersSystem",
        new Packet(P12EconomyService.OP_LUCKY_DRAW_LANTERN, new byte[0]), lanternDraw);
    check(lanternDraw.get("Number") instanceof Long, "lantern draw succeeded");
    check(wallet(db, 101)[0] == aliceGold - 100L, "lantern draw deducted 100 gold");

    Map<String, Object> fixOut = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 101, alice, "LuckyNumbersSystem",
        new Packet(P12EconomyService.OP_LUCKY_FIX_AFFIX, new PacketWriter().u32(1).toByteArray()), fixOut);
    check(Boolean.TRUE.equals(fixOut.get("IsFixed")), "lantern affix lock succeeded");
    check(wallet(db, 101)[0] == aliceGold - 200L, "lantern affix lock deducted 100 gold");

    Map<String, Object> rerollOut = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 101, alice, "LuckyNumbersSystem",
        new Packet(P12EconomyService.OP_LUCKY_REROLL_AFFIX, new byte[0]), rerollOut);
    check(((Number) rerollOut.get("RerollCount")).longValue() == 1L, "reroll incremented RerollCount");
    check(wallet(db, 101)[0] == aliceGold - 300L, "reroll deducted 100 gold");

    // Insufficient gold blocks lantern affix lock
    exec(db, "UPDATE game_character SET gold = 50 WHERE id = 102");
    exec(db, "INSERT INTO p12_lucky_numbers(character_id,round_id,numbers_csv,status,updated_at)"
        + " VALUES(102,20,'LANTERN:88','PICKED',1000)");
    Map<String, Object> poorLock = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 102, bob, "LuckyNumbersSystem",
        new Packet(P12EconomyService.OP_LUCKY_FIX_AFFIX, new PacketWriter().u32(1).toByteArray()), poorLock);
    check(Integer.valueOf(1).equals(poorLock.get("Result")), "insufficient gold rejects affix lock");
    check(wallet(db, 102)[0] == 50L, "rejected affix lock leaves gold untouched");

    // Real leaderboard query (lantern vs normal draw)
    exec(db, "INSERT INTO p12_lucky_numbers(character_id,round_id,numbers_csv,status,updated_at)"
        + " VALUES(103,20,'DRAW:77','PICKED',1000)");
    var lanternBoard = P12EconomyService.loadLuckyLeaderboard(dao, true, 10);
    var drawBoard = P12EconomyService.loadLuckyLeaderboard(dao, false, 10);
    check(lanternBoard.size() == 2, "lantern leaderboard returns 2 real entries");
    check(drawBoard.size() == 1 && drawBoard.get(0).characterId() == 103 && drawBoard.get(0).bestNumber() == 77L,
        "normal draw leaderboard returns Carol with bestNumber=77");
    Map<String, Object> rankReply = new LinkedHashMap<>();
    P12EconomyService.handleWave2(dao, 101, alice, "LuckyNumbersSystem",
        new Packet(P12EconomyService.OP_LUCKY_LANTERN_RANK, new byte[0]), rankReply);
    check(Boolean.TRUE.equals(rankReply.get("SyncUI"))
        && Integer.valueOf(2).equals(rankReply.get("_luckyRankCount")),
        "0xCA27 populates real lantern leaderboard count");
  }

  private static void verifyCashShopQuotas(Database db, P12WaveStateDao dao) throws Exception {
    exec(db, "INSERT INTO cash_product VALUES"
        + "('entitlement_c6d4',1001,200,0,1,1,0,0,0),"
        + "('entitlement_c6c4',1002,100,0,1,1,0,0,0),"
        + "('entitlement_e2c7',1003,150,0,1,1,0,0,0),"
        + "('entitlement_7e88',1004,150,0,1,1,0,0,0),"
        + "('entitlement_fd93',1005,150,0,1,1,0,0,0),"
        + "('entitlement_40',1006,300,0,1,1,0,0,0)");
    Session alice = makeSession(101, 1L, "Alice");
    long cashStart = queryLong(db, "SELECT cash_point FROM account WHERE id=1");

    // MultiPet one-time unlock (max 1)
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_MULTI_PET, new byte[0]).get("Result")).intValue() == 0,
        "1st MultiPet unlock succeeds");
    check(P12EconomyService.loadCashShopQuotaUsed(dao, 101, "multi_pet_unlock") == 1, "MultiPet quota persisted");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_MULTI_PET, new byte[0]).get("Result")).intValue() == 1,
        "2nd MultiPet unlock rejected by quota");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashStart - 200L,
        "rejected MultiPet did not deduct cash");

    // PlantSlot max 4
    for (int i = 0; i < 4; i++) {
      check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PLANT_SLOT, new byte[0]).get("Result")).intValue() == 0,
          "PlantSlot purchase " + (i + 1) + " succeeds");
    }
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PLANT_SLOT, new byte[0]).get("Result")).intValue() == 1,
        "5th PlantSlot purchase rejected by max=4 quota");

    // PlayerSlot, BankExpand, AvatarQuickSlotExpand persist quota
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT, new byte[0]).get("PremiumPlayerSlot")).longValue() == 1L,
        "PlayerSlot expands");
    dispatch(db, alice, P12EconomyService.OP_CASHSHOP_BANK_EXPAND, new byte[0]);
    dispatch(db, alice, P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS, new byte[0]);
    check(P12EconomyService.loadCashShopQuotaUsed(dao, 101, "premium_player_slot") == 1
        && P12EconomyService.loadCashShopQuotaUsed(dao, 101, "bank_expand") == 1
        && P12EconomyService.loadCashShopQuotaUsed(dao, 101, "avatar_quickslot_expand") == 1,
        "expansion quotas persisted");

    // PeriodPackage + 0x0353 CheckBuyable (official period package 121008436, 30 days)
    exec(db, "CREATE TABLE IF NOT EXISTS direct_purchase_product(oid_product INTEGER PRIMARY KEY,"
        + " product_id TEXT NOT NULL, product_name TEXT NOT NULL, item_count INTEGER NOT NULL DEFAULT 1,"
        + " price INTEGER NOT NULL, discount_price INTEGER NOT NULL DEFAULT 0,"
        + " category INTEGER NOT NULL DEFAULT 0, expire_product INTEGER NOT NULL DEFAULT 0,"
        + " usable_class INTEGER NOT NULL DEFAULT 0, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
        + " is_gold_usable INTEGER NOT NULL DEFAULT 0, is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
        + " account_max_quantity INTEGER NOT NULL DEFAULT 0, purchase_interval INTEGER NOT NULL DEFAULT 0,"
        + " limit_week TEXT NOT NULL DEFAULT '', limit_time TEXT NOT NULL DEFAULT '',"
        + " sale_period_start TEXT NOT NULL DEFAULT '', sale_period_end TEXT NOT NULL DEFAULT '',"
        + " limit_product_count INTEGER NOT NULL DEFAULT 0, sold_count INTEGER NOT NULL DEFAULT 0,"
        + " enabled INTEGER NOT NULL DEFAULT 1)");
    exec(db, "INSERT OR REPLACE INTO direct_purchase_product(oid_product,product_id,product_name,price,discount_price)"
        + " VALUES(121008436,'period_pkg_fuse_sub','PeriodPkg30d',300,300)");
    byte[] periodPkgBody = new PacketWriter().u32(121008436).toByteArray();
    Map<String, Object> beforeBuyable = dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, periodPkgBody);
    check(((Number) beforeBuyable.get("Result")).intValue() == 0
        && ((Number) beforeBuyable.get("RemainDate")).longValue() == 0L,
        "0x0353 buyable before period package purchase");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, periodPkgBody).get("Result")).intValue() == 0,
        "1st PeriodPackage purchase succeeds");
    Map<String, Object> afterBuyable = dispatch(db, alice, P12EconomyService.OP_CASHSHOP_CHECK_BUYABLE, periodPkgBody);
    check(((Number) afterBuyable.get("Result")).intValue() == 1
        && ((Number) afterBuyable.get("RemainDate")).longValue() == 30L,
        "0x0353 reports active period package with RemainDate=30");
    long cashAfterPeriod = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
    check(((Number) dispatch(db, alice, P12EconomyService.OP_CASHSHOP_PERIOD_PKG, periodPkgBody).get("Result")).intValue() == 1,
        "duplicate active PeriodPackage rejected");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashAfterPeriod,
        "rejected PeriodPackage did not deduct cash");
  }

  private static void verifyArbitrageAudit(Database db) throws Exception {
    P12ContentCatalogDao.applyContentSchema(db);
    exec(db, "INSERT OR REPLACE INTO p12_content_item_price VALUES('FairPotion','Item.xml','NORMAL',1,50,200,1)");
    exec(db, "INSERT OR REPLACE INTO p12_content_shop_item VALUES('s:1','NPC','FairPotion','ITEM',200,1,'Shop.xml')");
    P12EconomyService.clearArbitrageCache(db);
    var fair = P12EconomyService.auditRuntimeShopArbitrage(new P12ContentCatalogDao(db));
    check(fair.offersAudited() == 1 && !fair.arbitrageDetected(), "fair shop has zero arbitrage cycle");
  }

  private static Session makeOnlineSession(EmbeddedChannel ch, int charId, long accountId, String name) {
    Session s = new Session("g11-online-" + charId, ch, Stage.GAME);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    s.villageEntry(true);
    return s;
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int seq) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) (seq & 0xFF);
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int crc = 0;
    for (int i = 0; i < frame.length - 2; i++) {
      crc ^= Byte.toUnsignedInt(frame[i]) << 8;
      for (int bit = 0; bit < 8; bit++) {
        crc = ((crc << 1) ^ ((crc & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (crc >>> 8);
    body[payload.length + 2] = (byte) crc;
    return body;
  }

  private static void verifyOnlineBettingReplayGuard(Database db, P12WaveStateDao dao) throws Exception {
    P12EconomyService.openBettingRound(dao, 9201, System.currentTimeMillis() + 60_000L, 500);
    byte[] betPayload = new PacketWriter().u32(1).u32(100).toByteArray();
    EmbeddedChannel ch1 = new EmbeddedChannel();
    EmbeddedChannel ch2 = new EmbeddedChannel();
    EmbeddedChannel ch3 = new EmbeddedChannel();
    String prevTtl = System.getProperty(EconomyWriteReplayGuard.TTL_PROPERTY);
    try {
      System.setProperty(EconomyWriteReplayGuard.TTL_PROPERTY, "80");
      Session online = makeOnlineSession(ch1, 101, 1L, "Alice");
      long gold0 = queryLong(db, "SELECT gold FROM game_character WHERE id=101");

      // 在线裸包与篡改 CRC16 拒绝
      check(((Number) dispatch(db, online, P12EconomyService.OP_BETTING_REQUEST, betPayload)
          .get("Result")).intValue() == 1, "online bare 0x30A2 rejected");
      byte[] badBet = wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, betPayload, 1);
      badBet[badBet.length - 1] ^= 0x11;
      check(((Number) dispatch(db, online, P12EconomyService.OP_BETTING_REQUEST, badBet)
          .get("Result")).intValue() == 1, "online tampered CRC16 0x30A2 rejected");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == gold0,
          "invalid online 0x30A2 leaves gold unchanged");

      // 交替序号 1 -> 2 -> 1 拦截
      byte[] betSeq1 = wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, betPayload, 1);
      byte[] betSeq2 = wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, betPayload, 2);
      check(((Number) dispatch(db, online, P12EconomyService.OP_BETTING_REQUEST, betSeq1)
          .get("Result")).intValue() == 0, "online 0x30A2 seq=1 accepted");
      check(((Number) dispatch(db, online, P12EconomyService.OP_BETTING_REQUEST, betSeq2)
          .get("Result")).intValue() == 0, "online 0x30A2 seq=2 accepted");
      long goldAfter2 = queryLong(db, "SELECT gold FROM game_character WHERE id=101");
      check(goldAfter2 == gold0 - 200L, "two online bets deducted 200 gold");
      check(((Number) dispatch(db, online, P12EconomyService.OP_BETTING_REQUEST, betSeq1)
          .get("Result")).intValue() == 1, "alternating replay 0x30A2 seq 1->2->1 rejected");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == goldAfter2,
          "alternating replay 0x30A2 leaves gold unchanged");

      // 255 -> 0 -> 1 跨边界递进放行
      EconomyWriteReplayGuard.resetSession(online);
      for (int wrapSeq : new int[] {255, 0, 1}) {
        byte[] wrapPayload = new PacketWriter().u32(1).u32(101).toByteArray();
        check(((Number) dispatch(
            db, online, P12EconomyService.OP_BETTING_REQUEST,
            wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, wrapPayload, wrapSeq))
            .get("Result")).intValue() == 0, "wraparound 0x30A2 seq=" + wrapSeq + " accepted");
      }

      // 断线重连新建 Session 在短窗 TTL 内重放 seq=55 拦截，新 seq=56 与超 TTL 后 seq=55 放行
      byte[] betSeq55 = wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, betPayload, 55);
      check(((Number) dispatch(db, online, P12EconomyService.OP_BETTING_REQUEST, betSeq55)
          .get("Result")).intValue() == 0, "fresh 0x30A2 seq=55 accepted");
      long goldAfter55 = queryLong(db, "SELECT gold FROM game_character WHERE id=101");

      Session reconnected = makeOnlineSession(ch2, 101, 1L, "Alice");
      check(((Number) dispatch(db, reconnected, P12EconomyService.OP_BETTING_REQUEST, betSeq55)
          .get("Result")).intValue() == 1, "reconnect short-window replay 0x30A2 seq=55 rejected");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == goldAfter55,
          "reconnect replay 0x30A2 leaves gold unchanged");

      byte[] betSeq56 = wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, betPayload, 56);
      check(((Number) dispatch(db, reconnected, P12EconomyService.OP_BETTING_REQUEST, betSeq56)
          .get("Result")).intValue() == 0, "reconnect new seq=56 accepted");

      Thread.sleep(110L);
      Session reconnected3 = makeOnlineSession(ch3, 101, 1L, "Alice");
      check(((Number) dispatch(db, reconnected3, P12EconomyService.OP_BETTING_REQUEST, betSeq55)
          .get("Result")).intValue() == 0, "post-TTL 0x30A2 seq=55 accepted");

      // 结算后测试 0xAB57 领奖在线信封拒绝裸包、放行签名包并防重放
      P12EconomyService.settleBettingRound(dao, 9201, 1, "Alice");
      check(Boolean.FALSE.equals(dispatch(db, reconnected3, P12EconomyService.OP_BETTING_REWARD, new byte[0])
          .get("IsSucceeded")), "online bare 0xAB57 rejected");
      byte[] rewardSeq57 = wrapNativeEnvelope(P12EconomyService.OP_BETTING_REWARD, new byte[0], 57);
      check(Boolean.TRUE.equals(dispatch(db, reconnected3, P12EconomyService.OP_BETTING_REWARD, rewardSeq57)
          .get("IsSucceeded")), "valid online 0xAB57 seq=57 accepted");
      check(Boolean.FALSE.equals(dispatch(db, reconnected3, P12EconomyService.OP_BETTING_REWARD, rewardSeq57)
          .get("IsSucceeded")), "replayed online 0xAB57 seq=57 rejected");
    } finally {
      if (prevTtl == null) {
        System.clearProperty(EconomyWriteReplayGuard.TTL_PROPERTY);
      } else {
        System.setProperty(EconomyWriteReplayGuard.TTL_PROPERTY, prevTtl);
      }
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
      ch3.finishAndReleaseAll();
    }
  }

  public static void main(String[] args) throws Exception {
    String prevStockSync = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    Path dir = Files.createTempDirectory("jfzr-loop-g11-");
    Path dbPath = dir.resolve("g11.db");
    Database db = new Database(dbPath.toString());
    try {
      seedBaseSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      verifyCashExchangeLoop(db, dao);
      verifyBettingLoop(db, dao);
      verifyOnlineBettingReplayGuard(db, dao);
      verifyLuckyNumbersLoop(db, dao);
      verifyCashShopQuotas(db, dao);
      verifyArbitrageAudit(db);
      System.out.printf("{\"loopG11Assertions\":%d,\"status\":\"PASS\"}%n", assertions);
    } finally {
      if (prevStockSync == null) {
        System.clearProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
      } else {
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prevStockSync);
      }
      P12WaveRouter.shutdownBatchEngine(db);
      P12EconomyService.clearArbitrageCache(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }
}
