/* 【模块职责】汇总角色体力和账号会话状态，并处理染色点购买。
 * 【上游入口与下游输出】RoleBusinessFrames 与 LoginBusinessFrames 读取展示，DyePointService 传购买请求。
 * 【线程模型与不变量】按业务日维护体力，购买入口 BEGIN IMMEDIATE 内绑定账号键与产品。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用虚拟账号验证跨日、未知商品和余额不足，不接触真实凭据或余额。
 */

package org.jfzr.data.dao;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.EnumSet;
import java.util.Locale;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.jfzr.data.Database;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.WriteTxn;

public final class SessionValuesDao {
  private static final DateTimeFormatter CLOCK_SEC = DateTimeFormatter.ofPattern("H:mm:ss");
  private static final DateTimeFormatter CLOCK_MIN = DateTimeFormatter.ofPattern("H:mm");
  private static final SecureRandom SECOND_PWD_RANDOM = new SecureRandom();
  private static final int SECOND_PWD_SALT_BYTES = 16;
  private static final int SECOND_PWD_ITERATIONS = 65536;
  private static final int SECOND_PWD_KEY_BITS = 256;
  private final Database db;

  public SessionValuesDao(Database inputDb) {
    this.db = inputDb;
  }

  public SessionValuesDao.Fatigue fatigue(long fatigueId, VipEffectsDao.Active active) {
    return this.fatigue(fatigueId, active, DailyGrants.businessDay());
  }

  public Fatigue fatigue(long character, VipEffectsDao.Active active, LocalDate day) {
    try (var connection = db.open()) {
      resetFatigueDay(connection, character, day);
      return readFatigue(connection, character, active);
    } catch (SQLException failure) {
      throw new IllegalStateException("Read character fatigue failed", failure);
    }
  }

  public static boolean consumeFatigue(
      Connection connection, long character, VipEffectsDao.Active active, LocalDate day, int cost)
      throws SQLException {
    if (cost <= 0) {
      return true;
    }
    resetFatigueDay(connection, character, day);
    int baseMax;
    int baseSpent;
    int memberSpent;
    String querySql =
        "SELECT r.base_max,f.base_spent,f.membership_spent FROM character_fatigue f "
            + "CROSS JOIN fatigue_rule r WHERE f.character_id=? AND r.id=1";
    try (var query = connection.prepareStatement(querySql)) {
      query.setLong(1, character);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing fatigue rule");
        }
        baseMax = rows.getInt(1);
        baseSpent = rows.getInt(2);
        memberSpent = rows.getInt(3);
      }
    }
    int memberMax = readVipBonusFatigue(active, connection);
    int baseAvail = Math.max(0, baseMax - baseSpent);
    int memberAvail = memberMax < 0 ? 0 : Math.max(0, memberMax - memberSpent);
    if ((long) baseAvail + memberAvail < cost) {
      return false;
    }
    int baseDelta = Math.min(baseAvail, cost);
    int memberDelta = cost - baseDelta;
    return applyFatigueSpend(
        connection, character, day, baseDelta, memberDelta, baseMax, memberMax);
  }

  private static boolean applyFatigueSpend(
      Connection connection,
      long character,
      LocalDate day,
      int baseDelta,
      int memberDelta,
      int baseMax,
      int memberMax)
      throws SQLException {
    String sql =
        "UPDATE character_fatigue SET base_spent=base_spent+?,membership_spent=membership_spent+? "
            + "WHERE character_id=? AND business_day=? AND base_spent+?<=? "
            + "AND (?=0 OR membership_spent+?<=?)";
    try (var update = connection.prepareStatement(sql)) {
      update.setInt(1, baseDelta);
      update.setInt(2, memberDelta);
      update.setLong(3, character);
      update.setString(4, day.toString());
      update.setInt(5, baseDelta);
      update.setInt(6, baseMax);
      update.setInt(7, memberDelta);
      update.setInt(8, memberDelta);
      update.setInt(9, Math.max(0, memberMax));
      return update.executeUpdate() == 1;
    }
  }

  private static void resetFatigueDay(Connection connection, long character, LocalDate day) throws SQLException {
    // A request started before midnight can arrive after the new day has already spent fatigue.
    String sql = """
        INSERT INTO character_fatigue(character_id,business_day) VALUES(?,?)
        ON CONFLICT(character_id) DO UPDATE SET business_day=excluded.business_day,base_spent=0,membership_spent=0
        WHERE character_fatigue.business_day<excluded.business_day
        """;
    try (var update = connection.prepareStatement(sql)) {
      update.setLong(1, character);
      update.setString(2, day.toString());
      update.executeUpdate();
    }
  }

  private Fatigue readFatigue(Connection connection, long character, VipEffectsDao.Active active)
      throws SQLException {
    String sql = "SELECT r.base_max,f.base_spent,f.membership_spent FROM character_fatigue f "
        + "CROSS JOIN fatigue_rule r WHERE f.character_id=? AND r.id=1";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, character);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing fatigue rule");
        }
        int baseMax = rows.getInt(1);
        int baseSpent = rows.getInt(2);
        int memberSpent = rows.getInt(3);
        int memberMax = readVipBonusFatigue(active, connection);
        if (db.solo().enabled()) {
          baseSpent = 0;
          memberSpent = 0;
        }
        int member = memberMax < 0 ? -1 : Math.max(0, memberMax - memberSpent);
        return new Fatigue(Math.max(0, baseMax - baseSpent), member, baseMax, memberMax,
            Math.addExact(baseSpent, memberSpent));
      }
    }
  }

  private static int readVipBonusFatigue(VipEffectsDao.Active active, Connection connection) throws SQLException {
    if (!active.membership()) {
      return -1;
    }
    String sql = "SELECT f.bonus FROM vip_fatigue_rule f JOIN vip_level_rule r "
        + "ON r.tier=f.vip_step AND r.sub=f.step_level WHERE r.level=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setInt(1, active.level());
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing VIP fatigue rule");
        }
        return rows.getInt(1);
      }
    }
  }

  public int secondPasswordState(long secondPasswordStateId) {
    try (Connection connection = this.db.open()) {
      if (!tableExists(connection, "account_secondary_password_state")) {
        return 3;
      }
      try (PreparedStatement findAccountSecondaryPasswordState =
          connection.prepareStatement(
              "SELECT is_configured FROM account_secondary_password_state WHERE account_id=?")) {
        findAccountSecondaryPasswordState.setLong(1, secondPasswordStateId);
        try (ResultSet rows = findAccountSecondaryPasswordState.executeQuery()) {
          return rows.next() && rows.getInt(1) != 0 ? 0 : 3;
        }
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read account secondary-password state failed", sqlFailure);
    }
  }

  public static void ensureSecurityOption(Connection connection, long ensureSecurityOptionId)
      throws SQLException {
    try (PreparedStatement updateAccountProtocolOption =
        connection.prepareStatement(
            "UPDATE account_protocol_option SET json_value=json_insert(json_value,'$.OP[#]',json_object('Name','SecondPassword_NotUse','Value','true')),updated_at=CURRENT_TIMESTAMP WHERE account_id=? AND NOT EXISTS(SELECT 1 FROM account_secondary_password_state s WHERE s.account_id=? AND s.is_configured=1) AND NOT EXISTS(SELECT 1 FROM json_each(account_protocol_option.json_value,'$.OP') WHERE json_extract(value,'$.Name')='SecondPassword_NotUse')")) {
      updateAccountProtocolOption.setLong(1, ensureSecurityOptionId);
      updateAccountProtocolOption.setLong(2, ensureSecurityOptionId);
      updateAccountProtocolOption.executeUpdate();
    }
  }

  public int dyePoints(long account) {
    try (var connection = db.open()) {
      return dyePoints(connection, account);
    } catch (SQLException failure) {
      throw new IllegalStateException("Read dye points failed", failure);
    }
  }

  private static int dyePoints(Connection connection, long account) throws SQLException {
    try (var query = connection.prepareStatement("SELECT points FROM account_dye_point WHERE account_id=?")) {
      query.setLong(1, account);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  public DyePurchase buyDye(long account, long product) {
    return buyDye(account, -1L, product);
  }

  public DyePurchase buyDye(long account, long characterId, long product) {
    try (var connection = db.open(); var write = WriteTxn.withFiveSecondWait(connection)) {
      int before = dyePoints(connection, account);
      int cash = readDyeAccountCash(connection, account);
      var offer = dyeOffer(connection, product);
      if (offer == null
          || offer.points <= 0
          || offer.policy.effectivePrice() <= 0
          || !InventoryCapacityDao.isDirectPolicyAllowed(
              connection, offer.policy, account, characterId, product, false)
          || cash < offer.policy.effectivePrice()
          || (long) before + offer.points > Integer.MAX_VALUE) {
        return new DyePurchase(false, before, before, 0, cash);
      }
      if (!InventoryCapacityDao.reserveDirectStock(connection, product, offer.policy)) {
        return new DyePurchase(false, before, before, 0, cash);
      }
      int price = offer.policy.effectivePrice();
      int after = Math.addExact(before, offer.points);
      debitDyeCurrency(connection, account, price, after);
      recordDyePurchase(connection, account, product, offer.points, price, before, after);
      write.commit();
      return new DyePurchase(true, before, after, price, cash - price);
    } catch (SQLException failure) {
      throw new IllegalStateException("Purchase dye points failed", failure);
    }
  }

  private static int readDyeAccountCash(Connection connection, long account) throws SQLException {
    try (var query = connection.prepareStatement("SELECT cash_point FROM account WHERE id=?")) {
      query.setLong(1, account);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown purchase account");
        }
        return rows.getInt(1);
      }
    }
  }

  private record DyeOffer(int points, InventoryCapacityDao.DirectPolicy policy) {}

  private static DyeOffer dyeOffer(Connection connection, long product) throws SQLException {
    var cols = InventoryCapacityDao.tableColumns(connection, "direct_purchase_product");
    String sql = "SELECT d.points,p.price,p.discount_price,"
        + InventoryCapacityDao.policySelectColumns(cols)
        + " FROM dye_point_product d JOIN direct_purchase_product p ON p.oid_product=d.oid_product"
        + " WHERE d.oid_product=? AND p.enabled=1 AND p.is_cash_usable=1";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, product);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        var policy = InventoryCapacityDao.readDirectPolicy(
            rows, 4, rows.getInt(2), rows.getInt(3), cols.contains("sold_count"));
        return new DyeOffer(rows.getInt(1), policy);
      }
    }
  }

  private static void debitDyeCurrency(Connection connection, long account, int price, int after)
      throws SQLException {
    String debit = "UPDATE account SET cash_point=cash_point-? WHERE id=? AND cash_point>=?";
    try (var update = connection.prepareStatement(debit)) {
      update.setInt(1, price);
      update.setLong(2, account);
      update.setInt(3, price);
      if (update.executeUpdate() != 1) {
        throw new IllegalStateException("Dye purchase cash changed");
      }
    }
    String credit = "INSERT INTO account_dye_point VALUES(?,?) "
        + "ON CONFLICT(account_id) DO UPDATE SET points=excluded.points";
    try (var update = connection.prepareStatement(credit)) {
      update.setLong(1, account);
      update.setInt(2, after);
      if (update.executeUpdate() != 1) {
        throw new IllegalStateException("Dye points were not saved");
      }
    }
  }

  private static void recordDyePurchase(
      Connection connection, long account, long product, int points, int price, int before, int after)
      throws SQLException {
    String sql = "INSERT INTO dye_point_purchase(account_id,oid_product,cash_cost,points_added,old_points,new_points)"
        + " VALUES(?,?,?,?,?,?)";
    try (var insert = connection.prepareStatement(sql)) {
      insert.setLong(1, account);
      insert.setLong(2, product);
      insert.setInt(3, price);
      insert.setInt(4, points);
      insert.setInt(5, before);
      insert.setInt(6, after);
      if (insert.executeUpdate() != 1) {
        throw new IllegalStateException("Dye purchase receipt was not recorded");
      }
    }
  }

  public record DyePurchase(boolean success, int before, int after, int price, int cash) {}

  public record Fatigue(int base, int membership, int baseMax, int membershipMax, int spent) {}

  static boolean withinLimitWeek(String raw, DayOfWeek currentDay) {
    if (raw == null || raw.isBlank()) {
      return true;
    }
    EnumSet<DayOfWeek> allowed = EnumSet.noneOf(DayOfWeek.class);
    for (String token : raw.trim().split("[,;|/\\s]+")) {
      if (token.isEmpty() || !addDayToken(allowed, token)) {
        return false;
      }
    }
    return !allowed.isEmpty() && allowed.contains(currentDay);
  }

  private static boolean addDayToken(EnumSet<DayOfWeek> target, String token) {
    int dash = token.indexOf('-');
    if (dash < 0) {
      DayOfWeek day = parseDayOfWeek(token);
      if (day == null) {
        return false;
      }
      target.add(day);
      return true;
    }
    DayOfWeek start = parseDayOfWeek(token.substring(0, dash));
    DayOfWeek end = parseDayOfWeek(token.substring(dash + 1));
    if (start == null || end == null) {
      return false;
    }
    DayOfWeek cursor = start;
    target.add(cursor);
    while (cursor != end) {
      cursor = cursor.plus(1);
      target.add(cursor);
    }
    return true;
  }

  private static DayOfWeek parseDayOfWeek(String raw) {
    return switch (raw.trim().toUpperCase(Locale.ROOT)) {
      case "1", "MON", "MONDAY" -> DayOfWeek.MONDAY;
      case "2", "TUE", "TUES", "TUESDAY" -> DayOfWeek.TUESDAY;
      case "3", "WED", "WEDNESDAY" -> DayOfWeek.WEDNESDAY;
      case "4", "THU", "THUR", "THURS", "THURSDAY" -> DayOfWeek.THURSDAY;
      case "5", "FRI", "FRIDAY" -> DayOfWeek.FRIDAY;
      case "6", "SAT", "SATURDAY" -> DayOfWeek.SATURDAY;
      case "0", "7", "SUN", "SUNDAY" -> DayOfWeek.SUNDAY;
      default -> null;
    };
  }

  static boolean withinLimitTime(String raw, LocalTime currentTime) {
    if (raw == null || raw.isBlank()) {
      return true;
    }
    boolean matched = false;
    for (String window : raw.trim().split("[,;]+")) {
      String trimmed = window.trim();
      if (trimmed.isEmpty()) {
        return false;
      }
      Boolean hit = matchesTimeWindow(trimmed, currentTime);
      if (hit == null) {
        return false;
      }
      if (hit) {
        matched = true;
      }
    }
    return matched;
  }

  private static Boolean matchesTimeWindow(String window, LocalTime currentTime) {
    int sep = window.indexOf('-');
    if (sep < 0) {
      sep = window.indexOf('~');
    }
    if (sep <= 0 || sep >= window.length() - 1) {
      return null;
    }
    LocalTime start = parseClockTime(window.substring(0, sep));
    LocalTime end = parseClockTime(window.substring(sep + 1));
    if (start == null || end == null) {
      return null;
    }
    if (!start.isAfter(end)) {
      return !currentTime.isBefore(start) && !currentTime.isAfter(end);
    }
    return !currentTime.isBefore(start) || !currentTime.isAfter(end);
  }

  private static LocalTime parseClockTime(String raw) {
    String value = raw.trim();
    if ("24:00".equals(value) || "24:00:00".equals(value)) {
      return LocalTime.MAX;
    }
    try {
      return value.chars().filter(ch -> ch == ':').count() == 2
          ? LocalTime.parse(value, CLOCK_SEC)
          : LocalTime.parse(value, CLOCK_MIN);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }

  public record SecondPasswordAuthResult(
      boolean success, int retryCount, boolean configured, boolean locked) {}

  public record SecondPasswordResetResult(
      boolean success, int oldState, long resetEffectiveAtMs) {}

  private record SecondPasswordRow(
      String saltB64,
      String hashB64,
      int retryCount,
      long lockedUntilMs,
      long resetRequestedAtMs,
      long resetEffectiveAtMs) {}

  public boolean createSecondPassword(long accountId, String rawPassword) {
    if (accountId <= 0 || rawPassword == null || rawPassword.isBlank()) {
      return false;
    }
    try (Connection connection = db.open()) {
      ensureSecondPasswordSchema(connection);
      try (WriteTxn write = WriteTxn.withFiveSecondWait(connection)) {
        if (loadSecondPasswordRow(connection, accountId) != null) {
          return false;
        }
        String[] saltAndHash = deriveSaltedHash(rawPassword);
        insertSecondPasswordCredential(connection, accountId, saltAndHash[0], saltAndHash[1]);
        upsertSecondPasswordConfigured(connection, accountId, 1);
        removeSecondPasswordNotUseOption(connection, accountId);
        syncAccountResetTimestamp(connection, accountId, null);
        write.commit();
        return true;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Create account secondary password failed", failure);
    }
  }

  public SecondPasswordAuthResult authenticateSecondPassword(
      long accountId, String rawPassword, long nowMs, int maxRetries, long lockDurationMs) {
    if (accountId <= 0) {
      return new SecondPasswordAuthResult(false, 0, false, false);
    }
    try (Connection connection = db.open()) {
      ensureSecondPasswordSchema(connection);
      try (WriteTxn write = WriteTxn.withFiveSecondWait(connection)) {
        SecondPasswordRow row = loadSecondPasswordRow(connection, accountId);
        if (row == null) {
          return new SecondPasswordAuthResult(false, 0, false, false);
        }
        if (nowMs < row.lockedUntilMs()) {
          return new SecondPasswordAuthResult(false, row.retryCount(), true, true);
        }
        if (verifySaltedHash(rawPassword, row.saltB64(), row.hashB64())) {
          updateSecondPasswordRetry(connection, accountId, 0, 0L);
          write.commit();
          return new SecondPasswordAuthResult(true, 0, true, false);
        }
        return recordSecondPasswordFailure(
            connection, write, accountId, row.retryCount(), nowMs, maxRetries, lockDurationMs);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Authenticate account secondary password failed", failure);
    }
  }

  public SecondPasswordAuthResult changeSecondPassword(
      long accountId,
      String rawOld,
      String rawNew,
      long nowMs,
      int maxRetries,
      long lockDurationMs) {
    if (accountId <= 0) {
      return new SecondPasswordAuthResult(false, 0, false, false);
    }
    try (Connection connection = db.open()) {
      ensureSecondPasswordSchema(connection);
      try (WriteTxn write = WriteTxn.withFiveSecondWait(connection)) {
        SecondPasswordRow row = loadSecondPasswordRow(connection, accountId);
        if (row == null) {
          return new SecondPasswordAuthResult(false, 0, false, false);
        }
        if (nowMs < row.lockedUntilMs()) {
          return new SecondPasswordAuthResult(false, row.retryCount(), true, true);
        }
        if (rawNew == null || rawNew.isBlank()) {
          return new SecondPasswordAuthResult(false, row.retryCount(), true, false);
        }
        if (!verifySaltedHash(rawOld, row.saltB64(), row.hashB64())) {
          return recordSecondPasswordFailure(
              connection, write, accountId, row.retryCount(), nowMs, maxRetries, lockDurationMs);
        }
        String[] saltAndHash = deriveSaltedHash(rawNew);
        updateSecondPasswordCredential(connection, accountId, saltAndHash[0], saltAndHash[1]);
        write.commit();
        return new SecondPasswordAuthResult(true, 0, true, false);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Change account secondary password failed", failure);
    }
  }

  public SecondPasswordAuthResult deleteSecondPassword(
      long accountId, String rawPassword, long nowMs, int maxRetries, long lockDurationMs) {
    if (accountId <= 0) {
      return new SecondPasswordAuthResult(false, 0, false, false);
    }
    try (Connection connection = db.open()) {
      ensureSecondPasswordSchema(connection);
      try (WriteTxn write = WriteTxn.withFiveSecondWait(connection)) {
        SecondPasswordRow row = loadSecondPasswordRow(connection, accountId);
        if (row == null) {
          return new SecondPasswordAuthResult(false, 0, false, false);
        }
        if (nowMs < row.lockedUntilMs()) {
          return new SecondPasswordAuthResult(false, row.retryCount(), true, true);
        }
        if (!verifySaltedHash(rawPassword, row.saltB64(), row.hashB64())) {
          return recordSecondPasswordFailure(
              connection, write, accountId, row.retryCount(), nowMs, maxRetries, lockDurationMs);
        }
        clearSecondPasswordTx(connection, accountId);
        write.commit();
        return new SecondPasswordAuthResult(true, 0, false, false);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Delete account secondary password failed", failure);
    }
  }

  public SecondPasswordResetResult requestResetSecondPassword(
      long accountId, long nowMs, long cooldownMs) {
    if (accountId <= 0) {
      return new SecondPasswordResetResult(false, 3, 0L);
    }
    try (Connection connection = db.open()) {
      ensureSecondPasswordSchema(connection);
      try (WriteTxn write = WriteTxn.withFiveSecondWait(connection)) {
        SecondPasswordRow row = loadSecondPasswordRow(connection, accountId);
        if (row == null) {
          return new SecondPasswordResetResult(false, 3, 0L);
        }
        long effectiveAtMs = nowMs + Math.max(0L, cooldownMs);
        updateSecondPasswordResetWindow(connection, accountId, nowMs, effectiveAtMs);
        syncAccountResetTimestamp(connection, accountId, formatResetTimestamp(effectiveAtMs));
        write.commit();
        return new SecondPasswordResetResult(true, 0, effectiveAtMs);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Request secondary password reset failed", failure);
    }
  }

  public SecondPasswordResetResult completeResetSecondPassword(long accountId, long nowMs) {
    if (accountId <= 0) {
      return new SecondPasswordResetResult(false, 3, 0L);
    }
    try (Connection connection = db.open()) {
      ensureSecondPasswordSchema(connection);
      try (WriteTxn write = WriteTxn.withFiveSecondWait(connection)) {
        SecondPasswordRow row = loadSecondPasswordRow(connection, accountId);
        if (row == null) {
          return new SecondPasswordResetResult(false, 3, 0L);
        }
        if (row.resetRequestedAtMs() <= 0L
            || row.resetEffectiveAtMs() <= 0L
            || nowMs < row.resetEffectiveAtMs()) {
          return new SecondPasswordResetResult(false, 1, row.resetEffectiveAtMs());
        }
        clearSecondPasswordTx(connection, accountId);
        write.commit();
        return new SecondPasswordResetResult(true, 0, row.resetEffectiveAtMs());
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Complete secondary password reset failed", failure);
    }
  }

  private static void ensureSecondPasswordSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS account_secondary_password_credential("
              + "account_id INTEGER PRIMARY KEY,"
              + "salt_b64 TEXT NOT NULL,"
              + "hash_b64 TEXT NOT NULL,"
              + "retry_count INTEGER NOT NULL DEFAULT 0,"
              + "locked_until_ms INTEGER NOT NULL DEFAULT 0,"
              + "reset_requested_at_ms INTEGER NOT NULL DEFAULT 0,"
              + "reset_effective_at_ms INTEGER NOT NULL DEFAULT 0,"
              + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS account_secondary_password_state("
              + "account_id INTEGER PRIMARY KEY,"
              + "is_configured INTEGER NOT NULL DEFAULT 0 CHECK(is_configured IN(0,1)))");
    }
  }

  private static SecondPasswordRow loadSecondPasswordRow(Connection connection, long accountId)
      throws SQLException {
    String sql =
        "SELECT salt_b64,hash_b64,retry_count,locked_until_ms,"
            + "reset_requested_at_ms,reset_effective_at_ms "
            + "FROM account_secondary_password_credential WHERE account_id=?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setLong(1, accountId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new SecondPasswordRow(
            rows.getString(1),
            rows.getString(2),
            rows.getInt(3),
            rows.getLong(4),
            rows.getLong(5),
            rows.getLong(6));
      }
    }
  }

  private static void insertSecondPasswordCredential(
      Connection connection, long accountId, String saltB64, String hashB64) throws SQLException {
    String sql =
        "INSERT INTO account_secondary_password_credential("
            + "account_id,salt_b64,hash_b64,retry_count,locked_until_ms,"
            + "reset_requested_at_ms,reset_effective_at_ms,updated_at) "
            + "VALUES(?,?,?,0,0,0,0,CURRENT_TIMESTAMP)";
    try (PreparedStatement insert = connection.prepareStatement(sql)) {
      insert.setLong(1, accountId);
      insert.setString(2, saltB64);
      insert.setString(3, hashB64);
      insert.executeUpdate();
    }
  }

  private static void updateSecondPasswordCredential(
      Connection connection, long accountId, String saltB64, String hashB64) throws SQLException {
    String sql =
        "UPDATE account_secondary_password_credential "
            + "SET salt_b64=?,hash_b64=?,retry_count=0,locked_until_ms=0,"
            + "updated_at=CURRENT_TIMESTAMP WHERE account_id=?";
    try (PreparedStatement update = connection.prepareStatement(sql)) {
      update.setString(1, saltB64);
      update.setString(2, hashB64);
      update.setLong(3, accountId);
      update.executeUpdate();
    }
  }

  private static void updateSecondPasswordRetry(
      Connection connection, long accountId, int retryCount, long lockedUntilMs)
      throws SQLException {
    String sql =
        "UPDATE account_secondary_password_credential "
            + "SET retry_count=?,locked_until_ms=?,updated_at=CURRENT_TIMESTAMP WHERE account_id=?";
    try (PreparedStatement update = connection.prepareStatement(sql)) {
      update.setInt(1, retryCount);
      update.setLong(2, lockedUntilMs);
      update.setLong(3, accountId);
      update.executeUpdate();
    }
  }

  private static void updateSecondPasswordResetWindow(
      Connection connection, long accountId, long requestedAtMs, long effectiveAtMs)
      throws SQLException {
    String sql =
        "UPDATE account_secondary_password_credential "
            + "SET reset_requested_at_ms=?,reset_effective_at_ms=?,"
            + "updated_at=CURRENT_TIMESTAMP WHERE account_id=?";
    try (PreparedStatement update = connection.prepareStatement(sql)) {
      update.setLong(1, requestedAtMs);
      update.setLong(2, effectiveAtMs);
      update.setLong(3, accountId);
      update.executeUpdate();
    }
  }

  private static SecondPasswordAuthResult recordSecondPasswordFailure(
      Connection connection,
      WriteTxn write,
      long accountId,
      int currentRetryCount,
      long nowMs,
      int maxRetries,
      long lockDurationMs)
      throws SQLException {
    int threshold = Math.max(1, maxRetries);
    int nextRetry = currentRetryCount + 1;
    long nextLockUntil = nextRetry >= threshold ? nowMs + Math.max(0L, lockDurationMs) : 0L;
    updateSecondPasswordRetry(connection, accountId, nextRetry, nextLockUntil);
    write.commit();
    return new SecondPasswordAuthResult(false, nextRetry, true, nextLockUntil > nowMs);
  }

  private static void clearSecondPasswordTx(Connection connection, long accountId)
      throws SQLException {
    try (PreparedStatement delete =
        connection.prepareStatement(
            "DELETE FROM account_secondary_password_credential WHERE account_id=?")) {
      delete.setLong(1, accountId);
      delete.executeUpdate();
    }
    upsertSecondPasswordConfigured(connection, accountId, 0);
    if (tableExists(connection, "account_protocol_option")) {
      removeSecondPasswordNotUseOption(connection, accountId);
      ensureSecurityOption(connection, accountId);
    }
    syncAccountResetTimestamp(connection, accountId, null);
  }

  private static void upsertSecondPasswordConfigured(
      Connection connection, long accountId, int configured) throws SQLException {
    String sql =
        "INSERT INTO account_secondary_password_state(account_id,is_configured) VALUES(?,?) "
            + "ON CONFLICT(account_id) DO UPDATE SET is_configured=excluded.is_configured";
    try (PreparedStatement upsert = connection.prepareStatement(sql)) {
      upsert.setLong(1, accountId);
      upsert.setInt(2, configured);
      upsert.executeUpdate();
    }
  }

  private static void removeSecondPasswordNotUseOption(Connection connection, long accountId)
      throws SQLException {
    if (!tableExists(connection, "account_protocol_option")) {
      return;
    }
    String sql =
        "UPDATE account_protocol_option SET json_value=json_set(json_value,'$.OP',"
            + "COALESCE((SELECT json_group_array(json(value)) "
            + "FROM json_each(account_protocol_option.json_value,'$.OP') "
            + "WHERE json_extract(value,'$.Name')!='SecondPassword_NotUse'),json('[]'))),"
            + "updated_at=CURRENT_TIMESTAMP WHERE account_id=? "
            + "AND json_type(json_value,'$.OP')='array' "
            + "AND EXISTS(SELECT 1 FROM json_each(account_protocol_option.json_value,'$.OP') "
            + "WHERE json_extract(value,'$.Name')='SecondPassword_NotUse')";
    try (PreparedStatement update = connection.prepareStatement(sql)) {
      update.setLong(1, accountId);
      update.executeUpdate();
    }
  }

  private static void syncAccountResetTimestamp(
      Connection connection, long accountId, String timestamp) throws SQLException {
    if (tableHasColumn(connection, "account_login_profile", "second_password_reset")) {
      try (PreparedStatement update =
          connection.prepareStatement(
              "UPDATE account_login_profile SET second_password_reset=? WHERE account_id=?")) {
        update.setString(1, timestamp);
        update.setLong(2, accountId);
        update.executeUpdate();
      }
    }
    if (tableHasColumn(connection, "account", "second_password_reset")) {
      try (PreparedStatement update =
          connection.prepareStatement("UPDATE account SET second_password_reset=? WHERE id=?")) {
        update.setString(1, timestamp);
        update.setLong(2, accountId);
        update.executeUpdate();
      }
    }
  }

  private static String formatResetTimestamp(long epochMs) {
    return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneId.systemDefault())
        .format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement query =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      query.setString(1, tableName);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean tableHasColumn(Connection connection, String tableName, String columnName)
      throws SQLException {
    if (!tableExists(connection, tableName)) {
      return false;
    }
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static String[] deriveSaltedHash(String rawPassword) {
    byte[] salt = new byte[SECOND_PWD_SALT_BYTES];
    SECOND_PWD_RANDOM.nextBytes(salt);
    byte[] derived = pbkdf2(rawPassword, salt);
    Base64.Encoder encoder = Base64.getEncoder();
    return new String[] {encoder.encodeToString(salt), encoder.encodeToString(derived)};
  }

  private static boolean verifySaltedHash(String rawPassword, String saltB64, String hashB64) {
    if (rawPassword == null || saltB64 == null || hashB64 == null) {
      return false;
    }
    byte[] salt;
    byte[] expected;
    try {
      Base64.Decoder decoder = Base64.getDecoder();
      salt = decoder.decode(saltB64);
      expected = decoder.decode(hashB64);
    } catch (IllegalArgumentException invalidBase64) {
      return false;
    }
    if (salt.length == 0 || expected.length == 0) {
      return false;
    }
    byte[] actual = pbkdf2(rawPassword, salt);
    return MessageDigest.isEqual(expected, actual);
  }

  private static byte[] pbkdf2(String rawPassword, byte[] salt) {
    PBEKeySpec spec =
        new PBEKeySpec(
            rawPassword.toCharArray(), salt, SECOND_PWD_ITERATIONS, SECOND_PWD_KEY_BITS);
    try {
      SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
      return factory.generateSecret(spec).getEncoded();
    } catch (GeneralSecurityException failure) {
      throw new IllegalStateException("PBKDF2WithHmacSHA256 unavailable", failure);
    } finally {
      spec.clearPassword();
    }
  }
}
