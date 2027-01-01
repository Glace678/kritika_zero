// 【模块职责】端到端验证 L072 生产热路径双录账本、分钻单笔/每日限额、GoldSender 同步及32位钱包上限回滚。
// 【上游入口与下游输出】通过 P12WaveRouter.tryHandle 与 GuildExpeditionService 执行真实协议与事务并核验 SQLite 账本。
// 【线程模型与不变量】独占临时 SQLite 与 EmbeddedChannel，结束清理资源；所有断言校验账实一致与事务原子回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整公会资金或钱包上限守卫后运行 build.py 及本回归。
package org.jfzr.game;

import io.netty.buffer.ByteBuf;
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
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L072ProductionWiringRegression {
  private static final int OP_GOLD_SYNC = 9317;
  private static int checks = 0;

  private L072ProductionWiringRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l072-prod-wiring-");
    Path dbPath = dir.resolve("l072_prod.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedWorld(db);
      verifyTreasuryDepositAndQuota(db);
      try (GameContext ctx = createContext(db, dbPath, dir)) {
        EmbeddedChannel ch = new EmbeddedChannel();
        Session master = liveSession(ctx, ch, 101, "acc_master");
        try {
          verifyGoldDebitsLedgerAndGoldSender(db, ctx, ch, master);
          verifyBossRewardAndExpeditionCapRollback(db, ctx, ch, master);
          verifyGlobalJournalBalanced(db);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
          ch.finishAndReleaseAll();
        }
      }
    } finally {
      deleteTree(dir);
    }
    System.out.println("PASS L072ProductionWiringRegression (" + checks + " checks)");
  }

  private static void verifyTreasuryDepositAndQuota(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    long bal = GuildExpeditionService.depositGuildTreasuryDia(dao, 777, 600_000L);
    check(bal == 600_000L, "treasury deposit sets balance to 600000");

    Map<String, Object> overSingle = distribute(dao, 101, 102, 100_001L, "quota-over-single");
    check("DAILY_LIMIT_EXCEEDED".equals(overSingle.get("Result")),
        "single distribute > 100000 rejected with DAILY_LIMIT_EXCEEDED");
    check(GuildExpeditionService.readGuildTreasuryDia(db, 777) == 600_000L,
        "treasury unchanged after single-limit rejection");

    for (int i = 1; i <= 5; i++) {
      Map<String, Object> ok = distribute(dao, 101, 102, 100_000L, "quota-ok-" + i);
      check("OK".equals(ok.get("Result")), "distribute 100000 round " + i + " succeeds");
    }
    Map<String, Object> overDaily = distribute(dao, 101, 102, 1L, "quota-over-daily");
    check("DAILY_LIMIT_EXCEEDED".equals(overDaily.get("Result")),
        "daily UTC quota > 500000 rejected with DAILY_LIMIT_EXCEEDED");
    check(GuildExpeditionService.readGuildTreasuryDia(db, 777) == 100_000L,
        "treasury remains 100000 after daily-limit rejection");

    long netGuild = queryAccountNetDelta(db, "guild:777");
    check(netGuild == 100_000L, "guild:777 ledger net equals treasury balance 100000, got " + netGuild);
  }

  private static void verifyGoldDebitsLedgerAndGoldSender(
      Database db, GameContext ctx, EmbeddedChannel ch, Session master) throws Exception {
    // 1. Siege donate (0xC7BD)
    clearOutbound(ch);
    dispatchLive(ctx, master, GuildExpeditionService.OP_GUILD_DONATE_SIEGE_POINT,
        new PacketWriter().u32(10).toByteArray());
    check(hasOutboundOpcode(ch, OP_GOLD_SYNC), "0xC7BD emits GoldSender (9317)");
    check(hasJournalPair(db, "system:guild_siege_donate", "GOLD"),
        "0xC7BD records guild_siege_donate double-entry pair");

    // 2. Boss summon (0x12CB)
    clearOutbound(ch);
    dispatchLive(ctx, master, GuildExpeditionService.OP_SUMMON_GUILD_BOSS, new byte[0]);
    check(hasOutboundOpcode(ch, OP_GOLD_SYNC), "0x12CB emits GoldSender (9317)");
    check(hasJournalPair(db, "system:guild_boss_summon", "GOLD"),
        "0x12CB records guild_boss_summon double-entry pair");

    // 3. Learn skill then extend (0x3D31) and reset (0x78E9)
    dispatchLive(ctx, master, GuildExpeditionService.OP_LEARN_GUILD_SKILL, wstr("GUILD_ATK_01"));
    clearOutbound(ch);
    dispatchLive(ctx, master, GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION,
        wstr("GUILD_ATK_01"));
    check(hasOutboundOpcode(ch, OP_GOLD_SYNC), "0x3D31 emits GoldSender (9317)");
    check(hasJournalPair(db, "system:guild_skill_extend", "GOLD"),
        "0x3D31 records guild_skill_extend double-entry pair");

    clearOutbound(ch);
    dispatchLive(ctx, master, GuildExpeditionService.OP_RESET_GUILD_SKILL, new byte[0]);
    check(hasOutboundOpcode(ch, OP_GOLD_SYNC), "0x78E9 emits GoldSender (9317)");
    check(hasJournalPair(db, "system:guild_skill_reset", "GOLD"),
        "0x78E9 records guild_skill_reset double-entry pair");

    // 4. Guild rename (0xD288)
    clearOutbound(ch);
    dispatchLive(ctx, master, GuildExpeditionService.OP_CHANGE_GUILD_ID, wstr("RenamedL072"));
    check(hasOutboundOpcode(ch, OP_GOLD_SYNC), "0xD288 emits GoldSender (9317)");
    check(hasJournalPair(db, "system:guild_rename", "GOLD"),
        "0xD288 records guild_rename double-entry pair");
  }

  private static void verifyBossRewardAndExpeditionCapRollback(
      Database db, GameContext ctx, EmbeddedChannel ch, Session master) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    var outcome = GuildExpeditionService.recordGuildBossBattleResult(
        dao, 777, 101, 1_000_000L, System.currentTimeMillis());
    check(outcome.defeated(), "stage 1 boss defeated");

    long nearCap = Integer.MAX_VALUE - 10L;
    exec(db, "UPDATE game_character SET gold=" + nearCap + " WHERE id=101");
    clearOutbound(ch);
    dispatchLive(ctx, master, GuildExpeditionService.OP_REWARD_GUILD_BOSS,
        new PacketWriter().u32(1).toByteArray());
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") == nearCap,
        "boss reward rejected at Int32 cap keeps gold unchanged");
    check(queryLong(db, "SELECT COUNT(*) FROM guild_boss_character_weekly_reward WHERE character_id=101") == 0L,
        "weekly reward lock table NOT advanced on wallet overflow");
    check(queryLong(db, "SELECT rewarded_level FROM guild_boss_member_progress WHERE guild_id=777 AND character_id=101") == 0L,
        "member rewarded_level NOT advanced on wallet overflow");

    exec(db, "UPDATE game_character SET gold=100000 WHERE id=101");
    clearOutbound(ch);
    dispatchLive(ctx, master, GuildExpeditionService.OP_REWARD_GUILD_BOSS,
        new PacketWriter().u32(1).toByteArray());
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=101") > 100_000L,
        "boss reward succeeds after freeing wallet headroom");
    check(queryLong(db, "SELECT max_rewarded_level FROM guild_boss_character_weekly_reward WHERE character_id=101") == 1L,
        "weekly reward lock advances to 1 on success");
    check(hasOutboundOpcode(ch, OP_GOLD_SYNC), "boss reward emits GoldSender (9317)");
    check(hasJournalPair(db, "system:guild_boss_reward", "GOLD"),
        "boss reward records guild_boss_reward double-entry pair");

    // Expedition settlement Int32 dia cap rollback
    exec(db, "UPDATE game_character SET dia=" + nearCap + " WHERE id=101");
    var enter = GuildExpeditionService.enterExpeditionStage(dao, 101, 9501, 1000L);
    check(enter.ok(), "expedition stage started");
    var dmg = GuildExpeditionService.reportExpeditionDamage(dao, enter.runId(), 101, "GuildMasterA", 1000L);
    check(dmg.ok() && dmg.remainingHp() == 0L, "expedition boss defeated");
    var overflowSettle = GuildExpeditionService.settleExpeditionByOfficer(dao, enter.runId(), 100L, 101);
    check(!overflowSettle.ok(), "expedition settlement rejected on dia Int32 cap overflow");
    check(queryLong(db, "SELECT settled FROM guild_expedition_run WHERE run_id=" + enter.runId()) == 0L,
        "expedition run remains unsettled after overflow rollback");
    check(queryLong(db, "SELECT COUNT(*) FROM guild_expedition_claim_lock WHERE run_id=" + enter.runId()) == 0L,
        "expedition claim lock rolled back on overflow");
    check(queryLong(db, "SELECT dia FROM game_character WHERE id=101") == nearCap,
        "character dia unchanged on overflow rollback");

    exec(db, "UPDATE game_character SET dia=100 WHERE id=101");
    var okSettle = GuildExpeditionService.settleExpeditionByOfficer(dao, enter.runId(), 100L, 101);
    check(okSettle.ok(), "expedition settlement succeeds after freeing dia headroom");
    check(queryLong(db, "SELECT dia FROM game_character WHERE id=101") == 200L,
        "character dia credited 100 -> 200");
    check(hasJournalPair(db, "system:guild_expedition_reward", "DIA"),
        "expedition settlement records guild_expedition_reward double-entry pair");
  }

  private static void verifyGlobalJournalBalanced(Database db) throws Exception {
    long sum = queryLong(db, "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal");
    check(sum == 0L, "global double-entry journal sum must be 0, got " + sum);
  }

  private static Map<String, Object> distribute(
      P12WaveStateDao dao, int actorId, int targetId, long amount, String reqKey) {
    Map<String, Object> ov = new LinkedHashMap<>();
    GuildExpeditionService.handlePacket(dao, actorId, null,
        new Packet(GuildExpeditionService.OP_GUILD_DISTRIBUTE_DIA,
            GuildExpeditionService.encodeDistributeDiaRequest(targetId, amount, reqKey)), ov);
    return ov;
  }

  private static Session liveSession(
      GameContext ctx, EmbeddedChannel ch, int charId, String account) {
    Session s = new Session("l072-" + charId, ch, Stage.GAME);
    s.characterId(charId);
    s.account(account);
    ctx.sessions().add(s);
    ctx.sessions().claimAccountOwnership(s);
    return s;
  }

  private static void dispatchLive(GameContext ctx, Session session, int opcode, byte[] body) {
    boolean handled = P12WaveRouter.tryHandle(ctx, session, new Packet(opcode, body));
    check(handled, "P12WaveRouter.tryHandle handled 0x" + Integer.toHexString(opcode));
  }

  private static boolean hasOutboundOpcode(EmbeddedChannel ch, int expectedOpcode) {
    ch.runPendingTasks();
    List<Integer> seen = new ArrayList<>();
    for (;;) {
      Object msg = ch.readOutbound();
      if (msg == null) {
        break;
      }
      if (msg instanceof Packet p) {
        seen.add(p.opcode());
      } else if (msg instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= 6) {
            int op = buf.getUnsignedShortLE(buf.readerIndex() + 4);
            seen.add(op);
          }
        } finally {
          buf.release();
        }
      }
    }
    if (!seen.contains(expectedOpcode)) {
      System.err.println("Expected outbound opcode " + expectedOpcode + ", saw " + seen);
    }
    return seen.contains(expectedOpcode);
  }

  private static void clearOutbound(EmbeddedChannel ch) {
    for (;;) {
      Object msg = ch.readOutbound();
      if (msg == null) {
        break;
      }
      if (msg instanceof ByteBuf buf) {
        buf.release();
      }
    }
  }

  private static boolean hasJournalPair(Database db, String systemAccount, String asset)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*), COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal "
                + "WHERE (source_account=? OR sink_account=?) AND asset_type=?")) {
      ps.setString(1, systemAccount);
      ps.setString(2, systemAccount);
      ps.setString(3, asset);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) >= 2 && rs.getLong(2) == 0L;
      }
    }
  }

  private static long queryAccountNetDelta(Database db, String account) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal "
                + "WHERE (source_account=? AND side=-1) OR (sink_account=? AND side=1)")) {
      ps.setString(1, account);
      ps.setString(2, account);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static GameContext createContext(Database db, Path dbPath, Path dir) throws Exception {
    var cfg = new ServerConfig(
        "127.0.0.1", 39238, 39236, 39235, dbPath.toString(), dir.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK",
        "127.0.0.1", "INFO", false, 0, false, false, "", false, 6, 8, 30, 15, false, "",
        org.jfzr.balance.SoloBalance.VANILLA);
    return new GameContext(cfg, db, org.jfzr.protocol.WaveSpawner.prepareResourceRoot(dir.toString()));
  }

  private static void seedWorld(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
      st.execute("INSERT OR IGNORE INTO guild_rule VALUES"
          + "('" + GuildDao.RULE_SKILL_EXTEND_GOLD_COST + "','10000','test'),"
          + "('" + GuildDao.RULE_SKILL_RESET_GOLD_COST + "','20000','test'),"
          + "('" + GuildDao.RULE_RENAME_GOLD_COST + "','50000','test'),"
          + "('SpGainPerLevelUp','1','test')");
      st.execute("CREATE TABLE IF NOT EXISTS Skill(Id TEXT, src_file TEXT, "
          + "SkillDetailInfo_MaxLevel INTEGER, SkillDetailInfo_SpToLearn INTEGER, "
          + "SkillDetailInfo_MinLevelToLearn INTEGER, SkillDetailInfo_LearnInterval INTEGER)");
      st.execute("INSERT INTO Skill VALUES('GUILD_ATK_01','Skill/Guild.xml',2,1,1,1)");
      st.execute("CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "guild_id TEXT NOT NULL UNIQUE,promotion TEXT NOT NULL DEFAULT '',"
          + "master_character_id INTEGER,level INTEGER NOT NULL DEFAULT 1,"
          + "capacity INTEGER NOT NULL DEFAULT 30,novice INTEGER NOT NULL DEFAULT 0,"
          + "hidden INTEGER NOT NULL DEFAULT 0,notice_title TEXT NOT NULL DEFAULT '',"
          + "notice_content TEXT NOT NULL DEFAULT '',notice_writer TEXT NOT NULL DEFAULT '',"
          + "notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,"
          + "guild_id INTEGER NOT NULL,grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',"
          + "title TEXT NOT NULL DEFAULT '',contribution INTEGER NOT NULL DEFAULT 0,"
          + "coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO account(id,login) VALUES(1,'acc_master'),(2,'acc_member')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia) VALUES"
          + "(101,1,0,'GuildMasterA',1,70,0,2000000,100),"
          + "(102,2,0,'GuildMemberB',1,70,0,500000,100)");
      st.execute("INSERT INTO game_guild(id,guild_id,master_character_id,level,capacity,novice) "
          + "VALUES(777,'AetherVanguard',101,3,30,0)");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES"
          + "(101,777,'MASTER',1000),(102,777,'NORMAL',1001)");
    }
  }

  private static byte[] wstr(String text) {
    return RoleListBuilder.wstr(text);
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void deleteTree(Path dir) {
    try (var stream = Files.walk(dir)) {
      stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    } catch (Exception ignored) {
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    checks++;
  }
}
