// 【模块职责】封装攻城捐献扣金与配额校验、攻城竞拍领地白名单与增量扣点、以及副会长攻城权限 Fail-Closed 守卫。
// 【上游入口与下游输出】供 GuildExpeditionService 攻城事务内复用已加锁 SQLite Connection 调用；写 l072_siege_donate_quota 与双录账本。
// 【线程模型与不变量】无状态纯事务契约，绝不自行提交或回滚；余额不足、超配额、非法 zoneId 或缺授权一律拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改汇率/配额或校验逻辑后运行 GuildWarBankFuzzTest 与 GuildSiegeStateMachineRegression。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.PvpMatchService;

public final class L072_SiegeDonateBidGuard {
  public static final int MAX_SINGLE_DONATE_POINT = 1_000_000;
  public static final long DEFAULT_GOLD_PER_SIEGE_POINT = 100L;
  public static final long DEFAULT_DAILY_DONATE_CAP = 5_000L;
  public static final long DEFAULT_WEEKLY_DONATE_CAP = 20_000L;

  public static final String PROP_GOLD_PER_POINT = "jfzr.l072.donate.goldPerPoint";
  public static final String PROP_DAILY_DONATE_CAP = "jfzr.l072.donate.dailyCap";
  public static final String PROP_WEEKLY_DONATE_CAP = "jfzr.l072.donate.weeklyCap";
  public static final String PROP_ALLOWED_ZONES = "jfzr.l072.siege.allowedZones";

  private static final String LEDGER_SINK_DONATE = "guild_siege_donate";
  private static final String PERIOD_DAILY = "DAILY";
  private static final String PERIOD_WEEKLY = "WEEKLY";
  private static final Set<Integer> DEFAULT_ALLOWED_ZONES = Set.of(101, 102, 103, 104, 105, 106);
  private static final AtomicLong LEDGER_SEQ = new AtomicLong();

  private static final String QUOTA_TABLE_DDL =
      "CREATE TABLE IF NOT EXISTS l072_siege_donate_quota ("
          + "guild_id INTEGER NOT NULL, "
          + "character_id INTEGER NOT NULL, "
          + "period_kind TEXT NOT NULL, "
          + "period_key TEXT NOT NULL, "
          + "donated_point INTEGER NOT NULL DEFAULT 0 CHECK(donated_point >= 0), "
          + "updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY (guild_id, character_id, period_kind, period_key))";

  private L072_SiegeDonateBidGuard() {}

  public static void verifyAndConsumeDonate(
      Connection conn, int guildId, int characterId, int amount, long nowSec)
      throws SQLException {
    validateDonateInputs(conn, guildId, characterId, amount, nowSec);
    long goldCost = computeGoldCost(amount);
    ensureQuotaTable(conn);

    String dayKey = utcDayKey(nowSec);
    String weekKey = GuildExpeditionService.siegeCycleKey(Math.multiplyExact(nowSec, 1000L));
    checkQuotaAvailable(conn, guildId, characterId, PERIOD_DAILY, dayKey, amount, dailyDonateCap(),
        "DAILY_DONATE_CAP_EXCEEDED");
    checkQuotaAvailable(conn, guildId, characterId, PERIOD_WEEKLY, weekKey, amount,
        weeklyDonateCap(), "WEEKLY_DONATE_CAP_EXCEEDED");

    long goldAfter = deductCharacterGold(conn, characterId, goldCost);
    upsertQuota(conn, guildId, characterId, PERIOD_DAILY, dayKey, amount, nowSec);
    upsertQuota(conn, guildId, characterId, PERIOD_WEEKLY, weekKey, amount, nowSec);
    recordDonateLedger(conn, guildId, characterId, goldCost, goldAfter, nowSec);
  }

  public static void verifyAndEscrowBid(
      Connection conn, String cycleKey, int zoneId, int guildId, long prevBid, int bidPoint)
      throws SQLException {
    if (conn == null || cycleKey == null || cycleKey.isBlank() || guildId <= 0) {
      throw new BusinessRejectionException("INVALID_BID_REQUEST");
    }
    if (!isAllowedSiegeZone(conn, zoneId)) {
      throw new BusinessRejectionException("INVALID_SIEGE_ZONE");
    }
    if (prevBid < 0L || bidPoint <= 0 || bidPoint <= prevBid) {
      throw new BusinessRejectionException("BID_TOO_LOW");
    }
    long delta = (long) bidPoint - prevBid;
    if (delta <= 0L) {
      throw new BusinessRejectionException("BID_TOO_LOW");
    }
    deductGuildSiegePoint(conn, guildId, delta);
  }

  public static boolean hasExplicitManagerSiegeAuthority(Connection conn, int guildId)
      throws SQLException {
    if (conn == null || guildId <= 0) {
      return false;
    }
    if (!PvpMatchService.hasTable(conn, "guild_management_authority")) {
      return false;
    }
    String sql = "SELECT granted_mask FROM guild_management_authority "
        + "WHERE guild_id=? AND authority_key='SIEGE' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && (rs.getInt(1) & GuildExpeditionService.AUTH_MASK_MANAGER) != 0;
      }
    }
  }

  public static long goldPerSiegePoint() {
    return readPositiveLongProperty(PROP_GOLD_PER_POINT, DEFAULT_GOLD_PER_SIEGE_POINT);
  }

  public static long dailyDonateCap() {
    return readPositiveLongProperty(PROP_DAILY_DONATE_CAP, DEFAULT_DAILY_DONATE_CAP);
  }

  public static long weeklyDonateCap() {
    return readPositiveLongProperty(PROP_WEEKLY_DONATE_CAP, DEFAULT_WEEKLY_DONATE_CAP);
  }

  private static void validateDonateInputs(
      Connection conn, int guildId, int characterId, int amount, long nowSec) {
    if (conn == null || guildId <= 0 || characterId <= 0 || nowSec < 0L) {
      throw new BusinessRejectionException("INVALID_DONATE_REQUEST");
    }
    if (amount < 1 || amount > MAX_SINGLE_DONATE_POINT) {
      throw new BusinessRejectionException("INVALID_DONATE_AMOUNT");
    }
  }

  private static long computeGoldCost(int amount) {
    try {
      long cost = Math.multiplyExact((long) amount, goldPerSiegePoint());
      if (cost <= 0L || cost > Integer.MAX_VALUE) {
        throw new BusinessRejectionException("DONATE_GOLD_OVERFLOW");
      }
      return cost;
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("DONATE_GOLD_OVERFLOW");
    }
  }

  private static void ensureQuotaTable(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(QUOTA_TABLE_DDL);
    }
  }

  private static String utcDayKey(long nowSec) {
    return LocalDate.ofInstant(Instant.ofEpochSecond(nowSec), ZoneOffset.UTC).toString();
  }

  private static void checkQuotaAvailable(
      Connection conn, int guildId, int characterId, String periodKind,
      String periodKey, int amount, long cap, String rejectReason) throws SQLException {
    long used = readQuotaUsed(conn, guildId, characterId, periodKind, periodKey);
    if (used < 0L || amount > cap - used) {
      throw new BusinessRejectionException(rejectReason);
    }
  }

  private static long readQuotaUsed(
      Connection conn, int guildId, int characterId, String periodKind, String periodKey)
      throws SQLException {
    String sql = "SELECT donated_point FROM l072_siege_donate_quota "
        + "WHERE guild_id=? AND character_id=? AND period_kind=? AND period_key=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      ps.setString(3, periodKind);
      ps.setString(4, periodKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void upsertQuota(
      Connection conn, int guildId, int characterId, String periodKind,
      String periodKey, int amount, long nowSec) throws SQLException {
    String sql = "INSERT INTO l072_siege_donate_quota("
        + "guild_id,character_id,period_kind,period_key,donated_point,updated_at) "
        + "VALUES(?,?,?,?,?,?) ON CONFLICT(guild_id,character_id,period_kind,period_key) "
        + "DO UPDATE SET donated_point=donated_point+excluded.donated_point, "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      ps.setString(3, periodKind);
      ps.setString(4, periodKey);
      ps.setInt(5, amount);
      ps.setLong(6, nowSec);
      ps.executeUpdate();
    }
  }

  private static long deductCharacterGold(Connection conn, int characterId, long goldCost)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_character")) {
      throw new BusinessRejectionException("INSUFFICIENT_GOLD");
    }
    String updateSql = "UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?";
    try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
      ps.setLong(1, goldCost);
      ps.setInt(2, characterId);
      ps.setLong(3, goldCost);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("INSUFFICIENT_GOLD");
      }
    }
    return readCharacterGold(conn, characterId);
  }

  private static long readCharacterGold(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT gold FROM game_character WHERE id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("INSUFFICIENT_GOLD");
        }
        return rs.getLong(1);
      }
    }
  }

  private static void recordDonateLedger(
      Connection conn, int guildId, int characterId, long goldCost, long goldAfter, long nowSec)
      throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    String requestKey = "l072:siege_donate:" + guildId + ":" + characterId + ":"
        + nowSec + ":" + LEDGER_SEQ.incrementAndGet();
    var ledger = new UnifiedGameLedgerRepository(
        conn, GuildExpeditionService.OP_GUILD_DONATE_SIEGE_POINT, requestKey);
    ledger.consume(characterId, LEDGER_SINK_DONATE, "GOLD", 0L, goldCost, goldAfter);
  }

  private static boolean isAllowedSiegeZone(Connection conn, int zoneId) throws SQLException {
    if (zoneId <= 0) {
      return false;
    }
    if (hasRegisteredZones(conn)) {
      return isRegisteredZone(conn, zoneId);
    }
    return configuredAllowedZones().contains(zoneId);
  }

  private static boolean hasRegisteredZones(Connection conn) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_siege_zone")) {
      return false;
    }
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT 1 FROM guild_siege_zone LIMIT 1")) {
      return rs.next();
    }
  }

  private static boolean isRegisteredZone(Connection conn, int zoneId) throws SQLException {
    String sql = "SELECT 1 FROM guild_siege_zone WHERE zone_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, zoneId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static Set<Integer> configuredAllowedZones() {
    String raw = System.getProperty(PROP_ALLOWED_ZONES);
    if (raw == null || raw.isBlank()) {
      return DEFAULT_ALLOWED_ZONES;
    }
    Set<Integer> parsed = new HashSet<>();
    for (String token : raw.split(",")) {
      parsePositiveZoneToken(token, parsed);
    }
    return parsed.isEmpty() ? DEFAULT_ALLOWED_ZONES : parsed;
  }

  private static void parsePositiveZoneToken(String token, Set<Integer> out) {
    String trimmed = token.trim();
    if (trimmed.isEmpty()) {
      return;
    }
    try {
      int value = Integer.parseInt(trimmed);
      if (value > 0) {
        out.add(value);
      }
    } catch (NumberFormatException ignored) {
      // Skip malformed zone tokens and rely on valid whitelist entries.
    }
  }

  private static void deductGuildSiegePoint(Connection conn, int guildId, long delta)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_siege_stats")) {
      throw new BusinessRejectionException("INSUFFICIENT_SIEGE_POINT");
    }
    String sql = "UPDATE guild_siege_stats SET point=point-? WHERE guild_id=? AND point>=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, delta);
      ps.setInt(2, guildId);
      ps.setLong(3, delta);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("INSUFFICIENT_SIEGE_POINT");
      }
    }
  }

  private static long readPositiveLongProperty(String key, long fallback) {
    String raw = System.getProperty(key);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      long value = Long.parseLong(raw.trim());
      return value > 0L ? value : fallback;
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }
}
