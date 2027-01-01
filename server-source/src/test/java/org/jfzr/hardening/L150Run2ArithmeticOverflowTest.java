/* 【模块职责】覆盖第二轮复查发现的 6 组非 Astra SQL 累加点位的 32/64 位上限守卫与事务拒绝/饱和回归测试。
 * 【上游入口与下游输出】独立运行 main 入口，使用临时 SQLite 库验证 7 个生产类的溢出阻断、类型保真与正常路径等价。
 * 【线程模型与不变量】单线程独立临时库，不污染仓内数据；经济账本超限确定性拒绝，统计/计分按契约饱和且零 REAL 退化。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改返利点券、拼图堆叠、公会金库/远征/公会战、小游戏、助力进度或伤害累计 SQL 后复跑本类。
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
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.PartyMiniGameService;
import org.jfzr.pvp.arena.PvpCombatLedger;

public final class L150Run2ArithmeticOverflowTest {
  private static int checks = 0;

  private L150Run2ArithmeticOverflowTest() {}

  public static void main(String[] args) throws Exception {
    verifyRebateCashPointAndRefundContract();
    verifyPuzzleRewardStackBounds();
    verifyGuildTreasuryAndExpeditionWallet();
    verifyGuildSiegePointAndDonateGuards();
    verifyMiniGameAndProgression32BitGuards();
    verifyRaidAndPvpDamageSaturation();
    System.out.println("PASS L150Run2ArithmeticOverflowTest checks=" + checks);
  }

  private static void verifyRebateCashPointAndRefundContract() throws Exception {
    Method creditCash = Class.forName("org.jfzr.feature.P12EntitlementTransactions")
        .getDeclaredMethod("creditAccountCashPointInTx", Connection.class, long.class, long.class);
    creditCash.setAccessible(true);
    Method applyRefund = Class.forName("org.jfzr.feature.CashShopStore")
        .getDeclaredMethod("applyRefundUpdate", Connection.class, long.class, int.class, int.class);
    applyRefund.setAccessible(true);
    try (TempDb fx = new TempDb("l150r2-rebate-")) {
      fx.exec("INSERT INTO account(id, login, password_hash, cash_point) VALUES(1, 'u1', 'h', "
          + (Integer.MAX_VALUE - 7) + ")");
      fx.exec("INSERT INTO account(id, login, password_hash, cash_point) VALUES(2, 'u2', 'h', 500)");
      try (Connection conn = fx.db.open()) {
        expectRefThrows(BusinessRejectionException.class, () -> creditCash.invoke(null, conn, 1L, 100L),
            "rebate cash_point overflow rejected");
        checkEq((long) (Integer.MAX_VALUE - 7), fx.scalar("SELECT cash_point FROM account WHERE id=1"),
            "cash_point unchanged after overflow");
        expectRefThrows(BusinessRejectionException.class, () -> creditCash.invoke(null, conn, 1L, -1L),
            "rebate negative delta rejected");
        expectRefThrows(BusinessRejectionException.class,
            () -> creditCash.invoke(null, conn, 1L, (long) Integer.MAX_VALUE + 1L),
            "rebate > INT_MAX delta rejected");
        applyRefund.invoke(null, conn, 1L, 7, 0);
        checkEq((long) Integer.MAX_VALUE, fx.scalar("SELECT cash_point FROM account WHERE id=1"),
            "subsequent CashShopStore.applyRefundUpdate succeeds");
        long after = (Long) creditCash.invoke(null, conn, 2L, 250L);
        checkEq(750L, after, "rebate normal credit");
      }
    }
  }

  private static void verifyPuzzleRewardStackBounds() throws Exception {
    Class<?> cls = Class.forName("org.jfzr.feature.P12PuzzleEventService");
    Method stackMethod = cls.getDeclaredMethod(
        "stackExistingRewardInTx", Connection.class, int.class, String.class, int.class);
    stackMethod.setAccessible(true);
    Method grantMethod = cls.getDeclaredMethod(
        "grantRewardInTx", Connection.class, int.class, String.class, int.class);
    grantMethod.setAccessible(true);
    try (TempDb fx = new TempDb("l150r2-puzzle-")) {
      seedCharacter(fx, 1, "Puzzler");
      fx.exec("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
          + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
          + "item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, "
          + "item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT NOT NULL DEFAULT 'NORMAL', "
          + "durability INTEGER NOT NULL DEFAULT 100, stack_count INTEGER NOT NULL DEFAULT 1, "
          + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0)");
      fx.exec("CREATE TABLE IF NOT EXISTS ItemInfo(Id TEXT PRIMARY KEY, MaxStackCount INTEGER)");
      fx.exec("INSERT INTO ItemInfo(Id, MaxStackCount) VALUES('PUZZLE_MAT', 10)");
      fx.exec("INSERT INTO ItemInfo(Id, MaxStackCount) VALUES('PUZZLE_BIG', 2147483647)");
      fx.exec("INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, "
          + "item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped, tab) "
          + "VALUES(1, 0, 0, 1001, 0, 'PUZZLE_MAT', 0, 'NORMAL', 100, 8, 0, 0)");
      fx.exec("INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, "
          + "item_serial_hi, item_id, item_row_id, grade, durability, stack_count, equipped, tab) "
          + "VALUES(1, 2, 2, 1002, 0, 'PUZZLE_BIG', 0, 'NORMAL', 100, "
          + (Integer.MAX_VALUE - 3) + ", 0, 0)");
      try (Connection conn = fx.db.open()) {
        check(stackMethod.invoke(null, conn, 1, "PUZZLE_MAT", 5) == null,
            "stackExisting skips slot exceeding MaxStackCount");
        checkEq(8L, fx.scalar("SELECT stack_count FROM character_inventory WHERE slot_index=0"),
            "slot 0 unchanged when over MaxStackCount");
        grantMethod.invoke(null, conn, 1, "PUZZLE_MAT", 5);
        checkEq(5L, fx.scalar("SELECT stack_count FROM character_inventory WHERE slot_index=1"),
            "grantReward falls back to free slot");
        check(stackMethod.invoke(null, conn, 1, "PUZZLE_MAT", 2) != null,
            "stackExisting merges within MaxStackCount");
        checkEq(10L, fx.scalar("SELECT stack_count FROM character_inventory WHERE slot_index=0"),
            "slot 0 reaches exact MaxStackCount");
        expectRefThrows(BusinessRejectionException.class,
            () -> grantMethod.invoke(null, conn, 1, "PUZZLE_MAT", 11),
            "grantReward rejects quantity > MaxStackCount");
        check(stackMethod.invoke(null, conn, 1, "PUZZLE_BIG", 10) == null,
            "stackExisting skips slot exceeding INT_MAX");
        expectRefThrows(BusinessRejectionException.class,
            () -> stackMethod.invoke(null, conn, 1, "PUZZLE_BIG", 0),
            "stackExisting rejects non-positive quantity");
      }
    }
  }

  private static void verifyGuildTreasuryAndExpeditionWallet() throws Exception {
    Method deposit = GuildExpeditionService.class.getDeclaredMethod(
        "depositGuildTreasuryDiaAtomic", Connection.class, int.class, long.class, long.class);
    deposit.setAccessible(true);
    Method creditWallet = GuildExpeditionService.class.getDeclaredMethod(
        "creditExpeditionWallet", Connection.class, int.class, long.class, long.class);
    creditWallet.setAccessible(true);
    try (TempDb fx = new TempDb("l150r2-treasury-")) {
      seedCharacter(fx, 1, "GuildHero");
      try (Connection conn = fx.db.open()) {
        checkEq(500L, deposit.invoke(null, conn, 11, 500L, 1000L), "treasury normal deposit");
        fx.exec("INSERT INTO guild_treasury_dia(guild_id, balance, updated_at) VALUES(10, "
            + (Long.MAX_VALUE - 10L) + ", 1000)");
        expectRefThrows(BusinessRejectionException.class,
            () -> deposit.invoke(null, conn, 10, 100L, 2000L),
            "treasury Long.MAX_VALUE overflow rejected");
        checkEq(Long.MAX_VALUE - 10L,
            fx.scalar("SELECT balance FROM guild_treasury_dia WHERE guild_id=10"),
            "treasury balance unchanged");
        checkEq("integer",
            fx.text("SELECT typeof(balance) FROM guild_treasury_dia WHERE guild_id=10"),
            "treasury typeof remains integer");
        checkEq(Long.MAX_VALUE, deposit.invoke(null, conn, 10, 10L, 3000L),
            "treasury exact Long.MAX_VALUE boundary allowed");
        checkEq("integer",
            fx.text("SELECT typeof(balance) FROM guild_treasury_dia WHERE guild_id=10"),
            "treasury typeof at Long.MAX_VALUE remains integer");

        fx.exec("INSERT INTO guild_expedition_wallet(character_id, diamonds, updated_at) VALUES(1, "
            + (Integer.MAX_VALUE - 5) + ", 1000)");
        expectRefThrows(BusinessRejectionException.class,
            () -> creditWallet.invoke(null, conn, 1, 10L, 2000L),
            "expedition wallet INT_MAX overflow rejected");
        expectRefThrows(BusinessRejectionException.class,
            () -> creditWallet.invoke(null, conn, 1, (long) Integer.MAX_VALUE + 1L, 2000L),
            "expedition wallet > INT_MAX delta rejected");
        checkEq((long) (Integer.MAX_VALUE - 5),
            fx.scalar("SELECT diamonds FROM guild_expedition_wallet WHERE character_id=1"),
            "expedition wallet unchanged on overflow");
        creditWallet.invoke(null, conn, 1, 5L, 3000L);
        checkEq((long) Integer.MAX_VALUE,
            fx.scalar("SELECT diamonds FROM guild_expedition_wallet WHERE character_id=1"),
            "expedition wallet exact INT_MAX boundary");
      }
    }
  }

  private static void verifyGuildSiegePointAndDonateGuards() throws Exception {
    Method ensure = GuildExpeditionService.class.getDeclaredMethod("ensureSchema", Connection.class);
    ensure.setAccessible(true);
    Method creditPoint = GuildExpeditionService.class.getDeclaredMethod(
        "creditGuildSiegePoint", Connection.class, int.class, long.class);
    creditPoint.setAccessible(true);
    Method creditDonate = GuildExpeditionService.class.getDeclaredMethod(
        "creditGuildSiegeDonate", Connection.class, int.class, int.class, long.class, String.class);
    creditDonate.setAccessible(true);
    Method cycleKeyMethod = GuildExpeditionService.class.getDeclaredMethod("siegeCycleKey", long.class);
    cycleKeyMethod.setAccessible(true);
    try (TempDb fx = new TempDb("l150r2-siege-")) {
      long nowSec = 1_700_000_000L;
      String cycle = (String) cycleKeyMethod.invoke(null, nowSec * 1000L);
      try (Connection conn = fx.db.open()) {
        ensure.invoke(null, conn);
        fx.exec("INSERT INTO guild_siege_stats(guild_id, point, weekly_donate_war_point, "
            + "weekly_donate_war_point_time) VALUES(10, " + (Long.MAX_VALUE - 5L) + ", "
            + (Long.MAX_VALUE - 5L) + ", " + nowSec + ")");
        expectRefThrows(BusinessRejectionException.class,
            () -> creditPoint.invoke(null, conn, 10, 10L),
            "siege point Long.MAX_VALUE overflow rejected");
        checkEq("integer", fx.text("SELECT typeof(point) FROM guild_siege_stats WHERE guild_id=10"),
            "siege point typeof remains integer");
        expectRefThrows(BusinessRejectionException.class,
            () -> creditDonate.invoke(null, conn, 10, 10, nowSec, cycle),
            "siege donate Long.MAX_VALUE overflow rejected");
        checkEq("integer",
            fx.text("SELECT typeof(weekly_donate_war_point) FROM guild_siege_stats WHERE guild_id=10"),
            "siege weekly_donate_war_point typeof remains integer");
        creditPoint.invoke(null, conn, 11, 200L);
        creditDonate.invoke(null, conn, 11, 50, nowSec, cycle);
        checkEq(250L, fx.scalar("SELECT point FROM guild_siege_stats WHERE guild_id=11"),
            "siege normal point accumulation");
        checkEq(50L, fx.scalar("SELECT weekly_donate_war_point FROM guild_siege_stats WHERE guild_id=11"),
            "siege normal weekly donate accumulation");
      }
    }
  }

  private static void verifyMiniGameAndProgression32BitGuards() throws Exception {
    Method goalAtomic = PartyMiniGameService.class.getDeclaredMethod(
        "goalEventStageAtomic", Connection.class, long.class, int.class, long.class);
    goalAtomic.setAccessible(true);
    Method incProg = Class.forName("org.jfzr.feature.P12EntitlementTransactions")
        .getDeclaredMethod("incrementProgressionInTx", Connection.class, int.class, String.class, int.class);
    incProg.setAccessible(true);
    Method recSupport = Class.forName("org.jfzr.feature.P12TownParcelSupportService")
        .getDeclaredMethod("recordExpSupportProgressInTx",
            Connection.class, int.class, long.class, int.class, long.class);
    recSupport.setAccessible(true);
    try (TempDb fx = new TempDb("l150r2-32bit-")) {
      seedMiniGameTables(fx);
      fx.exec("CREATE TABLE IF NOT EXISTS p12_progression_state("
          + "character_id INTEGER NOT NULL, state_key TEXT NOT NULL, state_value TEXT NOT NULL, "
          + "level_value INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY(character_id, state_key))");
      fx.exec("INSERT INTO p12_progression_state VALUES(1, 'k1', 'EXP', "
          + (Integer.MAX_VALUE - 5) + ", 1000)");
      try (Connection conn = fx.db.open()) {
        goalAtomic.invoke(null, conn, 1L, 1, 2000L);
        checkEq(Integer.MAX_VALUE, fx.scalarInt("SELECT score FROM minigame_player WHERE character_id=1"),
            "minigame goal score saturates at INT_MAX without negative wrap");
        goalAtomic.invoke(null, conn, 1L, 2, 2000L);
        checkEq(279, fx.scalarInt("SELECT score FROM minigame_player WHERE character_id=2"),
            "minigame normal goal score");

        checkEq(Integer.MAX_VALUE, incProg.invoke(null, conn, 1, "k1", 100),
            "incrementProgressionInTx saturates at INT_MAX");
        expectRefThrows(BusinessRejectionException.class,
            () -> incProg.invoke(null, conn, 1, "k1", -1),
            "incrementProgressionInTx rejects negative delta");
        checkEq(5, incProg.invoke(null, conn, 1, "k2", 5), "incrementProgressionInTx normal insert");
        checkEq(12, incProg.invoke(null, conn, 1, "k2", 7), "incrementProgressionInTx normal add");

        recSupport.invoke(null, conn, 2, 100L, 3, 1000L);
        checkEq(100L, fx.scalar("SELECT point FROM p12_exp_support_state WHERE character_id=2"),
            "exp support normal point");
        fx.exec("INSERT INTO p12_exp_support_state VALUES(1, " + (Long.MAX_VALUE - 5L) + ", 0, "
            + (Integer.MAX_VALUE - 5) + ", 1000)");
        recSupport.invoke(null, conn, 1, 100L, 100, 2000L);
        checkEq(Long.MAX_VALUE, fx.scalar("SELECT point FROM p12_exp_support_state WHERE character_id=1"),
            "exp support point saturates at Long.MAX_VALUE");
        checkEq("integer", fx.text("SELECT typeof(point) FROM p12_exp_support_state WHERE character_id=1"),
            "exp support point typeof remains integer");
        checkEq(Integer.MAX_VALUE,
            fx.scalarInt("SELECT receivable_count FROM p12_exp_support_state WHERE character_id=1"),
            "exp support receivable_count saturates at INT_MAX");
      }
    }
  }

  private static void verifyRaidAndPvpDamageSaturation() throws Exception {
    Class<?> raidCls = Class.forName("org.jfzr.pvp.RaidInstanceStore");
    Method raidSchema = raidCls.getDeclaredMethod("ensureSchema", Connection.class);
    raidSchema.setAccessible(true);
    Method addDmg = raidCls.getDeclaredMethod(
        "addMemberDamage", Connection.class, int.class, int.class, long.class);
    addDmg.setAccessible(true);
    Method pvpSchema = Class.forName("org.jfzr.pvp.PvpMatchStore")
        .getDeclaredMethod("ensureSchema", Connection.class);
    pvpSchema.setAccessible(true);
    try (TempDb fx = new TempDb("l150r2-dmg-")) {
      try (Connection conn = fx.db.open()) {
        raidSchema.invoke(null, conn);
        pvpSchema.invoke(null, conn);
        fx.exec("INSERT INTO raid_instance(raid_serial, title, region_id, leader_id, leader_account_id, "
            + "state, created_at, updated_at) VALUES(1, 'Raid1', 'R1', 1, 1, 'IN_PROGRESS', 1000, 1000)");
        fx.exec("INSERT INTO raid_member(raid_serial, character_id, account_id, player_name, class_type, "
            + "level, damage_dealt, joined_at) VALUES(1, 1, 1, 'DPS1', 1, 70, "
            + (Long.MAX_VALUE - 10L) + ", 1000)");
        fx.exec("INSERT INTO raid_member(raid_serial, character_id, account_id, player_name, class_type, "
            + "level, damage_dealt, joined_at) VALUES(1, 2, 2, 'DPS2', 1, 70, 500, 1000)");
        checkEq(false, addDmg.invoke(null, conn, 1, 1, 0L), "raid zero damage early-exit");
        checkEq(false, addDmg.invoke(null, conn, 1, 1, -10L), "raid negative damage early-exit");
        checkEq(true, addDmg.invoke(null, conn, 1, 1, 100L), "raid boundary damage succeeds");
        checkEq(Long.MAX_VALUE, fx.scalar("SELECT damage_dealt FROM raid_member WHERE character_id=1"),
            "raid damage saturates at Long.MAX_VALUE");
        checkEq("integer", fx.text("SELECT typeof(damage_dealt) FROM raid_member WHERE character_id=1"),
            "raid damage typeof remains integer");
        checkEq(true, addDmg.invoke(null, conn, 1, 2, 250L), "raid normal damage");
        checkEq(750L, fx.scalar("SELECT damage_dealt FROM raid_member WHERE character_id=2"),
            "raid normal damage sum");

        fx.exec("INSERT INTO pvp_room(room_serial, room_name, host_id, mode, battle_type, map_id, "
            + "max_players, fight_end_score, is_ranked, is_playing, state, updated_at) "
            + "VALUES(1, 'Arena', 1, 'DUEL', '1V1', 'M1', 2, 3, 1, 1, 'PLAYING', 1000)");
        fx.exec("INSERT INTO pvp_room_member(room_serial, character_id, player_name, team, slot_index, joined_at) "
            + "VALUES(1, 1, 'Red', 1, 0, 1000)");
        fx.exec("INSERT INTO pvp_room_member(room_serial, character_id, player_name, team, slot_index, joined_at) "
            + "VALUES(1, 2, 'Blue', 2, 1, 1000)");
        fx.exec("INSERT INTO pvp_match_member_stats(room_serial, character_id, damage_dealt) "
            + "VALUES(1, 1, " + (Long.MAX_VALUE - 10L) + ")");
        check(!PvpCombatLedger.recordDamage(conn, 1, 1, 2, 0L, 1000L).accepted(), "pvp zero dmg rejected");
        check(!PvpCombatLedger.recordDamage(conn, 1, 1, 2, -5L, 1000L).accepted(), "pvp neg dmg rejected");
        check(PvpCombatLedger.recordDamage(conn, 1, 1, 2, 100L, 2000L).accepted(), "pvp boundary dmg ok");
        checkEq(Long.MAX_VALUE,
            fx.scalar("SELECT damage_dealt FROM pvp_match_member_stats WHERE character_id=1"),
            "pvp damage saturates at Long.MAX_VALUE");
        checkEq("integer",
            fx.text("SELECT typeof(damage_dealt) FROM pvp_match_member_stats WHERE character_id=1"),
            "pvp damage typeof remains integer");
        check(PvpCombatLedger.recordDamage(conn, 1, 2, 1, 300L, 2000L).accepted(), "pvp normal dmg 1");
        check(PvpCombatLedger.recordDamage(conn, 1, 2, 1, 400L, 2000L).accepted(), "pvp normal dmg 2");
        checkEq(700L, fx.scalar("SELECT damage_dealt FROM pvp_match_member_stats WHERE character_id=2"),
            "pvp normal damage sum");
      }
    }
  }

  private static void seedMiniGameTables(TempDb fx) throws Exception {
    fx.exec("CREATE TABLE IF NOT EXISTS minigame_match (match_id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "party_id TEXT NOT NULL, mode_type INTEGER NOT NULL, board_index INTEGER NOT NULL,"
        + "state TEXT NOT NULL, host_id INTEGER NOT NULL DEFAULT 0, current_turn INTEGER NOT NULL DEFAULT 0,"
        + "max_rounds INTEGER NOT NULL DEFAULT 10, active_actor_id INTEGER NOT NULL DEFAULT 0,"
        + "created_at INTEGER NOT NULL DEFAULT 0, turn_started_at INTEGER NOT NULL DEFAULT 0,"
        + "started_at INTEGER NOT NULL DEFAULT 0, time_limit_sec INTEGER NOT NULL DEFAULT 180,"
        + "ended_at INTEGER NOT NULL DEFAULT 0, reward_granted INTEGER NOT NULL DEFAULT 0)");
    fx.exec("CREATE TABLE IF NOT EXISTS minigame_player (match_id INTEGER NOT NULL,"
        + "character_id INTEGER NOT NULL, player_name TEXT NOT NULL, is_ready INTEGER NOT NULL DEFAULT 0,"
        + "board_position INTEGER NOT NULL DEFAULT 0, score INTEGER NOT NULL DEFAULT 0,"
        + "laps_completed INTEGER NOT NULL DEFAULT 0, lap_time_ms INTEGER NOT NULL DEFAULT 0,"
        + "time_over_count INTEGER NOT NULL DEFAULT 0, rank_order INTEGER NOT NULL DEFAULT 0,"
        + "reward_gold INTEGER NOT NULL DEFAULT 0, reward_claimed INTEGER NOT NULL DEFAULT 0,"
        + "updated_at INTEGER NOT NULL, PRIMARY KEY (match_id, character_id))");
    fx.exec("INSERT INTO minigame_match(match_id, party_id, mode_type, board_index, state, "
        + "started_at, time_limit_sec) VALUES(1, 'p1', 1, 0, 'PLAYING', 1000, 180)");
    fx.exec("INSERT INTO minigame_player(match_id, character_id, player_name, score, laps_completed, "
        + "lap_time_ms, updated_at) VALUES(1, 1, 'Top', " + (Integer.MAX_VALUE - 10) + ", 1, 0, 1000)");
    fx.exec("INSERT INTO minigame_player(match_id, character_id, player_name, score, laps_completed, "
        + "lap_time_ms, updated_at) VALUES(1, 2, 'Normal', 100, 1, 0, 1000)");
  }

  private static void seedCharacter(TempDb fx, int id, String name) throws Exception {
    fx.exec("INSERT OR IGNORE INTO account(id, login, password_hash) VALUES("
        + id + ", 'u" + id + "', 'h')");
    fx.exec("INSERT INTO game_character(id, account_id, slot_index, name, exp, gold, dia) VALUES("
        + id + ", " + id + ", 0, '" + name + "', 0, 0, 0)");
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAILED: " + msg);
    }
    checks++;
  }

  private static void checkEq(Object expected, Object actual, String msg) {
    if (!Objects.equals(expected, actual)) {
      throw new AssertionError("FAILED " + msg + ": expected=" + expected + " actual=" + actual);
    }
    checks++;
  }

  @FunctionalInterface
  private interface ThrowingOp {
    void run() throws Exception;
  }

  private static void expectRefThrows(Class<? extends Throwable> type, ThrowingOp op, String msg) {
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

    int scalarInt(String sql) throws Exception {
      try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }

    String text(String sql) throws Exception {
      try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
        return rs.next() ? rs.getString(1) : "";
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
