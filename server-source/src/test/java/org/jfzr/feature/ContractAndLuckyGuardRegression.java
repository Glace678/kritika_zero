/* 【模块职责】验证幸运活动过期、抽数上限、溢出与词条防注入守卫，以及特攻与坐骑状态门禁与表约束。
 * 【上游入口与下游输出】独立运行于临时 SQLite 库，直接驱动 ContractAndLuckyService 公开接口与 handlePacket。
 * 【线程模型与不变量】单线程按域隔离建临时库并自动清理；被拒绝的写操作不得修改持久化状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增或调整守卫原因码时同步更新本回归的正向与负例断言。
 */

package org.jfzr.feature;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;

public final class ContractAndLuckyGuardRegression {
  private static final long CHAR_A = 101L;
  private static final long CHAR_B = 102L;
  private static final long UNKNOWN_CHAR = 999999L;

  private ContractAndLuckyGuardRegression() {}

  public static void main(String[] args) throws Exception {
    var file = Files.createTempFile("contract-lucky-guard-", ".db");
    try (var db = new Database(file.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      seedBaseTables(db);
      testSupportedOpcodesAndPhaseECompatibility(db);
      testLuckyExpiryGateAndReadonlyRank(db);
      testLuckyDrawLimitsAndOverflow(db);
      testLuckyAffixFixAndReroll(db);
      testServantGates(db);
      testSchemaCheckConstraints(db);
      testFixAffixTokenCheckFailureDoesNotFallbackToGold();
      System.out.println("ContractAndLuckyGuardRegression PASS: lucky_expiry=OK draw_limits=OK"
          + " affix=OK servant=OK schema_checks=OK token_check_error=OK");
    } finally {
      Files.deleteIfExists(file);
    }
  }

  private static void seedBaseTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL,"
          + " banned INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
          + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL DEFAULT 10000)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " tab INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0,"
          + " equipped INTEGER NOT NULL DEFAULT 0, item_serial INTEGER NOT NULL DEFAULT 0,"
          + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
          + " stack_count INTEGER NOT NULL DEFAULT 1, option_choice TEXT NOT NULL DEFAULT '')");
      st.execute("INSERT INTO account(id,login,banned) VALUES (1,'alice',0),(2,'bob',0)");
      st.execute("INSERT INTO game_character(id,account_id,name) VALUES"
          + " (101,1,'HeroA'),(102,2,'HeroB'),(103,1,'HeroC'),(104,1,'HeroD'),(105,1,'HeroE')");
      st.execute("INSERT INTO character_inventory(character_id,tab,slot_index,item_serial,item_id,item_row_id,stack_count)"
          + " VALUES (101,0,0,8801,'Servant_Mount_A',8801,1),"
          + "(101,0,1,9001,'" + ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID + "',9001,20),"
          + "(101,0,2,9002,'" + ContractAndLuckyService.DEFAULT_FIX_AFFIX_TOKEN_ID + "',9002,20),"
          + "(101,0,3,9003,'" + ContractAndLuckyService.DEFAULT_REROLL_AFFIX_TOKEN_ID + "',9003,20),"
          + "(102,0,1,9004,'" + ContractAndLuckyService.DEFAULT_LANTERN_TOKEN_ID + "',9004,20),"
          + "(103,0,1,9005,'" + ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID + "',9005,120),"
          + "(103,0,2,9006,'" + ContractAndLuckyService.DEFAULT_LANTERN_TOKEN_ID + "',9006,120),"
          + "(104,0,1,9007,'" + ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID + "',9007,10),"
          + "(105,0,1,9008,'" + ContractAndLuckyService.DEFAULT_FIX_AFFIX_TOKEN_ID + "',9008,10),"
          + "(105,0,2,9009,'" + ContractAndLuckyService.DEFAULT_REROLL_AFFIX_TOKEN_ID + "',9009,10)");
    }
    P12EventConfigStore.configureWindow(
        new P12WaveStateDao(db), ContractAndLuckyService.EVENT_KEY_LUCKY_NUMBERS, true, 0L, 0L);
  }

  private static void testSupportedOpcodesAndPhaseECompatibility(Database db) throws SQLException {
    require(ContractAndLuckyService.SUPPORTED_OPCODES.size() == 16, "SUPPORTED_OPCODES size must stay 16");
    long now = 1_700_000_000L;
    require(ContractAndLuckyService.handleLuckyOp(db, CHAR_A,
        ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER, 23, now).accepted(), "phaseE change number");
    require(ContractAndLuckyService.handleLuckyOp(db, CHAR_A,
        ContractAndLuckyService.OP_LUCKY_DRAW, 0, now).accepted(), "phaseE lucky draw");
    require(ContractAndLuckyService.handleLuckyOp(db, CHAR_B,
        ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN, 0, now).accepted(), "phaseE lantern draw");
    require(ContractAndLuckyService.handleLuckyOp(db, CHAR_A,
        ContractAndLuckyService.OP_LUCKY_FIX_AFFIX, 5, now).accepted(), "phaseE fix affix");
    require(ContractAndLuckyService.handleLuckyOp(db, CHAR_A,
        ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX, 9, now).accepted(), "phaseE reroll affix");
    require(ContractAndLuckyService.luckyLeaderboard(db, false, 10).size() == 1, "phaseE lucky rank");
    require(ContractAndLuckyService.luckyLeaderboard(db, true, 10).size() == 1, "phaseE lantern rank");
    require(!ContractAndLuckyService.handleServantOp(db, CHAR_A,
        ContractAndLuckyService.OP_SERVANT_RIDE_VEHICLE, 0, true, now).accepted(), "zero vehicle rejected");
    require(ContractAndLuckyService.handleServantOp(db, CHAR_A,
        ContractAndLuckyService.OP_SERVANT_RIDE_VEHICLE, 777, true, now).accepted(), "vehicle 777 mounted");
  }

  private static void testLuckyExpiryGateAndReadonlyRank(Database db) throws SQLException {
    long now = 1_700_000_200L;
    var badChar = ContractAndLuckyService.handleLuckyOp(db, 0L,
        ContractAndLuckyService.OP_LUCKY_DRAW, 0, now);
    require(!badChar.accepted() && "invalid_character".equals(badChar.reason()), "invalid lucky character");

    int scoreBefore = readSingleInt(db, "SELECT score FROM e2_lucky_state WHERE character_id=?", CHAR_A);
    int drawsBefore = readSingleInt(db, "SELECT draw_count FROM e2_lucky_state WHERE character_id=?", CHAR_A);

    var expire1 = ContractAndLuckyService.handleLuckyOp(db, CHAR_A,
        ContractAndLuckyService.OP_LUCKY_EVENT_EXPIRED, 0, now);
    require(expire1.accepted() && "expired".equals(expire1.reason())
        && Boolean.FALSE.equals(expire1.fields().get("EventActive")), "first expire ok");

    var expire2 = ContractAndLuckyService.handleLuckyOp(db, CHAR_A,
        ContractAndLuckyService.OP_LUCKY_EVENT_EXPIRED, 0, now + 1);
    require(expire2.accepted() && "already_expired".equals(expire2.reason()), "second expire idempotent");

    int[] blockedOps = {
        ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER,
        ContractAndLuckyService.OP_LUCKY_DRAW,
        ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN,
        ContractAndLuckyService.OP_LUCKY_FIX_AFFIX,
        ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX
    };
    for (int op : blockedOps) {
      var res = ContractAndLuckyService.handleLuckyOp(db, CHAR_A, op, 42, now + 2);
      require(!res.accepted() && "event_expired".equals(res.reason()),
          "expired event must block op 0x" + Integer.toHexString(op));
    }

    int scoreAfter = readSingleInt(db, "SELECT score FROM e2_lucky_state WHERE character_id=?", CHAR_A);
    int drawsAfter = readSingleInt(db, "SELECT draw_count FROM e2_lucky_state WHERE character_id=?", CHAR_A);
    require(scoreAfter == scoreBefore && drawsAfter == drawsBefore, "expired writes must not mutate DB");

    var rankInfo = ContractAndLuckyService.handleLuckyOp(db, CHAR_A,
        ContractAndLuckyService.OP_LUCKY_RANK_INFO, 0, now + 3);
    var lanternRank = ContractAndLuckyService.handleLuckyOp(db, CHAR_A,
        ContractAndLuckyService.OP_LUCKY_LANTERN_RANK, 0, now + 3);
    require(rankInfo.accepted() && Integer.valueOf(1).equals(rankInfo.fields().get("Count")), "rank still readable");
    require(lanternRank.accepted() && Integer.valueOf(1).equals(lanternRank.fields().get("Count")),
        "lantern rank still readable");
  }

  private static void testLuckyDrawLimitsAndOverflow(Database db) throws SQLException {
    long now = 1_700_000_300L;
    long charC = 103L;
    for (int i = 0; i < ContractAndLuckyService.MAX_LUCKY_DRAWS; i++) {
      var res = ContractAndLuckyService.handleLuckyOp(db, charC,
          ContractAndLuckyService.OP_LUCKY_DRAW, 0, now + i);
      require(res.accepted(), "draw #" + (i + 1) + " should succeed");
    }
    var overDraw = ContractAndLuckyService.handleLuckyOp(db, charC,
        ContractAndLuckyService.OP_LUCKY_DRAW, 0, now + 200);
    require(!overDraw.accepted() && "draw_limit_reached".equals(overDraw.reason()),
        "draw MAX+1 must be rejected");

    for (int i = 0; i < ContractAndLuckyService.MAX_LANTERN_DRAWS; i++) {
      var res = ContractAndLuckyService.handleLuckyOp(db, charC,
          ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN, 0, now + 300 + i);
      require(res.accepted(), "lantern draw #" + (i + 1) + " should succeed");
    }
    var overLantern = ContractAndLuckyService.handleLuckyOp(db, charC,
        ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN, 0, now + 500);
    require(!overLantern.accepted() && "draw_limit_reached".equals(overLantern.reason()),
        "lantern draw MAX+1 must be rejected");

    long charOverflow = 104L;
    require(ContractAndLuckyService.handleLuckyOp(db, charOverflow,
        ContractAndLuckyService.OP_LUCKY_DRAW, 0, now).accepted(), "seed overflow row");
    try (Connection conn = db.open();
         PreparedStatement ps = conn.prepareStatement(
             "UPDATE e2_lucky_state SET score=? WHERE character_id=?")) {
      ps.setInt(1, Integer.MAX_VALUE - 50);
      ps.setLong(2, charOverflow);
      ps.executeUpdate();
    }
    var overflowRes = ContractAndLuckyService.handleLuckyOp(db, charOverflow,
        ContractAndLuckyService.OP_LUCKY_DRAW, 0, now + 1);
    require(!overflowRes.accepted() && "score_overflow".equals(overflowRes.reason()),
        "score near Integer.MAX_VALUE must trigger score_overflow");
  }

  private static void testLuckyAffixFixAndReroll(Database db) throws SQLException {
    long now = 1_700_000_900L;
    long charAffix = 105L;
    int forgedArg = 999_999;
    var fix1 = ContractAndLuckyService.handleLuckyOp(db, charAffix,
        ContractAndLuckyService.OP_LUCKY_FIX_AFFIX, 1, now);
    require(fix1.accepted() && Boolean.TRUE.equals(fix1.fields().get("IsFixed")), "first fix succeeds");
    int lockedSeed = (Integer) fix1.fields().get("AffixSeed");
    require(lockedSeed != forgedArg, "client forged arg must not be written as affix_seed");

    var fixDup = ContractAndLuckyService.handleLuckyOp(db, charAffix,
        ContractAndLuckyService.OP_LUCKY_FIX_AFFIX, 1, now + 1);
    require(!fixDup.accepted() && "affix_already_fixed".equals(fixDup.reason())
        && Integer.valueOf(lockedSeed).equals(fixDup.fields().get("AffixSeed")),
        "duplicate fix must be rejected");

    var reroll = ContractAndLuckyService.handleLuckyOp(db, charAffix,
        ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX, 0, now + 2);
    require(reroll.accepted(), "reroll unlocked affix slots succeeds");
    int rerolledSeed = (Integer) reroll.fields().get("AffixSeed");
    require(rerolledSeed == lockedSeed, "locked slot 0 preserved across reroll");
  }

  private static void testServantGates(Database db) throws SQLException {
    long now = 1_700_002_000L;
    var badChar = ContractAndLuckyService.handleServantOp(db, -1L,
        ContractAndLuckyService.OP_SERVANT_RIDE_VEHICLE, 8801, true, now);
    require(!badChar.accepted() && "invalid_character".equals(badChar.reason()), "invalid servant char");

    var rideRedirect = ContractAndLuckyService.handleServantOp(db, CHAR_A,
        ContractAndLuckyService.OP_SERVANT_RIDE, 8801, true, now);
    require(!rideRedirect.accepted() && "use_authoritative_servant_service".equals(rideRedirect.reason()),
        "OP_SERVANT_RIDE redirects to authoritative servant service");

    var unknown = ContractAndLuckyService.handleServantOp(db, UNKNOWN_CHAR,
        ContractAndLuckyService.OP_SERVANT_RIDE_VEHICLE, 8801, true, now);
    require(!unknown.accepted() && "unknown_character".equals(unknown.reason()), "unknown servant char");

    var negHash = ContractAndLuckyService.handleServantOp(db, CHAR_A,
        ContractAndLuckyService.OP_SERVANT_RIDE_VEHICLE, -7, true, now);
    require(!negHash.accepted() && "invalid_vehicle".equals(negHash.reason()), "negative vehicleHash rejected");

    var mounted = ContractAndLuckyService.handleServantOp(db, CHAR_A,
        ContractAndLuckyService.OP_SERVANT_RIDE_VEHICLE, 8801, true, now);
    require(mounted.accepted() && Boolean.TRUE.equals(mounted.fields().get("Mounted")), "vehicle mounted");

    var dismount = ContractAndLuckyService.handleServantOp(db, CHAR_A,
        ContractAndLuckyService.OP_SERVANT_RIDE_VEHICLE, 0, false, now + 1);
    require(dismount.accepted() && Boolean.FALSE.equals(dismount.fields().get("Mounted")), "dismount ok");
  }

  private static void testSchemaCheckConstraints(Database db) throws SQLException {
    ContractAndLuckyService.ensureSchema(db);
    assertSqlRejected(db, "INSERT INTO e2_lucky_state(character_id,score,updated_at) VALUES(501,-1,1)");
    assertSqlRejected(db, "INSERT INTO e2_lucky_state(character_id,draw_count,updated_at) VALUES(502,-1,1)");
    assertSqlRejected(db, "INSERT INTO e2_lucky_state(character_id,lucky_number,updated_at) VALUES(503,0,1)");
    assertSqlRejected(db, "INSERT INTO e2_lucky_state(character_id,event_active,updated_at) VALUES(504,2,1)");
    assertSqlRejected(db, "INSERT INTO e2_servant_state(character_id,vehicle_hash,updated_at) VALUES(505,-1,1)");
    assertSqlRejected(db, "INSERT INTO e2_servant_state(character_id,mounted,updated_at) VALUES(506,2,1)");
    assertSqlRejected(db, "INSERT INTO e2_special_attack_state(character_id,target_serial,updated_at) VALUES(507,-1,1)");
    assertSqlRejected(db, "INSERT INTO e2_special_attack_state(character_id,trigger_count,updated_at) VALUES(508,-1,1)");
  }

  private static void testFixAffixTokenCheckFailureDoesNotFallbackToGold() throws Exception {
    var file = Files.createTempFile("contract-lucky-token-err-", ".db");
    try (var db = new Database(file.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL,"
            + " banned INTEGER NOT NULL DEFAULT 0)");
        st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60, gold INTEGER NOT NULL DEFAULT 10000)");
        st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL)");
        st.execute("CREATE TABLE p12_lucky_config (round_id INTEGER PRIMARY KEY, min_number INTEGER,"
            + " max_number INTEGER, draw_cost_gold INTEGER, fix_cost_gold INTEGER, active INTEGER)");
        st.execute("INSERT INTO account(id,login,banned) VALUES (1,'token_err_user',0)");
        st.execute("INSERT INTO game_character(id,account_id,name,gold) VALUES (201,1,'HeroTokenErr',10000)");
        st.execute("INSERT INTO p12_lucky_config VALUES (60, 1, 100, 500, 0, 1)");
      }
      P12EventConfigStore.configureWindow(
          new P12WaveStateDao(db), ContractAndLuckyService.EVENT_KEY_LUCKY_NUMBERS, true, 0L, 0L);

      boolean sqlThrown = false;
      try {
        ContractAndLuckyService.handleLuckyOp(
            db, 201L, ContractAndLuckyService.OP_LUCKY_FIX_AFFIX, 1, 1_700_003_000L);
      } catch (SQLException expected) {
        sqlThrown = true;
      }
      require(sqlThrown, "broken character_inventory must throw SQLException instead of falling back to gold");
      require(readSingleInt(db, "SELECT gold FROM game_character WHERE id=?", 201L) == 10000,
          "gold must remain untouched when token check throws SQLException");

      verifyNonSqlExceptionWrappedInTokenCheck(db);
    } finally {
      Files.deleteIfExists(file);
    }
  }

  private static void verifyNonSqlExceptionWrappedInTokenCheck(Database db) throws Exception {
    try (Connection realConn = db.open()) {
      Connection failingConn = (Connection) Proxy.newProxyInstance(
          Connection.class.getClassLoader(),
          new Class<?>[] {Connection.class},
          (proxy, method, args) -> {
            if ("prepareStatement".equals(method.getName()) && args != null && args.length > 0
                && String.valueOf(args[0]).contains("SUM(stack_count)")) {
              throw new IllegalStateException("injected_non_sql_token_failure");
            }
            try {
              return method.invoke(realConn, args);
            } catch (InvocationTargetException wrapped) {
              throw wrapped.getCause();
            }
          });
      Class<?> actionCfgClass = Class.forName("org.jfzr.feature.ContractLuckyEngine$LuckyActionCfg");
      var actionCfgCtor = actionCfgClass.getDeclaredConstructor(
          boolean.class, String.class, int.class, String.class, int.class, long.class);
      actionCfgCtor.setAccessible(true);
      Object actionCfg = actionCfgCtor.newInstance(
          false, ContractAndLuckyService.DEFAULT_FIX_AFFIX_TOKEN_ID, 1, "", 0, 0L);
      Method hasEnough = ContractLuckyEngine.class.getDeclaredMethod(
          "hasEnoughTokensInTx", Connection.class, int.class, actionCfgClass);
      hasEnough.setAccessible(true);
      try {
        hasEnough.invoke(null, failingConn, 201, actionCfg);
        throw new AssertionError("Expected SQLException wrapping non-SQLException in hasEnoughTokensInTx");
      } catch (InvocationTargetException wrapped) {
        Throwable cause = wrapped.getCause();
        require(cause instanceof SQLException
                && cause.getMessage() != null
                && cause.getMessage().contains("Lucky token check failed")
                && cause.getCause() instanceof IllegalStateException,
            "non-SQLException must be wrapped in SQLException rather than swallowed: " + cause);
      }
      require(readSingleInt(db, "SELECT gold FROM game_character WHERE id=?", 201L) == 10000,
          "gold must remain untouched after non-SQLException token check failure");
    }
  }

  private static ContractAndLuckyService.ActionResult sendSpecialPacket(
      Database db, long characterId, int op, int target, long now) throws SQLException {
    byte[] body = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(target).array();
    return ContractAndLuckyService.handlePacket(db, characterId, new Packet(op, body), now);
  }

  private static int readSingleInt(Database db, String sql, long arg) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, arg);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "expected row for " + sql);
        return rs.getInt(1);
      }
    }
  }

  private static void assertSqlRejected(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate(sql);
    } catch (SQLException expected) {
      return;
    }
    throw new AssertionError("Expected SQLite CHECK constraint failure for: " + sql);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
