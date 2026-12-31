/* 【模块职责】验证 L130 批次 A DAO 的 32 位累加饱和上限、非法负增量拦截与二级密码时间戳防溢出。
 * 【上游入口与下游输出】独立运行于临时目录隔离 SQLite 库；调用 P12WaveStateDao、AccountDao 与 SessionValuesDao。
 * 【线程模型与不变量】单线程隔离库执行，不接触真实存档或全局配置，所有边界断言必须逐项通过。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 WaveCharacterState、AccountDao 或 SessionValuesDao 数值/时间逻辑后运行本测试。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.feature.FeaturePackets;

public final class L130Int32OverflowAndNegativeWriteTest {
  private static int checks = 0;

  private L130Int32OverflowAndNegativeWriteTest() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("jfzr-l130-overflow-");
    Path dbPath = root.resolve("l130.db");
    try (Database db = new Database(dbPath.toString())) {
      installSchema(db);
      verifyWaveCharacterState(db);
      verifyAccountCashPoint(db);
      verifyConsumeFatigue(db);
      verifySecondPasswordTimestamps(db);
    }
    System.out.println("L130Int32OverflowAndNegativeWriteTest PASS (" + checks + " checks)");
  }

  private static void installSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE account ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "login TEXT NOT NULL UNIQUE,"
              + "password_hash TEXT NOT NULL DEFAULT '',"
              + "publisher TEXT NOT NULL DEFAULT 'tencent',"
              + "banned INTEGER NOT NULL DEFAULT 0,"
              + "cash_point INTEGER NOT NULL DEFAULT 0,"
              + "last_login_at TEXT)");
      st.execute(
          "CREATE TABLE account_login_profile ("
              + "account_id INTEGER PRIMARY KEY,"
              + "second_password_reset TEXT)");
      st.execute(
          "CREATE TABLE fatigue_rule ("
              + "id INTEGER PRIMARY KEY,"
              + "base_max INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE character_fatigue ("
              + "character_id INTEGER PRIMARY KEY,"
              + "business_day TEXT NOT NULL,"
              + "base_spent INTEGER NOT NULL DEFAULT 0,"
              + "membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO fatigue_rule(id, base_max) VALUES(1, 100)");
    }
  }

  private static void verifyWaveCharacterState(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db);
    try (Connection conn = db.open()) {
      dao.ensureSchema(conn);
    }

    // 1) grantEntitlement: 0 和 -5 必须抛 IllegalArgumentException 且不写库
    expectIllegalArg(() -> dao.grantEntitlement(1001, "pkg_zero", 0, 0L), "grantEntitlement(0) 拒绝");
    expectIllegalArg(
        () -> dao.grantEntitlement(1001, "pkg_neg", -5, 0L), "grantEntitlement(-5) 拒绝");
    check(
        countRows(db, "SELECT COUNT(*) FROM p12_cashshop_entitlement WHERE character_id = 1001")
            == 0L,
        "grantEntitlement 非法增量不写库");

    int seededEntitlement =
        dao.grantEntitlement(1001, "pkg_cap", Integer.MAX_VALUE - 2, 0L);
    check(seededEntitlement == Integer.MAX_VALUE - 2, "grantEntitlement 初始写入正确");
    int cappedEntitlement = dao.grantEntitlement(1001, "pkg_cap", 10, 0L);
    check(cappedEntitlement == Integer.MAX_VALUE, "grantEntitlement 超上限返回 2147483647");
    check(
        queryLong(
                db,
                "SELECT quantity FROM p12_cashshop_entitlement "
                    + "WHERE character_id = 1001 AND product_key = 'pkg_cap'")
            == Integer.MAX_VALUE,
        "grantEntitlement 落盘封顶 2147483647");

    // 2) incrementProgressionLevel: -1 拒绝且不写库；0 合法；超上限封顶
    expectIllegalArg(
        () -> dao.incrementProgressionLevel(1002, "prog_neg", "S", -1),
        "incrementProgressionLevel(-1) 拒绝");
    check(
        countRows(db, "SELECT COUNT(*) FROM p12_progression_state WHERE character_id = 1002") == 0L,
        "incrementProgressionLevel 负增量不写库");
    check(
        dao.incrementProgressionLevel(1002, "prog_zero", "S", 0) == 0,
        "incrementProgressionLevel(0) 合法");
    dao.incrementProgressionLevel(1002, "prog_cap", "S", Integer.MAX_VALUE - 2);
    int cappedProg = dao.incrementProgressionLevel(1002, "prog_cap", "S", 10);
    check(cappedProg == Integer.MAX_VALUE, "incrementProgressionLevel 超上限返回 2147483647");
    check(
        dao.loadProgressionLevel(1002, "prog_cap", -1) == Integer.MAX_VALUE,
        "incrementProgressionLevel 读取返回 2147483647");
    check(
        queryLong(
                db,
                "SELECT level_value FROM p12_progression_state "
                    + "WHERE character_id = 1002 AND state_key = 'prog_cap'")
            == Integer.MAX_VALUE,
        "incrementProgressionLevel 落盘封顶 2147483647");

    // 3) incrementEventProgress: -1 拒绝且不写库；0 合法；超上限封顶
    expectIllegalArg(
        () -> dao.incrementEventProgress(1003, "evt_neg", -1),
        "incrementEventProgress(-1) 拒绝");
    check(
        countRows(db, "SELECT COUNT(*) FROM p12_event_progress WHERE character_id = 1003") == 0L,
        "incrementEventProgress 负增量不写库");
    check(dao.incrementEventProgress(1003, "evt_zero", 0) == 0, "incrementEventProgress(0) 合法");
    dao.incrementEventProgress(1003, "evt_cap", Integer.MAX_VALUE - 2);
    int cappedEvent = dao.incrementEventProgress(1003, "evt_cap", 10);
    check(cappedEvent == Integer.MAX_VALUE, "incrementEventProgress 超上限返回 2147483647");
    check(
        dao.loadEventProgress(1003, "evt_cap") == Integer.MAX_VALUE,
        "incrementEventProgress 读取返回 2147483647");
    check(
        queryLong(
                db,
                "SELECT progress_value FROM p12_event_progress "
                    + "WHERE character_id = 1003 AND event_key = 'evt_cap'")
            == Integer.MAX_VALUE,
        "incrementEventProgress 落盘封顶 2147483647");
  }

  private static void verifyAccountCashPoint(Database db) throws Exception {
    AccountDao accountDao = new AccountDao(db);
    AccountDao.Account upperAccount = accountDao.findOrCreate("l130_upper", "pw");
    accountDao.adjustCashPoint(upperAccount.id(), 2147483640);
    accountDao.adjustCashPoint(upperAccount.id(), 100);
    check(
        accountDao.cashPoint(upperAccount.id()) == Integer.MAX_VALUE,
        "adjustCashPoint 超上限返回 2147483647");
    check(
        queryLong(db, "SELECT cash_point FROM account WHERE id = " + upperAccount.id())
            == Integer.MAX_VALUE,
        "adjustCashPoint 落盘封顶 2147483647");

    AccountDao.Account lowerAccount = accountDao.findOrCreate("l130_lower", "pw");
    accountDao.adjustCashPoint(lowerAccount.id(), 10);
    accountDao.adjustCashPoint(lowerAccount.id(), -50);
    check(accountDao.cashPoint(lowerAccount.id()) == 0, "adjustCashPoint 扣减下限返回 0");
    check(
        queryLong(db, "SELECT cash_point FROM account WHERE id = " + lowerAccount.id()) == 0L,
        "adjustCashPoint 落盘下限为 0");
  }

  private static void verifyConsumeFatigue(Database db) throws Exception {
    VipEffectsDao.Active noVip = new VipEffectsDao.Active(0, "", false, Map.of());
    LocalDate day = LocalDate.of(2026, 12, 30);
    try (Connection conn = db.open()) {
      expectIllegalArg(
          () -> SessionValuesDao.consumeFatigue(conn, 2001L, noVip, day, -1),
          "consumeFatigue(-1) 抛 IllegalArgumentException");
      check(
          countRows(db, "SELECT COUNT(*) FROM character_fatigue WHERE character_id = 2001") == 0L,
          "consumeFatigue(-1) 不写入体力表");

      boolean zeroOk = SessionValuesDao.consumeFatigue(conn, 2001L, noVip, day, 0);
      check(zeroOk, "consumeFatigue(0) 返回 true");
      check(
          countRows(db, "SELECT COUNT(*) FROM character_fatigue WHERE character_id = 2001") == 0L,
          "consumeFatigue(0) 不扣除体力");

      boolean normalOk = SessionValuesDao.consumeFatigue(conn, 2001L, noVip, day, 15);
      check(normalOk, "consumeFatigue(15) 正常扣除返回 true");
      check(
          queryLong(db, "SELECT base_spent FROM character_fatigue WHERE character_id = 2001") == 15L,
          "consumeFatigue(15) 正确落盘已消耗体力");
    }
  }

  private static void verifySecondPasswordTimestamps(Database db) throws Exception {
    SessionValuesDao dao = new SessionValuesDao(db);
    long nearMaxNow = Long.MAX_VALUE - 10L;

    // 1) authenticateSecondPassword 5 次失败锁定饱和至 Long.MAX_VALUE
    long authAccount = 3001L;
    seedSecondPasswordAccount(db, dao, authAccount);
    for (int attempt = 0; attempt < SessionValuesDao.SECOND_PASSWORD_MAX_FAILURES; attempt++) {
      SessionValuesDao.SecondPasswordOutcome outcome =
          dao.authenticateSecondPassword(authAccount, "wrong", nearMaxNow);
      check(!outcome.success(), "authenticateSecondPassword 错误密码应失败");
    }
    check(
        readLockedUntilMs(db, authAccount) == Long.MAX_VALUE,
        "authenticateSecondPassword 锁定时间戳饱和至 Long.MAX_VALUE");

    // 2) changeSecondPassword 5 次失败锁定饱和至 Long.MAX_VALUE
    long changeAccount = 3002L;
    seedSecondPasswordAccount(db, dao, changeAccount);
    for (int attempt = 0; attempt < SessionValuesDao.SECOND_PASSWORD_MAX_FAILURES; attempt++) {
      SessionValuesDao.SecondPasswordOutcome outcome =
          dao.changeSecondPassword(changeAccount, "wrong", "654321", nearMaxNow);
      check(!outcome.success(), "changeSecondPassword 错误旧密码应失败");
    }
    check(
        readLockedUntilMs(db, changeAccount) == Long.MAX_VALUE,
        "changeSecondPassword 锁定时间戳饱和至 Long.MAX_VALUE");

    // 3) deleteSecondPassword 5 次失败锁定饱和至 Long.MAX_VALUE
    long deleteAccount = 3003L;
    seedSecondPasswordAccount(db, dao, deleteAccount);
    for (int attempt = 0; attempt < SessionValuesDao.SECOND_PASSWORD_MAX_FAILURES; attempt++) {
      SessionValuesDao.SecondPasswordOutcome outcome =
          dao.deleteSecondPassword(deleteAccount, "wrong", nearMaxNow);
      check(!outcome.success(), "deleteSecondPassword 错误密码应失败");
    }
    check(
        readLockedUntilMs(db, deleteAccount) == Long.MAX_VALUE,
        "deleteSecondPassword 锁定时间戳饱和至 Long.MAX_VALUE");

    // 4) requestResetSecondPassword 在极端 nowMs 下不抛异常且无负时间戳回绕
    long resetAccount = 3004L;
    seedSecondPasswordAccount(db, dao, resetAccount);
    SessionValuesDao.SecondPasswordOutcome resetOutcome =
        dao.requestResetSecondPassword(resetAccount, nearMaxNow);
    check(resetOutcome.success(), "requestResetSecondPassword 极端时间戳不抛异常且成功");
    check(resetOutcome.resetDateTimeMicros() > 0L, "requestResetSecondPassword 返回正微秒时间戳");
    long effectiveMs =
        queryLong(
            db,
            "SELECT reset_effective_at_ms FROM account_secondary_password_state "
                + "WHERE account_id = "
                + resetAccount);
    check(effectiveMs > 0L, "requestResetSecondPassword 落盘正毫秒时间戳");
    String resetIso =
        queryString(
            db,
            "SELECT second_password_reset FROM account_login_profile WHERE account_id = "
                + resetAccount);
    LocalDateTime parsed = FeaturePackets.parseExpire(resetIso);
    check(parsed != null && parsed.getYear() == 9999, "requestResetSecondPassword ISO 时间可安全解析");
  }

  private static void seedSecondPasswordAccount(
      Database db, SessionValuesDao dao, long accountId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement insertProfile =
            conn.prepareStatement(
                "INSERT OR IGNORE INTO account_login_profile(account_id, second_password_reset) "
                    + "VALUES(?, NULL)")) {
      insertProfile.setLong(1, accountId);
      insertProfile.executeUpdate();
    }
    SessionValuesDao.SecondPasswordOutcome created = dao.createSecondPassword(accountId, "123456");
    check(created.success(), "初始化二级密码成功");
  }

  private static long readLockedUntilMs(Database db, long accountId) throws Exception {
    return queryLong(
        db,
        "SELECT locked_until_ms FROM account_secondary_password_state WHERE account_id = "
            + accountId);
  }

  private static long countRows(Database db, String sql) throws Exception {
    return queryLong(db, sql);
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      if (!rs.next()) {
        throw new AssertionError("查询无结果: " + sql);
      }
      return rs.getLong(1);
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      if (!rs.next()) {
        throw new AssertionError("查询无结果: " + sql);
      }
      return rs.getString(1);
    }
  }

  @FunctionalInterface
  private interface ThrowingWork {
    void run() throws Exception;
  }

  private static void expectIllegalArg(ThrowingWork work, String label) {
    try {
      work.run();
    } catch (IllegalArgumentException expected) {
      checks++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError(label + " 抛出了非预期异常: " + unexpected, unexpected);
    }
    throw new AssertionError(label + " 未抛出 IllegalArgumentException");
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("断言失败: " + label);
    }
    checks++;
  }
}
