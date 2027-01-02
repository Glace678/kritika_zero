// 【模块职责】提供数字 accountId 封禁归一化、超管数字 ID 保护反查、双键封禁核查及踢人/凭据吊销防线胶囊。
// 【上游入口与下游输出】供 GM 封禁、保护判定、热复核、启动器认证/吊销及切线选角单行接入；只读查询现有表，输出规范键与封禁判定。
// 【线程模型与不变量】无状态纯函数且线程安全，无全局可变状态；复用调用方连接或 Database 只读访问，不修改任何表结构。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更解析、碰撞或保护策略后，必须运行 L053_NumericAccountBanBypassTest 全量验证 6 类场景。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;

/**
 * Stateless, thread-safe guard capsule for numeric {@code accountId} ban normalization,
 * {@code SUPER_ADMIN} numeric ID protection, dual-key ban queries, and live-session enforcement.
 */
public final class L053_NumericAccountBanGuard {
  public static final String REJECTION_AMBIGUOUS_NUMERIC_TARGET =
      "ambiguous_numeric_account_target";

  private static final String SQL_TABLE_EXISTS =
      "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
  private static final String SQL_ACCOUNT_BY_LOGIN =
      "SELECT id, login FROM account WHERE LOWER(login)=? LIMIT 1";
  private static final String SQL_ACCOUNT_BY_ID =
      "SELECT id, login FROM account WHERE id=? LIMIT 1";
  private static final String SQL_SUPER_ADMIN_ROLE =
      "SELECT 1 FROM p9_gm_roles WHERE LOWER(TRIM(account))=? AND role='SUPER_ADMIN' LIMIT 1";

  private L053_NumericAccountBanGuard() {}

  /** Immutable normalization result returned by {@link #resolveCanonicalBanTarget}. */
  public record CanonicalBanTarget(
      boolean allowed,
      String canonicalTargetValue,
      long resolvedAccountId,
      String resolvedLogin,
      String rejectionReason) {}

  private record AccountIdentity(long id, String login) {}

  /**
   * Parses a strictly positive ASCII integer account ID ({@code 1 <= id <= Long.MAX_VALUE}) after
   * stripping surrounding whitespace. Rejects leading {@code +}/{@code -}, decimals, non-ASCII
   * digits, and overflow, returning {@code -1L}.
   */
  public static long parsePositiveAccountId(String raw) {
    if (raw == null) {
      return -1L;
    }
    String trimmed = raw.strip();
    if (trimmed.isEmpty()) {
      return -1L;
    }
    for (int i = 0; i < trimmed.length(); i++) {
      char c = trimmed.charAt(i);
      if (c < '0' || c > '9') {
        return -1L;
      }
    }
    try {
      long parsed = Long.parseLong(trimmed);
      return parsed > 0L ? parsed : -1L;
    } catch (NumberFormatException overflow) {
      return -1L;
    }
  }

  /**
   * Resolves an {@code ACCOUNT} ban target to its canonical lowercase {@code account.login}.
   * Non-{@code ACCOUNT} targets pass through unchanged. Rejects numeric inputs that collide across
   * two distinct accounts (one by {@code LOWER(login)} and another by {@code id}).
   */
  public static CanonicalBanTarget resolveCanonicalBanTarget(
      Connection connection, String targetType, String targetValue) throws SQLException {
    String normalizedType = targetType == null ? "" : targetType.trim().toUpperCase(Locale.ROOT);
    String trimmed = targetValue == null ? "" : targetValue.trim();
    if (!"ACCOUNT".equals(normalizedType)) {
      return new CanonicalBanTarget(true, trimmed, -1L, "", "");
    }
    String lower = trimmed.toLowerCase(Locale.ROOT);
    if (lower.isEmpty() || connection == null || !tableExists(connection, "account")) {
      return new CanonicalBanTarget(true, lower, -1L, "", "");
    }
    AccountIdentity byLogin = findAccountByLowerLogin(connection, lower);
    long numericId = parsePositiveAccountId(trimmed);
    AccountIdentity byId = numericId > 0L ? findAccountById(connection, numericId) : null;
    if (byLogin != null && byId != null && byLogin.id() != byId.id()) {
      return new CanonicalBanTarget(false, "", -1L, "", REJECTION_AMBIGUOUS_NUMERIC_TARGET);
    }
    AccountIdentity resolved = byLogin != null ? byLogin : byId;
    if (resolved != null) {
      String canonicalLogin = canonicalKey(resolved.login());
      return new CanonicalBanTarget(true, canonicalLogin, resolved.id(), canonicalLogin, "");
    }
    return new CanonicalBanTarget(true, lower, -1L, "", "");
  }

  /**
   * Fail-closed protection check covering both literal account names and numeric {@code account.id}
   * values. Returns {@code true} if either the input itself or the account resolved by numeric ID
   * is {@code "admin"} or holds {@code SUPER_ADMIN} in {@code p9_gm_roles}.
   */
  public static boolean isProtectedAccountOrId(Connection connection, String targetValue)
      throws SQLException {
    String normalized = canonicalKey(targetValue);
    if (normalized.isEmpty()) {
      return false;
    }
    if (isDirectProtectedLogin(connection, normalized)) {
      return true;
    }
    long accountId = parsePositiveAccountId(targetValue);
    if (accountId <= 0L || connection == null || !tableExists(connection, "account")) {
      return false;
    }
    AccountIdentity byId = findAccountById(connection, accountId);
    if (byId == null) {
      return false;
    }
    String resolvedLogin = canonicalKey(byId.login());
    return !resolvedLogin.isEmpty() && isDirectProtectedLogin(connection, resolvedLogin);
  }

  /**
   * Dual-key active ban lookup compatible with legacy numeric {@code accountId} ban records.
   */
  public static Map<String, Object> activeBanDualKey(
      Database db, String account, long accountId, long characterId, String ip) {
    if (db == null) {
      return null;
    }
    Map<String, Object> direct = FairPlayBanStore.activeBan(db, account, characterId, ip);
    if (direct != null) {
      return direct;
    }
    if (accountId > 0L) {
      return FairPlayBanStore.activeBan(db, Long.toString(accountId), 0L, "");
    }
    return null;
  }

  /**
   * Dual-key live session ban recheck combining {@link FairPlayBanStore#checkLiveSessionBan} with
   * {@link FairPlayBanStore#banEpoch} and numeric {@code session.accountId()} fallback lookup.
   */
  public static Map<String, Object> checkLiveSessionBanDualKey(Database db, Session session) {
    if (db == null || session == null) {
      return null;
    }
    Map<String, Object> direct = FairPlayBanStore.checkLiveSessionBan(db, session);
    if (direct != null) {
      return direct;
    }
    long accountId = session.accountId();
    if (accountId <= 0L) {
      return null;
    }
    long epoch = FairPlayBanStore.banEpoch(db);
    if (epoch < 0L) {
      return null;
    }
    Map<String, Object> byId = FairPlayBanStore.activeBan(db, Long.toString(accountId), 0L, "");
    if (byId != null) {
      FairPlayBanStore.clearSessionRecheck(session);
    }
    return byId;
  }

  /**
   * Dual-key online session kick: invokes {@link FairPlayBanStore#kickMatching} and, for
   * {@code ACCOUNT} targets, additionally revokes and closes sessions matching
   * {@code resolvedAccountId} or numeric {@code targetValue} without double counting.
   */
  public static int kickMatchingDualKey(
      SessionManager sessions, String targetType, String targetValue, long resolvedAccountId) {
    if (sessions == null || targetType == null || targetValue == null) {
      return 0;
    }
    String type = targetType.trim().toUpperCase(Locale.ROOT);
    if (!"ACCOUNT".equals(type)) {
      return FairPlayBanStore.kickMatching(sessions, targetType, targetValue);
    }
    String trimmed = targetValue.trim();
    if (trimmed.isEmpty()) {
      return 0;
    }
    Set<Session> matchedByName = collectAccountNameMatches(sessions, trimmed);
    int kicked = FairPlayBanStore.kickMatching(sessions, targetType, targetValue);
    long parsedId = parsePositiveAccountId(trimmed);
    if (resolvedAccountId <= 0L && parsedId <= 0L) {
      return kicked;
    }
    for (Session clientSession : sessions.all()) {
      if (clientSession == null || matchedByName.contains(clientSession)) {
        continue;
      }
      if (matchesAccountId(clientSession.accountId(), resolvedAccountId, parsedId)) {
        revokeAndClose(clientSession);
        kicked++;
      }
    }
    return kicked;
  }

  /**
   * Resolves deduplicated canonical keys (lowercase login and numeric {@code accountId} when
   * resolvable) to broadcast to {@code LauncherApi.revokeAccountCredentials}.
   */
  public static Set<String> resolveNotificationKeys(
      Connection connection, String targetType, String targetValue) throws SQLException {
    if (targetType == null || !"ACCOUNT".equalsIgnoreCase(targetType.trim())) {
      return Set.of();
    }
    String canonicalInput = canonicalKey(targetValue);
    if (canonicalInput.isEmpty()) {
      return Set.of();
    }
    Set<String> keys = new LinkedHashSet<>();
    if (connection != null && tableExists(connection, "account")) {
      addIdentityKeys(keys, findAccountByLowerLogin(connection, canonicalInput));
      long numericId = parsePositiveAccountId(targetValue);
      if (numericId > 0L) {
        addIdentityKeys(keys, findAccountById(connection, numericId));
      }
    }
    keys.add(canonicalInput);
    return Collections.unmodifiableSet(keys);
  }

  private static void addIdentityKeys(Set<String> keys, AccountIdentity identity) {
    if (identity == null) {
      return;
    }
    String loginKey = canonicalKey(identity.login());
    if (!loginKey.isEmpty()) {
      keys.add(loginKey);
    }
    if (identity.id() > 0L) {
      keys.add(Long.toString(identity.id()));
    }
  }

  private static Set<Session> collectAccountNameMatches(SessionManager sessions, String target) {
    Set<Session> matched = Collections.newSetFromMap(new IdentityHashMap<>());
    for (Session clientSession : sessions.all()) {
      if (clientSession != null
          && target.equalsIgnoreCase(Objects.toString(clientSession.account(), ""))) {
        matched.add(clientSession);
      }
    }
    return matched;
  }

  private static boolean matchesAccountId(long sessionAccountId, long resolvedId, long parsedId) {
    if (sessionAccountId <= 0L) {
      return false;
    }
    return (resolvedId > 0L && sessionAccountId == resolvedId)
        || (parsedId > 0L && sessionAccountId == parsedId);
  }

  private static void revokeAndClose(Session clientSession) {
    clientSession.revoke();
    if (clientSession.channel() != null) {
      clientSession.channel().close();
    }
  }

  private static boolean isDirectProtectedLogin(Connection connection, String normalizedLogin)
      throws SQLException {
    if ("admin".equals(normalizedLogin)) {
      return true;
    }
    if (connection == null || !tableExists(connection, "p9_gm_roles")) {
      return false;
    }
    try (PreparedStatement stmt = connection.prepareStatement(SQL_SUPER_ADMIN_ROLE)) {
      stmt.setString(1, normalizedLogin);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(SQL_TABLE_EXISTS)) {
      stmt.setString(1, tableName);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static AccountIdentity findAccountByLowerLogin(Connection connection, String lowerLogin)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(SQL_ACCOUNT_BY_LOGIN)) {
      stmt.setString(1, lowerLogin);
      try (ResultSet rs = stmt.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new AccountIdentity(rs.getLong(1), rs.getString(2));
      }
    }
  }

  private static AccountIdentity findAccountById(Connection connection, long accountId)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(SQL_ACCOUNT_BY_ID)) {
      stmt.setLong(1, accountId);
      try (ResultSet rs = stmt.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new AccountIdentity(rs.getLong(1), rs.getString(2));
      }
    }
  }

  private static String canonicalKey(String raw) {
    if (raw == null) {
      return "";
    }
    String trimmed = raw.strip();
    if (trimmed.isEmpty()) {
      return "";
    }
    return trimmed.toLowerCase(Locale.ROOT);
  }
}
