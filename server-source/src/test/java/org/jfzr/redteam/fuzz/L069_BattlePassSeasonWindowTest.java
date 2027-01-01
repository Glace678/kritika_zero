/* 【模块职责】验证 L069_BattlePassSeasonWindowGuard 的跨季积分隔离、短赛季 ends_at 过期拒购、刷新 updated_at 不续命、休赛期拒绝及旧表兼容。
 * 【上游入口与下游输出】创建隔离临时 SQLite 库，调用 L069_BattlePassSeasonWindowGuard、BattlePassRewardService 与 P12WaveStateDao 事务回滚路径。
 * 【线程模型与不变量】单测独占临时库并在退出时清理；所有拒绝场景均断言余额、进度、权益、库存与购买日志 0 漂移。
 * 【安全修改指南（供人类与轻量 AI 阅读）】执行 python3 server-source/build.py 后编译运行 org.jfzr.redteam.fuzz.L069_BattlePassSeasonWindowTest。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.BattlePassRewardService;
import org.jfzr.feature.BattlePassRewardService.DailySyncResult;
import org.jfzr.feature.BattlePassRewardService.SeasonConfig;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.redteam.guards.L069_BattlePassGuard;
import org.jfzr.redteam.guards.L069_BattlePassSeasonWindowGuard;

public final class L069_BattlePassSeasonWindowTest {
  private static final long DAY_SEC = 86400L;
  private static final long DURATION_SEC = L069_BattlePassSeasonWindowGuard.SEASON_DURATION_SECONDS;
  private static final int BP_OID = 9691;
  private static final int BP_PRICE = 500;

  private final Database db;
  private final P12WaveStateDao dao;
  private int assertions;

  private L069_BattlePassSeasonWindowTest(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    initFixtures();
    this.dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
  }

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("l069-bp-season-window-", ".db");
    try (Database database = new Database(dbFile.toString())) {
      L069_BattlePassSeasonWindowTest suite = new L069_BattlePassSeasonWindowTest(database);
      try {
        suite.runAll();
      } finally {
        P12WaveRouter.shutdownBatchEngine(database);
      }
      System.out.println(
          "L069_BattlePassSeasonWindowTest PASS (" + suite.assertions + " assertions)");
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private void initFixtures() throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_daily_mission("
              + "owner INTEGER NOT NULL, mission TEXT NOT NULL, period TEXT NOT NULL,"
              + " accepted_at INTEGER NOT NULL, claimed_at INTEGER,"
              + " points INTEGER NOT NULL DEFAULT 0,"
              + " PRIMARY KEY(owner, mission, period))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS cash_product("
              + "product_id TEXT PRIMARY KEY, oid_product INTEGER NOT NULL DEFAULT 0,"
              + " category TEXT NOT NULL DEFAULT '', price_point INTEGER NOT NULL DEFAULT 0,"
              + " on_shelf INTEGER NOT NULL DEFAULT 1, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
              + " sold_count INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS cash_purchase_log("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER,"
              + " character_id INTEGER, product_id TEXT, price_point INTEGER,"
              + " cash_point_after INTEGER, result TEXT)");
      st.execute(
          "INSERT INTO cash_product(product_id,oid_product,category,price_point,on_shelf,is_cash_usable)"
              + " VALUES('l069_bp_window_pass'," + BP_OID + ",'BATTLE_PASS'," + BP_PRICE + ",1,1)");
      for (int id = 301; id <= 306; id++) {
        st.execute(
            "INSERT INTO account(id,login,cash_point) VALUES("
                + id + ",'l069_win_user_" + id + "',2000)");
        st.execute(
            "INSERT INTO game_character(id,account_id,slot_index,name,level,gold) VALUES("
                + id + "," + id + ",0,'L069WinHero" + id + "',60,10000)");
      }
    }
  }

  private void runAll() throws Exception {
    testEmptyAndMissingTableDefaultS1();
    testCrossSeasonS1ToS2PointIsolation();
    testShortSeasonEndsAtExpiryBlocksWithZeroDrift();
    testConfigureSeasonRefreshUpdatedAtDoesNotExtendExpiry();
    testOffSeasonRejectsWithoutS1Fallback();
    testLegacySchemaWithoutWindowColumnsAndBoundaries();
  }

  private void testEmptyAndMissingTableDefaultS1() throws Exception {
    long now = 1_760_000_000L;
    try (Connection conn = db.open()) {
      SeasonConfig absent =
          L069_BattlePassSeasonWindowGuard.requireActiveUnexpiredSeason(conn, now);
      check(
          BattlePassRewardService.DEFAULT_SEASON.equals(absent.seasonId()),
          "缺表初始化场景应回退默认赛季 S1");
    }
    dao.runAtomic(false, conn -> null);
    execUpdate("DELETE FROM battle_pass_season");
    try (Connection conn = db.open()) {
      SeasonConfig empty =
          L069_BattlePassSeasonWindowGuard.requireActiveUnexpiredSeason(conn, now);
      check(
          BattlePassRewardService.DEFAULT_SEASON.equals(empty.seasonId()),
          "空表初始化场景应回退默认赛季 S1");
      check(empty.startEpochSeconds() == 1L, "默认 S1 起点保持 1L 兼容既有空表语义");
      check(empty.endEpochSeconds() == Long.MAX_VALUE, "默认 S1 终点保持 Long.MAX_VALUE");
    }
  }

  private void testCrossSeasonS1ToS2PointIsolation() throws Exception {
    execUpdate("DELETE FROM battle_pass_season");
    execUpdate("DELETE FROM battle_pass_progress");
    execUpdate("DELETE FROM p4_daily_mission");

    long s1Start = 1_750_000_000L;
    long s1End = s1Start + 30L * DAY_SEC;
    long s2Start = s1End;
    long s2End = s2Start + 30L * DAY_SEC;
    long s2DayOneNow = s2Start + 3600L;

    insertSeason("S1", 0, 50, 2, s1Start, s1End, s1Start);
    insertSeason("S2", 1, 50, 2, s2Start, s2End, s2Start);

    // 老角色 301 在 S1 累计 5000 每日任务积分（10 条 * 500 分）
    for (int i = 0; i < 10; i++) {
      long claimedAt = s1Start + (i + 1L) * DAY_SEC;
      insertDailyMission(301, "s1_m_" + i, "2025-06-0" + (i + 1), claimedAt - 60L, claimedAt, 500);
    }

    SeasonConfig unifiedS2;
    SeasonConfig legacyS2;
    try (Connection conn = db.open()) {
      unifiedS2 =
          L069_BattlePassSeasonWindowGuard.requireActiveUnexpiredSeason(conn, s2DayOneNow);
      legacyS2 = L069_BattlePassGuard.requireActiveUnexpiredSeason(conn, s2DayOneNow);
    }
    check("S2".equals(unifiedS2.seasonId()), "统一守卫应解析当前活跃赛季 S2");
    check(unifiedS2.startEpochSeconds() == s2Start, "统一守卫 5 参 SeasonConfig 必须携带 S2.started_at");
    check(unifiedS2.endEpochSeconds() == s2End, "统一守卫 5 参 SeasonConfig 必须携带 S2.ends_at");
    check(
        legacyS2.startEpochSeconds() == 1L && legacyS2.endEpochSeconds() == Long.MAX_VALUE,
        "基线对照：旧守卫调用 3 参构造硬编码全历史窗口");

    DailySyncResult dayOneSync = BattlePassRewardService.syncProgressFromDailyTodo(dao, 301, unifiedS2);
    check(dayOneSync.bpPoints() == 0, "S2 首日未领新任务时 S1 历史 5000 分不得滚入 S2");
    check(dayOneSync.unlockedStep() == 0, "S2 首日同步等级必须保持 0 级");
    check(
        queryLong("SELECT COUNT(*) FROM battle_pass_progress WHERE character_id=301 AND season_id='S2'")
            == 0L,
        "S2 首日 0 积分不得推进写入 battle_pass_progress");

    // 边界验证：claimed_at == S2.started_at - 1 不可计入；claimed_at == S2.ends_at（右开）不可计入
    insertDailyMission(301, "s1_edge", "2025-07-00", s2Start - 10L, s2Start - 1L, 1000);
    insertDailyMission(301, "s3_edge", "2025-08-01", s2End - 10L, s2End, 1000);
    DailySyncResult boundarySync = BattlePassRewardService.syncProgressFromDailyTodo(dao, 301, unifiedS2);
    check(boundarySync.bpPoints() == 0 && boundarySync.unlockedStep() == 0, "窗口外边界积分必须被排除");

    // 在 [S2.started_at, S2.ends_at) 内领取 200 分，正确推进至 2 级
    insertDailyMission(301, "s2_m_1", "2025-07-01", s2Start, s2Start, 200);
    DailySyncResult s2ClaimSync = BattlePassRewardService.syncProgressFromDailyTodo(dao, 301, unifiedS2);
    check(s2ClaimSync.bpPoints() == 200, "S2 窗口内领取 200 分应准确计入");
    check(s2ClaimSync.unlockedStep() == 2, "S2 窗口内 200 分应推进至 2 级而非叠加 S1 跳满 50 级");
  }

  private void testShortSeasonEndsAtExpiryBlocksWithZeroDrift() throws Exception {
    execUpdate("DELETE FROM battle_pass_season");
    execUpdate("DELETE FROM battle_pass_progress");
    execUpdate("DELETE FROM p12_cashshop_entitlement");

    long start = 1_760_000_000L;
    long endsAt = start + 14L * DAY_SEC;
    long now = endsAt + 3600L; // ends_at < now < updated_at + 30d

    insertSeason("S_SHORT_14D", 1, 50, 2, start, endsAt, start);

    try (Connection conn = db.open()) {
      SeasonConfig legacyWrong = L069_BattlePassGuard.resolveActiveUnexpiredSeason(conn, now);
      check(
          legacyWrong != null && "S_SHORT_14D".equals(legacyWrong.seasonId()),
          "基线对照：旧守卫无视 ends_at，在 14 天短赛季到期后仍误判有效");
      expectRejected(conn, now, "14 天短赛季 ends_at < now < updated_at + 30d 必须被统一守卫拒绝");
      expectRejected(conn, endsAt, "恰好达到 ends_at == now 必须拒绝");
      SeasonConfig oneSecBefore =
          L069_BattlePassSeasonWindowGuard.requireActiveUnexpiredSeason(conn, endsAt - 1L);
      check("S_SHORT_14D".equals(oneSecBefore.seasonId()), "ends_at - 1s 仍应视为有效");
    }

    // 模拟 0xE58D 购买事务 postHook 接入 L069_BattlePassSeasonWindowGuard：扣款/权益/库存全量回滚 0 漂移
    assertGuardedPurchaseRejectedWithZeroDrift(302, "S_SHORT_14D", now, "短赛季到期 0xE58D 购买");
  }

  private void testConfigureSeasonRefreshUpdatedAtDoesNotExtendExpiry() throws Exception {
    execUpdate("DELETE FROM battle_pass_season");

    long start = 1_760_000_000L;
    long endsAt = start + 14L * DAY_SEC;
    long afterExpiry = endsAt + 2L * DAY_SEC;

    // 场景 A：显式 ends_at 已到期，随后管理员修改配置把 updated_at 刷新到 afterExpiry（或调用 configureSeason）
    insertSeason("S_REFRESH_ENDS", 1, 50, 2, start, endsAt, start);
    try (Connection conn = db.open()) {
      BattlePassRewardService.configureSeason(conn, "S_REFRESH_ENDS", true, 45, 2);
    }
    execUpdate("UPDATE battle_pass_season SET updated_at=" + afterExpiry + " WHERE season_id='S_REFRESH_ENDS'");
    try (Connection conn = db.open()) {
      expectRejected(conn, afterExpiry, "刷新 updated_at 后不得给已过 ends_at 的赛季续命");
    }

    // 场景 B：仅有 started_at 无 ends_at，超过 started_at + 30d 后刷新 updated_at 亦不得续命
    execUpdate("DELETE FROM battle_pass_season");
    long after30d = start + DURATION_SEC + 60L;
    insertSeason("S_REFRESH_START", 1, 50, 2, start, null, after30d);
    try (Connection conn = db.open()) {
      expectRejected(conn, after30d, "仅设 started_at 时刷新 updated_at 不得推迟 started_at + 30d 到期");
    }
  }

  private void testOffSeasonRejectsWithoutS1Fallback() throws Exception {
    execUpdate("DELETE FROM battle_pass_season");
    long now = 1_765_000_000L;
    insertSeason("S1", 0, 50, 2, now - 60L * DAY_SEC, now - 30L * DAY_SEC, now - 60L * DAY_SEC);
    insertSeason("S2", 0, 50, 2, now - 5L * DAY_SEC, now + 25L * DAY_SEC, now - 5L * DAY_SEC);

    try (Connection conn = db.open()) {
      expectRejected(conn, now, "休赛期（全部 active=0）必须拒绝且严禁回退 S1");
    }
    assertGuardedPurchaseRejectedWithZeroDrift(303, "S1", now, "休赛期 0xE58D 购买");
  }

  private void testLegacySchemaWithoutWindowColumnsAndBoundaries() throws Exception {
    Path legacyDbFile = Files.createTempFile("l069-bp-legacy-", ".db");
    try (Database legacyDb = new Database(legacyDbFile.toString());
        Connection conn = legacyDb.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE battle_pass_season("
              + "season_id TEXT PRIMARY KEY, active INTEGER NOT NULL,"
              + " max_step INTEGER NOT NULL, max_grade INTEGER NOT NULL,"
              + " updated_at INTEGER NOT NULL)");
      long updatedAt = 1_770_000_000L;
      long fallbackEnd = updatedAt + DURATION_SEC;
      st.execute(
          "INSERT INTO battle_pass_season(season_id,active,max_step,max_grade,updated_at)"
              + " VALUES('S_LEGACY',1,50,2," + updatedAt + ")");

      SeasonConfig valid =
          L069_BattlePassSeasonWindowGuard.requireActiveUnexpiredSeason(conn, fallbackEnd - 1L);
      check("S_LEGACY".equals(valid.seasonId()), "缺 started_at/ends_at 旧表应正常解析");
      check(valid.startEpochSeconds() == updatedAt, "旧表缺列时起点回退 updated_at");
      check(valid.endEpochSeconds() == fallbackEnd, "旧表缺列时终点回退 updated_at + 30d");
      expectRejected(conn, fallbackEnd, "旧表缺列达到 updated_at + 30d 边界必须拒绝");
      expectRejected(conn, fallbackEnd + 1L, "旧表缺列超期 1 秒必须拒绝");
    } finally {
      Files.deleteIfExists(legacyDbFile);
      Files.deleteIfExists(Path.of(legacyDbFile + "-wal"));
      Files.deleteIfExists(Path.of(legacyDbFile + "-shm"));
    }

    // 异常时间窗 fail-closed：倒挂窗口与零时间戳
    execUpdate("DELETE FROM battle_pass_season");
    insertSeason("S_INVERTED", 1, 50, 2, 1_770_000_100L, 1_770_000_100L, 1_770_000_100L);
    try (Connection conn = db.open()) {
      expectRejected(conn, 1_770_000_000L, "ends_at <= started_at 畸形窗口必须 fail-closed 拒绝");
    }
    execUpdate("DELETE FROM battle_pass_season");
    insertSeason("S_ZERO", 1, 50, 2, 0L, 0L, 0L);
    try (Connection conn = db.open()) {
      expectRejected(conn, 1_770_000_000L, "started_at 与 updated_at 均为 0 必须 fail-closed 拒绝");
    }
  }

  private void assertGuardedPurchaseRejectedWithZeroDrift(
      int charId, String targetSeason, long nowEpoch, String label) throws Exception {
    long cashBefore = queryLong("SELECT cash_point FROM account WHERE id=" + charId);
    long soldBefore = queryLong("SELECT sold_count FROM cash_product WHERE oid_product=" + BP_OID);
    long logBefore = queryLong("SELECT COUNT(*) FROM cash_purchase_log WHERE character_id=" + charId);
    long entBefore =
        queryLong("SELECT COUNT(*) FROM p12_cashshop_entitlement WHERE character_id=" + charId);
    long progBefore =
        queryLong("SELECT COUNT(*) FROM battle_pass_progress WHERE character_id=" + charId);

    boolean rejected = false;
    try {
      dao.runAtomic(
          true,
          conn -> {
            stageSimulatedPurchaseWrites(conn, charId, targetSeason, cashBefore, nowEpoch);
            SeasonConfig active =
                L069_BattlePassSeasonWindowGuard.requireActiveUnexpiredSeason(conn, nowEpoch);
            BattlePassRewardService.unlockGrade(
                conn, charId, active.seasonId(), BattlePassRewardService.PAID_GRADE, true);
            return null;
          });
    } catch (BusinessRejectionException expected) {
      rejected = true;
    }

    check(rejected, label + " 必须抛出 BusinessRejectionException 并回滚事务");
    check(
        queryLong("SELECT cash_point FROM account WHERE id=" + charId) == cashBefore,
        label + " cash_point 0 漂移");
    check(
        queryLong("SELECT sold_count FROM cash_product WHERE oid_product=" + BP_OID) == soldBefore,
        label + " sold_count 0 漂移");
    check(
        queryLong("SELECT COUNT(*) FROM cash_purchase_log WHERE character_id=" + charId) == logBefore,
        label + " cash_purchase_log 0 漂移");
    check(
        queryLong("SELECT COUNT(*) FROM p12_cashshop_entitlement WHERE character_id=" + charId)
            == entBefore,
        label + " p12_cashshop_entitlement 0 漂移");
    check(
        queryLong("SELECT COUNT(*) FROM battle_pass_progress WHERE character_id=" + charId)
            == progBefore,
        label + " battle_pass_progress 0 漂移");
  }

  private void stageSimulatedPurchaseWrites(
      Connection conn, int charId, String targetSeason, long cashBefore, long nowEpoch)
      throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("UPDATE account SET cash_point = cash_point - ? WHERE id = ?")) {
      ps.setInt(1, BP_PRICE);
      ps.setInt(2, charId);
      ps.executeUpdate();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "UPDATE cash_product SET sold_count = sold_count + 1 WHERE oid_product = ?")) {
      ps.setInt(1, BP_OID);
      ps.executeUpdate();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO p12_cashshop_entitlement"
                + "(character_id,product_key,quantity,expires_at,updated_at) VALUES(?,?,1,?,?)")) {
      ps.setInt(1, charId);
      ps.setString(2, "battle_pass:" + targetSeason + ":" + BP_OID);
      ps.setLong(3, nowEpoch * 1000L);
      ps.setLong(4, nowEpoch * 1000L);
      ps.executeUpdate();
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO cash_purchase_log"
                + "(account_id,character_id,product_id,price_point,cash_point_after,result)"
                + " VALUES(?,?,'l069_bp_window_pass',?,?,'OK')")) {
      ps.setInt(1, charId);
      ps.setInt(2, charId);
      ps.setInt(3, BP_PRICE);
      ps.setLong(4, cashBefore - BP_PRICE);
      ps.executeUpdate();
    }
  }

  private void expectRejected(Connection conn, long nowEpochSeconds, String message)
      throws SQLException {
    boolean rejected = false;
    try {
      L069_BattlePassSeasonWindowGuard.requireActiveUnexpiredSeason(conn, nowEpochSeconds);
    } catch (BusinessRejectionException expected) {
      rejected = true;
    }
    check(rejected, message);
    check(
        L069_BattlePassSeasonWindowGuard.resolveActiveUnexpiredSeason(conn, nowEpochSeconds) == null,
        message + " (resolve 返回 null)");
  }

  private void insertSeason(
      String seasonId,
      int active,
      int maxStep,
      int maxGrade,
      Long startedAt,
      Long endsAt,
      long updatedAt)
      throws Exception {
    String sql =
        "INSERT INTO battle_pass_season"
            + "(season_id,active,max_step,max_grade,started_at,ends_at,updated_at)"
            + " VALUES(?,?,?,?,?,?,?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonId);
      ps.setInt(2, active);
      ps.setInt(3, maxStep);
      ps.setInt(4, maxGrade);
      if (startedAt == null) {
        ps.setNull(5, java.sql.Types.INTEGER);
      } else {
        ps.setLong(5, startedAt);
      }
      if (endsAt == null) {
        ps.setNull(6, java.sql.Types.INTEGER);
      } else {
        ps.setLong(6, endsAt);
      }
      ps.setLong(7, updatedAt);
      ps.executeUpdate();
    }
  }

  private void insertDailyMission(
      int owner, String mission, String period, long acceptedAt, long claimedAt, int points)
      throws Exception {
    String sql =
        "INSERT INTO p4_daily_mission(owner,mission,period,accepted_at,claimed_at,points)"
            + " VALUES(?,?,?,?,?,?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, owner);
      ps.setString(2, mission);
      ps.setString(3, period);
      ps.setLong(4, acceptedAt);
      ps.setLong(5, claimedAt);
      ps.setInt(6, points);
      ps.executeUpdate();
    }
  }

  private void execUpdate(String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.executeUpdate(sql);
    }
  }

  private long queryLong(String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "查询返回空结果: " + sql);
      return rs.getLong(1);
    }
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L069_BattlePassSeasonWindowTest 失败: " + message);
    }
    assertions++;
  }
}
