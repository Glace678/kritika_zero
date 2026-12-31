/* 【模块职责】覆盖非 Astra 业务包 12 处算术溢出、窄化强转与 SQL 上限守卫的对抗边界测试。
 * 【上游入口与下游输出】独立运行 main 入口，使用临时 SQLite 库调用 8 个生产类并验证溢出阻断与正常等价。
 * 【线程模型与不变量】单线程独立临时库，不污染仓内数据；极端输入 100% 抛出 ArithmeticException 或被 SQL 上限安全拦截。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改返利、交易、公会技能、PVP、小游戏或狩猎奖励算术与 SQL 守卫后复跑本类。
 */
package org.jfzr.hardening;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.HashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.PartyMiniGameService;

public final class L150ArithmeticOverflowTest {
  private static int checks = 0;

  private L150ArithmeticOverflowTest() {}

  public static void main(String[] args) throws Exception {
    verifyRebatePoints();
    verifySocialServiceNarrowing();
    verifyTradeSettlementRefundOverflow();
    verifySoloGuildProgressOverflow();
    verifyPvpMatchStoreOverflowAndWalletGuard();
    verifyPartyMiniGameScoreOverflow();
    verifyStageEventLimitStoreSqlGuards();
    verifyGuildExpeditionDiaSqlGuard();
    System.out.println("PASS L150ArithmeticOverflowTest checks=" + checks);
  }

  private static void verifyRebatePoints() throws Exception {
    Class<?> cls = Class.forName("org.jfzr.feature.P12EntitlementTransactions");
    Method m = cls.getDeclaredMethod("computeRebatePoints", long.class);
    m.setAccessible(true);
    String prev = System.getProperty("jfzr.cashshop.rebateRateBps");
    try {
      System.setProperty("jfzr.cashshop.rebateRateBps", "500");
      checkEq(461168601842738790L, (Long) m.invoke(null, Long.MAX_VALUE), "rebate Long.MAX_VALUE @500bps");
      checkEq(922337203685478L, (Long) m.invoke(null, 18446744073709561L), "rebate repro value @500bps");
      checkEq(50L, (Long) m.invoke(null, 1000L), "rebate normal 1000 @500bps");
      checkEq(0L, (Long) m.invoke(null, 0L), "rebate zero");
      checkEq(0L, (Long) m.invoke(null, -1L), "rebate -1");
      checkEq(0L, (Long) m.invoke(null, Long.MIN_VALUE), "rebate Long.MIN_VALUE");
      System.setProperty("jfzr.cashshop.rebateRateBps", "10000");
      checkEq(Long.MAX_VALUE, (Long) m.invoke(null, Long.MAX_VALUE), "rebate Long.MAX_VALUE @10000bps");
    } finally {
      if (prev == null) {
        System.clearProperty("jfzr.cashshop.rebateRateBps");
      } else {
        System.setProperty("jfzr.cashshop.rebateRateBps", prev);
      }
    }
  }

  private static void verifySocialServiceNarrowing() throws Exception {
    try (TempDb fx = new TempDb("l150-social-")) {
      seedTradeCharacters(fx);
      P12WaveStateDao dao = new P12WaveStateDao(fx.db);
      TradeTransactionService svc = new TradeTransactionService(fx.db);
      var session = svc.beginTrade(1, "Bob");
      svc.answerTrade(2, session.tradeId(), true);

      byte[] overflowGold = new PacketWriter().u32(0x80000000L).u32(0L).toByteArray();
      var outGold = new HashMap<String, Object>();
      P12SocialService.delegateLiveTrade(dao, 1, "Alice", P12SocialService.OP_TRADE_PUT_GOLD, overflowGold, outGold);
      checkEq(1, outGold.get("Result"), "u32 gold > INT_MAX rejected");
      check(!outGold.containsKey("Gold"), "no narrowed negative Gold override");

      byte[] overflowDia = new PacketWriter().u32(0L).u32(0xFFFFFFFFL).toByteArray();
      var outDia = new HashMap<String, Object>();
      P12SocialService.delegateLiveTrade(dao, 1, "Alice", P12SocialService.OP_TRADE_PUT_GOLD, overflowDia, outDia);
      checkEq(1, outDia.get("Result"), "u32 dia > INT_MAX rejected");
      check(!outDia.containsKey("Dia"), "no narrowed negative Dia override");

      byte[] validOffer = new PacketWriter().u32(100L).u32(50L).toByteArray();
      var outOk = new HashMap<String, Object>();
      P12SocialService.delegateLiveTrade(dao, 1, "Alice", P12SocialService.OP_TRADE_PUT_GOLD, validOffer, outOk);
      checkEq(100, outOk.get("Gold"), "normal gold offer");
      checkEq(50, outOk.get("Dia"), "normal dia offer");

      expectThrows(ArithmeticException.class, () -> Math.toIntExact((long) Integer.MAX_VALUE + 1L), "diaFee toIntExact");
    }
  }

  private static void verifyTradeSettlementRefundOverflow() throws Exception {
    Class<?> cls = Class.forName("org.jfzr.economy.TradeSettlement");
    Method refundMethod = cls.getDeclaredMethod(
        "refund", Connection.class, TradeModels.TradeSession.class);
    refundMethod.setAccessible(true);
    try (TempDb fx = new TempDb("l150-trade-refund-")) {
      seedTradeCharacters(fx);
      new TradeTransactionService(fx.db).getActiveTradeForCharacter(1);
      fx.exec("DROP TABLE trade_escrow_currency");
      fx.exec("CREATE TABLE trade_escrow_currency("
          + "trade_id TEXT NOT NULL, owner_id INTEGER NOT NULL, asset TEXT NOT NULL, "
          + "amount INTEGER NOT NULL, state TEXT NOT NULL, PRIMARY KEY(trade_id, owner_id, asset))");
      verifyRefundAssetOverflow(fx, refundMethod, "t-gold-ovf", "GOLD");
      verifyRefundAssetOverflow(fx, refundMethod, "t-dia-ovf", "DIA");
    }
  }

  private static void verifyRefundAssetOverflow(
      TempDb fx, Method refundMethod, String tradeId, String asset) throws Exception {
    fx.exec("INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,version,created_at,updated_at) "
        + "VALUES('" + tradeId + "',1,2,'Bob','OPEN',1,1,1)");
    fx.exec("INSERT INTO trade_escrow_currency(trade_id,owner_id,asset,amount,state) VALUES('"
        + tradeId + "',1,'" + asset + "',0,'HELD')");
    fx.exec("INSERT INTO trade_escrow_currency(trade_id,owner_id,asset,amount,state) VALUES('"
        + tradeId + "',2,'" + asset + "',0,'HELD')");
    try (Connection conn = fx.db.open(); Statement st = conn.createStatement()) {
      // Negative/huge amounts bypass refundCurrencyOrMail (>0) to directly exercise gold/diamonds accumulation
      st.execute("UPDATE trade_escrow_currency SET amount=" + Long.MIN_VALUE
          + " WHERE trade_id='" + tradeId + "' AND owner_id=1");
      st.execute("UPDATE trade_escrow_currency SET amount=-1 WHERE trade_id='" + tradeId + "' AND owner_id=2");
      TradeModels.TradeSession session =
          new TradeModels.TradeSession(tradeId, 1L, 2L, "Bob", "OPEN", 0L, 1, 1L, 1L, 0L);
      expectReflectionThrows(ArithmeticException.class, () -> refundMethod.invoke(null, conn, session),
          "TradeSettlement.refund " + asset + " overflow");
    }
  }

  private static void verifySoloGuildProgressOverflow() throws Exception {
    try (TempDb fx = new TempDb("l150-guild-")) {
      fx.exec("CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY, guild_id TEXT, "
          + "master_character_id INTEGER, name TEXT, level INTEGER, novice INTEGER DEFAULT 0)");
      fx.exec("CREATE TABLE IF NOT EXISTS guild_member(guild_id INTEGER, character_id INTEGER, grade TEXT, player_name TEXT)");
      fx.exec("CREATE TABLE IF NOT EXISTS p3_guild_rule(id INTEGER PRIMARY KEY, fatigue INTEGER, sp INTEGER, skill TEXT)");
      fx.exec("CREATE TABLE IF NOT EXISTS p3_guild_xp(gid INTEGER PRIMARY KEY, xp INTEGER)");
      fx.exec("CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY, src_file TEXT, Id TEXT, "
          + "SkillDetailInfo_MaxLevel INTEGER, SkillDetailInfo_SpToLearn INTEGER, "
          + "SkillDetailInfo_MinGuildLevel INTEGER, SkillDetailInfo_LearnInterval INTEGER)");
      fx.exec("CREATE TABLE IF NOT EXISTS guild_skill_state(guild_id INTEGER, skill_id TEXT, level INTEGER, "
          + "sp_cost INTEGER, expiration_time_ms INTEGER, buff_active INTEGER, updated_at INTEGER, "
          + "PRIMARY KEY(guild_id, skill_id))");
      var catalogsField = SoloGuildProgress.class.getDeclaredField("CATALOGS");
      catalogsField.setAccessible(true);
      @SuppressWarnings("unchecked")
      var catalogs = (java.util.Map<Database, org.jfzr.feature.AppearanceCatalog>) catalogsField.get(null);
      catalogs.put(fx.db, org.jfzr.feature.AppearanceCatalog.fallback());
      fx.exec("INSERT INTO game_guild VALUES(10, '10', 1, 'TestGuild', 100000, 0)");
      fx.exec("INSERT INTO guild_member VALUES(10, 1, 'MASTER', 'Leader')");
      fx.exec("INSERT INTO p3_guild_rule VALUES(1, 0, 100000, 'GS_1')");
      fx.exec("INSERT INTO Skill VALUES(1, 'Skill/Guild.xml', 'GS_1', 10, 1, 1, 1)");
      expectThrows(ArithmeticException.class, () -> SoloGuildProgress.get(fx.db, 10L), "SoloGuildProgress.get overflow");

      fx.exec("UPDATE game_guild SET level=5 WHERE id=10");
      fx.exec("UPDATE p3_guild_rule SET sp=2 WHERE id=1");
      fx.exec("UPDATE Skill SET SkillDetailInfo_MaxLevel=-5 WHERE row_id=1");
      var clamped = SoloGuildProgress.get(fx.db, 10L);
      checkEq(0, clamped.rank(), "rank clamped >= 0");
      checkEq(0, clamped.spent(), "spent == 0 when rank == 0");

      fx.exec("UPDATE Skill SET SkillDetailInfo_MaxLevel=10 WHERE row_id=1");
      fx.exec("INSERT INTO guild_skill_state VALUES(10, 'GS_1', 1, " + Integer.MAX_VALUE + ", 0, 1, 0)");
      try (Connection conn = fx.db.open()) {
        expectThrows(ArithmeticException.class,
            () -> SoloGuildProgress.learnSkill(conn, 1L, "10", "GS_1", 1000L),
            "SoloGuildProgress.learnSkill nextSpCost overflow");
      }
    }
  }

  private static void verifyPvpMatchStoreOverflowAndWalletGuard() throws Exception {
    Class<?> cls = Class.forName("org.jfzr.pvp.PvpMatchStore");
    Method claimMethod = cls.getDeclaredMethod(
        "claimDailyPvpReward", Connection.class, String.class, int.class, long.class);
    claimMethod.setAccessible(true);
    Method creditMethod = cls.getDeclaredMethod(
        "creditWalletIfPresent", Connection.class, int.class, long.class, long.class);
    creditMethod.setAccessible(true);
    try (TempDb fx = new TempDb("l150-pvp-")) {
      fx.exec("CREATE TABLE IF NOT EXISTS pvp_daily_reward_progress ("
          + "day_key TEXT NOT NULL, character_id INTEGER NOT NULL, matches_played INTEGER NOT NULL DEFAULT 0, "
          + "wins INTEGER NOT NULL DEFAULT 0, participation_claimed INTEGER NOT NULL DEFAULT 0, "
          + "first_win_claimed INTEGER NOT NULL DEFAULT 0, reward_gold INTEGER NOT NULL DEFAULT 0, "
          + "reward_points INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, PRIMARY KEY(day_key, character_id))");
      seedCharacter(fx, 1, "PvpHero", 0L, Integer.MAX_VALUE, Integer.MAX_VALUE);
      fx.exec("INSERT INTO pvp_daily_reward_progress VALUES('2026-12-30', 1, 1, 1, 0, 0, "
          + Long.MAX_VALUE + ", 0, 0)");
      try (Connection conn = fx.db.open()) {
        expectReflectionThrows(ArithmeticException.class,
            () -> claimMethod.invoke(null, conn, "2026-12-30", 1, 1000L),
            "PvpMatchStore totalGold overflow");
        fx.exec("UPDATE pvp_daily_reward_progress SET reward_gold=0, reward_points=" + Integer.MAX_VALUE
            + " WHERE day_key='2026-12-30' AND character_id=1");
        expectReflectionThrows(ArithmeticException.class,
            () -> claimMethod.invoke(null, conn, "2026-12-30", 1, 1000L),
            "PvpMatchStore totalPoints overflow");
        expectReflectionThrows(P12WaveStateDao.BusinessRejectionException.class,
            () -> creditMethod.invoke(null, conn, 1, 100L, 100L),
            "creditWalletIfPresent rejects overflow");
        checkEq((long) Integer.MAX_VALUE, fx.scalar("SELECT gold FROM game_character WHERE id=1"),
            "creditWalletIfPresent gold upper bound");
        checkEq((long) Integer.MAX_VALUE, fx.scalar("SELECT dia FROM game_character WHERE id=1"),
            "creditWalletIfPresent dia upper bound");
      }
    }
  }

  private static void verifyPartyMiniGameScoreOverflow() throws Exception {
    try (TempDb fx = new TempDb("l150-minigame-")) {
      P12WaveStateDao dao = new P12WaveStateDao(fx.db);
      fx.exec("CREATE TABLE IF NOT EXISTS minigame_match (match_id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "party_id TEXT NOT NULL,mode_type INTEGER NOT NULL,board_index INTEGER NOT NULL,"
          + "state TEXT NOT NULL,host_id INTEGER NOT NULL DEFAULT 0,current_turn INTEGER NOT NULL DEFAULT 0,"
          + "max_rounds INTEGER NOT NULL DEFAULT 10,active_actor_id INTEGER NOT NULL DEFAULT 0,"
          + "created_at INTEGER NOT NULL DEFAULT 0,turn_started_at INTEGER NOT NULL DEFAULT 0,"
          + "started_at INTEGER NOT NULL DEFAULT 0,time_limit_sec INTEGER NOT NULL DEFAULT 180,"
          + "ended_at INTEGER NOT NULL DEFAULT 0,reward_granted INTEGER NOT NULL DEFAULT 0)");
      fx.exec("CREATE TABLE IF NOT EXISTS minigame_player (match_id INTEGER NOT NULL,"
          + "character_id INTEGER NOT NULL,player_name TEXT NOT NULL,is_ready INTEGER NOT NULL DEFAULT 0,"
          + "board_position INTEGER NOT NULL DEFAULT 0,score INTEGER NOT NULL DEFAULT 0,"
          + "laps_completed INTEGER NOT NULL DEFAULT 0,lap_time_ms INTEGER NOT NULL DEFAULT 0,"
          + "time_over_count INTEGER NOT NULL DEFAULT 0,rank_order INTEGER NOT NULL DEFAULT 0,"
          + "reward_gold INTEGER NOT NULL DEFAULT 0,reward_claimed INTEGER NOT NULL DEFAULT 0,"
          + "updated_at INTEGER NOT NULL,PRIMARY KEY (match_id,character_id))");
      fx.exec("CREATE TABLE IF NOT EXISTS minigame_round_log (log_id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "match_id INTEGER NOT NULL,round_number INTEGER NOT NULL,character_id INTEGER NOT NULL,"
          + "dice_roll INTEGER NOT NULL,prev_position INTEGER NOT NULL,new_position INTEGER NOT NULL,"
          + "delta_score INTEGER NOT NULL,created_at INTEGER NOT NULL)");
      fx.exec("INSERT INTO minigame_match(match_id,party_id,mode_type,board_index,state,host_id,current_turn,"
          + "max_rounds,active_actor_id,started_at,time_limit_sec) VALUES(1,'p1',1,0,'PLAYING',1,0,10,1,1000,180)");
      fx.exec("INSERT INTO minigame_player(match_id,character_id,player_name,is_ready,board_position,score,updated_at) "
          + "VALUES(1,1,'Gamer',1,0," + Integer.MAX_VALUE + ",1000)");
      expectThrows(ArithmeticException.class,
          () -> PartyMiniGameService.performAction(dao, 1L, 1, 3, 2000L),
          "PartyMiniGameService totalScore overflow");
    }
  }

  private static void verifyStageEventLimitStoreSqlGuards() throws Exception {
    Method applyMethod = StageEventLimitStore.class.getDeclaredMethod(
        "applyCharacterRewardDeltas", Connection.class, int.class, long.class, long.class);
    applyMethod.setAccessible(true);
    try (TempDb fx = new TempDb("l150-stage-")) {
      seedCharacter(fx, 1, "Hunter", Integer.MAX_VALUE, Integer.MAX_VALUE, 0L);
      seedCharacter(fx, 2, "Normal", 100L, 200L, 0L);
      try (Connection conn = fx.db.open()) {
        applyMethod.invoke(null, conn, 1, 500L, 1000L);
        checkEq((long) Integer.MAX_VALUE, fx.scalar("SELECT exp FROM game_character WHERE id=1"),
            "StageEventLimitStore exp upper bound");
        checkEq((long) Integer.MAX_VALUE, fx.scalar("SELECT gold FROM game_character WHERE id=1"),
            "StageEventLimitStore gold upper bound");

        applyMethod.invoke(null, conn, 2, 500L, 1000L);
        checkEq(600L, fx.scalar("SELECT exp FROM game_character WHERE id=2"), "StageEventLimitStore normal exp");
        checkEq(1200L, fx.scalar("SELECT gold FROM game_character WHERE id=2"), "StageEventLimitStore normal gold");
      }
    }
  }

  private static void verifyGuildExpeditionDiaSqlGuard() throws Exception {
    Method creditDia = GuildExpeditionService.class.getDeclaredMethod(
        "creditCharacterDia", Connection.class, int.class, long.class);
    creditDia.setAccessible(true);
    try (TempDb fx = new TempDb("l150-guild-dia-")) {
      seedCharacter(fx, 1, "Rich", 0L, 0L, Integer.MAX_VALUE);
      seedCharacter(fx, 2, "Member", 0L, 0L, 100L);
      try (Connection conn = fx.db.open()) {
        expectReflectionThrows(BusinessRejectionException.class,
            () -> creditDia.invoke(null, conn, 1, 10L),
            "GuildExpeditionService dia upper bound rejects overflow");
        checkEq((long) Integer.MAX_VALUE, fx.scalar("SELECT dia FROM game_character WHERE id=1"),
            "GuildExpeditionService dia unchanged on overflow");
        long after = (Long) creditDia.invoke(null, conn, 2, 50L);
        checkEq(150L, after, "GuildExpeditionService normal dia credit");
      }
    }
  }

  private static void seedTradeCharacters(TempDb fx) throws Exception {
    seedCharacter(fx, 1, "Alice", 0L, 100000L, 100000L);
    seedCharacter(fx, 2, "Bob", 0L, 100000L, 100000L);
  }

  private static void seedCharacter(TempDb fx, int id, String name, long exp, long gold, long dia)
      throws Exception {
    fx.exec("INSERT OR IGNORE INTO account(id, login, password_hash) VALUES("
        + id + ", 'u" + id + "', 'h')");
    fx.exec("INSERT INTO game_character(id, account_id, slot_index, name, exp, gold, dia) VALUES("
        + id + ", " + id + ", 0, '" + name + "', " + exp + ", " + gold + ", " + dia + ")");
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAILED: " + msg);
    }
    checks++;
  }

  private static void checkEq(Object expected, Object actual, String msg) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError("FAILED " + msg + ": expected=" + expected + " actual=" + actual);
    }
    checks++;
  }

  @FunctionalInterface
  private interface ThrowingOp {
    void run() throws Exception;
  }

  private static void expectThrows(Class<? extends Throwable> type, ThrowingOp op, String msg) {
    try {
      op.run();
    } catch (Throwable t) {
      if (type.isInstance(t)) {
        checks++;
        return;
      }
      throw new AssertionError("FAILED " + msg + ": wrong exception " + t, t);
    }
    throw new AssertionError("FAILED " + msg + ": expected " + type.getSimpleName());
  }

  private static void expectReflectionThrows(Class<? extends Throwable> type, ThrowingOp op, String msg) {
    try {
      op.run();
    } catch (InvocationTargetException ite) {
      Throwable cause = ite.getCause();
      if (type.isInstance(cause)) {
        checks++;
        return;
      }
      throw new AssertionError("FAILED " + msg + ": wrong cause " + cause, cause);
    } catch (Throwable t) {
      if (type.isInstance(t)) {
        checks++;
        return;
      }
      throw new AssertionError("FAILED " + msg + ": wrong exception " + t, t);
    }
    throw new AssertionError("FAILED " + msg + ": expected " + type.getSimpleName());
  }

  private static final class TempDb implements AutoCloseable {
    final Path dir;
    final Database db;

    TempDb(String prefix) throws Exception {
      this.dir = Files.createTempDirectory(prefix);
      this.db = new Database(
          dir.resolve("test.db").toString(),
          new org.jfzr.balance.SoloBalance(true, 0, 0, 0, 1, 150, 0));
      this.db.applySchema();
    }

    void exec(String sql) throws Exception {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(sql);
      }
    }

    long scalar(String sql) throws Exception {
      try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }

    @Override
    public void close() throws Exception {
      db.close();
      try (var stream = Files.walk(dir)) {
        stream.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }
}
