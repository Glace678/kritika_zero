/* 【模块职责】提供无状态、线程安全的二级密码服务端门禁判定与审计日志胶囊（L053）。
 * 【上游入口与下游输出】供 RoleSelection、CharacterLifecycle、GameHandler 1 行接线调用；只读查询 Database/SessionValuesDao 与 Session。
 * 【线程模型与不变量】无可变静态状态，空会话/已撤销/无效账号/锁定期/异常一律 fail-closed，不修改数据库表结构与行数据。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L053_SecondPasswordGateBypassTest 验证。
 */

package org.jfzr.redteam.guards;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L053_SecondPasswordGateGuard {
  private static final Logger log = LoggerFactory.getLogger(L053_SecondPasswordGateGuard.class);
  private static final String TABLE_NAME = "account_secondary_password_state";

  private L053_SecondPasswordGateGuard() {}

  public enum Reason {
    ALLOWED_NOT_CONFIGURED,
    ALLOWED_AUTHENTICATED,
    DENIED_NULL_SESSION,
    DENIED_REVOKED_SESSION,
    DENIED_INVALID_ACCOUNT,
    DENIED_UNAVAILABLE_STORE,
    DENIED_LOCKED_OUT,
    DENIED_UNAUTHENTICATED
  }

  public record GateDecision(
      boolean allowed,
      Reason reason,
      long accountId,
      String actionName,
      long lockedUntilMs,
      int failCount,
      String detail) {
    public String auditMessage() {
      return String.format(
          "action=%s accountId=%d allowed=%s reason=%s failCount=%d lockedUntilMs=%d detail=%s",
          actionName, accountId, allowed, reason, failCount, lockedUntilMs, detail);
    }
  }

  private record StateSnapshot(
      boolean configured, int failCount, long lockedUntilMs) {}

  public static GateDecision evaluateGate(
      SessionValuesDao dao, Session session, long accountId, String actionName) {
    return evaluateGate(dao, session, accountId, actionName, System.currentTimeMillis());
  }

  public static GateDecision evaluateGate(
      SessionValuesDao dao, Session session, long accountId, String actionName, long nowMs) {
    String action = normalizeAction(actionName);
    GateDecision precheck = checkSessionAndAccount(session, accountId, action);
    if (precheck != null) {
      return precheck;
    }
    Database db = extractDatabase(dao);
    if (db == null) {
      return deny(
          Reason.DENIED_UNAVAILABLE_STORE,
          accountId,
          action,
          0L,
          0,
          "SessionValuesDao 或底层数据库连接不可用，按 fail-closed 拒绝");
    }
    return evaluateWithDatabase(db, session, accountId, action, nowMs);
  }

  public static GateDecision evaluateGate(
      Database db, Session session, long accountId, String actionName) {
    return evaluateGate(db, session, accountId, actionName, System.currentTimeMillis());
  }

  public static GateDecision evaluateGate(
      Database db, Session session, long accountId, String actionName, long nowMs) {
    String action = normalizeAction(actionName);
    GateDecision precheck = checkSessionAndAccount(session, accountId, action);
    if (precheck != null) {
      return precheck;
    }
    if (db == null) {
      return deny(
          Reason.DENIED_UNAVAILABLE_STORE,
          accountId,
          action,
          0L,
          0,
          "Database 实例为空，按 fail-closed 拒绝");
    }
    return evaluateWithDatabase(db, session, accountId, action, nowMs);
  }

  public static boolean requireAuthenticated(
      SessionValuesDao dao, Session session, long accountId, String actionName) {
    return requireAuthenticated(dao, session, accountId, actionName, System.currentTimeMillis());
  }

  public static boolean requireAuthenticated(
      SessionValuesDao dao, Session session, long accountId, String actionName, long nowMs) {
    GateDecision decision = evaluateGate(dao, session, accountId, actionName, nowMs);
    logIfDenied(decision);
    return decision.allowed();
  }

  public static boolean requireAuthenticated(
      Database db, Session session, long accountId, String actionName) {
    return requireAuthenticated(db, session, accountId, actionName, System.currentTimeMillis());
  }

  public static boolean requireAuthenticated(
      Database db, Session session, long accountId, String actionName, long nowMs) {
    GateDecision decision = evaluateGate(db, session, accountId, actionName, nowMs);
    logIfDenied(decision);
    return decision.allowed();
  }

  private static GateDecision checkSessionAndAccount(
      Session session, long accountId, String action) {
    if (session == null) {
      return deny(Reason.DENIED_NULL_SESSION, accountId, action, 0L, 0, "会话对象为空");
    }
    if (session.isRevoked()) {
      return deny(Reason.DENIED_REVOKED_SESSION, accountId, action, 0L, 0, "会话已撤销");
    }
    if (accountId <= 0L) {
      return deny(Reason.DENIED_INVALID_ACCOUNT, accountId, action, 0L, 0, "无效账号ID");
    }
    if (session.accountId() > 0L && session.accountId() != accountId) {
      return deny(
          Reason.DENIED_INVALID_ACCOUNT,
          accountId,
          action,
          0L,
          0,
          "会话绑定账号ID与目标账号不一致");
    }
    return null;
  }

  private static GateDecision evaluateWithDatabase(
      Database db, Session session, long accountId, String action, long nowMs) {
    StateSnapshot snapshot;
    try {
      snapshot = readStateSnapshot(db, accountId);
    } catch (SQLException failure) {
      log.warn(
          "[L053-SecondPasswordGate] 只读查询二级密码状态失败 action={} accountId={}",
          action,
          accountId,
          failure);
      return deny(
          Reason.DENIED_UNAVAILABLE_STORE,
          accountId,
          action,
          0L,
          0,
          "查询 account_secondary_password_state 异常，按 fail-closed 拒绝");
    }
    if (!snapshot.configured()) {
      return new GateDecision(
          true,
          Reason.ALLOWED_NOT_CONFIGURED,
          accountId,
          action,
          0L,
          snapshot.failCount(),
          "账号未启用二级密码（状态=3），正常放行");
    }
    if (snapshot.lockedUntilMs() > nowMs) {
      return deny(
          Reason.DENIED_LOCKED_OUT,
          accountId,
          action,
          snapshot.lockedUntilMs(),
          snapshot.failCount(),
          "二级密码处于30分钟锁定期内，强制拒绝");
    }
    if (session.secondPasswordAuthenticated()) {
      return new GateDecision(
          true,
          Reason.ALLOWED_AUTHENTICATED,
          accountId,
          action,
          0L,
          snapshot.failCount(),
          "二级密码已通过0x9E2C校验且未锁定，放行");
    }
    return deny(
        Reason.DENIED_UNAUTHENTICATED,
        accountId,
        action,
        0L,
        snapshot.failCount(),
        "账号已启用二级密码但当前会话未完成0x9E2C认证");
  }

  private static StateSnapshot readStateSnapshot(Database db, long accountId) throws SQLException {
    try (Connection connection = db.open()) {
      if (!tableExists(connection, TABLE_NAME)) {
        return new StateSnapshot(false, 0, 0L);
      }
      Set<String> cols = tableColumns(connection, TABLE_NAME);
      if (!cols.contains("is_configured")) {
        return new StateSnapshot(false, 0, 0L);
      }
      String failExpr = cols.contains("fail_count") ? "fail_count" : "0";
      String lockExpr = cols.contains("locked_until_ms") ? "locked_until_ms" : "0";
      String sql =
          "SELECT is_configured," + failExpr + "," + lockExpr + " FROM " + TABLE_NAME
              + " WHERE account_id=?";
      return querySnapshotRow(connection, sql, accountId);
    }
  }

  private static StateSnapshot querySnapshotRow(
      Connection connection, String sql, long accountId) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, accountId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return new StateSnapshot(false, 0, 0L);
        }
        boolean configured = rows.getInt(1) != 0;
        int failCount = rows.getInt(2);
        long lockedUntilMs = rows.getLong(3);
        return new StateSnapshot(configured, failCount, lockedUntilMs);
      }
    }
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static Set<String> tableColumns(Connection connection, String tableName)
      throws SQLException {
    Set<String> cols = new HashSet<>();
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rows.next()) {
        cols.add(rows.getString("name"));
      }
    }
    return cols;
  }

  private static Database extractDatabase(SessionValuesDao dao) {
    if (dao == null) {
      return null;
    }
    try {
      Field dbField = SessionValuesDao.class.getDeclaredField("db");
      dbField.setAccessible(true);
      Object value = dbField.get(dao);
      if (value instanceof Database database) {
        return database;
      }
      return null;
    } catch (ReflectiveOperationException failure) {
      log.warn("[L053-SecondPasswordGate] 无法从 SessionValuesDao 提取数据库连接", failure);
      return null;
    }
  }

  private static GateDecision deny(
      Reason reason,
      long accountId,
      String action,
      long lockedUntilMs,
      int failCount,
      String detail) {
    return new GateDecision(false, reason, accountId, action, lockedUntilMs, failCount, detail);
  }

  private static String normalizeAction(String actionName) {
    if (actionName == null || actionName.isBlank()) {
      return "unknown";
    }
    return actionName.trim();
  }

  private static void logIfDenied(GateDecision decision) {
    if (!decision.allowed()) {
      log.warn("[L053-SecondPasswordGate] 拦截请求 {}", decision.auditMessage());
    }
  }
}
