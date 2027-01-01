// 【模块职责】提供远征结算积分守恒计算器与跨公会同周同关防刷校验，杜绝微伤害保底通胀与换会重放刷分。
// 【上游入口与下游输出】供 GuildExpeditionService 伤害上报与结算路径委派调用；读写 guild_expedition_run、contrib 与 claim_lock。
// 【线程模型与不变量】写操作必须在 P12WaveStateDao.runAtomic 事务内执行；不改变既有 guild_expedition_claim_lock 钻石周锁语义。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动积分公式或周锁判定后运行 L005ExpeditionAntiFarmTest 与 GuildExpeditionLifecycleRegression。
package org.jfzr.expansion.l005;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.pvp.GuildExpeditionService.DiamondSplitResult;
import org.jfzr.pvp.GuildExpeditionService.MemberShare;
import org.jfzr.pvp.RaidInstanceService;

public final class L005ExpeditionAntiFarmGuard {
  public static final long DAMAGE_PER_CLEAR_POINT = 100L;
  private static final int MAX_ALIVE_CACHE_ENTRIES = 128;
  private static final ConcurrentHashMap<String, Boolean> ALIVE_GUARD_CACHE =
      new ConcurrentHashMap<>();

  private static final String IDX_SETTLED_WEEK =
      "CREATE INDEX IF NOT EXISTS idx_l005_expedition_run_settled_week "
          + "ON guild_expedition_run(settled, week_key, guild_id)";
  private static final String IDX_STAGE_WEEK =
      "CREATE INDEX IF NOT EXISTS idx_l005_expedition_run_stage_week "
          + "ON guild_expedition_run(settled, week_key, stage_hash, guild_id)";

  private L005ExpeditionAntiFarmGuard() {}

  public record SettlementScoreResult(
      long runId,
      int guildId,
      int stageHash,
      String weekKey,
      long totalAwardedPoints,
      int eligibleContributors,
      int blockedByWeeklyLock) {}

  public record AntiFarmSettlementOutcome(
      DiamondSplitResult split,
      SettlementScoreResult scoreResult) {}

  private record RunState(
      int guildId, int stageHash, String weekKey, String state, long remainingHp, int settled,
      long startedAt) {}

  private record ContribRow(int characterId, String playerName, long damageDealt) {}

  public static void ensureSchema(Connection conn) throws SQLException {
    GuildExpeditionService.ensureSchema(conn);
    if (!L005BoundedExpeditionRankQuery.hasColumn(conn, "guild_expedition_run", "week_key")) {
      try (Statement stmt = conn.createStatement()) {
        stmt.execute("ALTER TABLE guild_expedition_run ADD COLUMN week_key TEXT NOT NULL DEFAULT ''");
      }
    }
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(IDX_SETTLED_WEEK);
      stmt.execute(IDX_STAGE_WEEK);
    }
  }

  public static long computeClearPoints(long totalDamageDealt) {
    if (totalDamageDealt <= 0L) {
      return 0L;
    }
    return totalDamageDealt / DAMAGE_PER_CLEAR_POINT;
  }

  public static void upsertDamageOnly(
      Connection conn, long runId, int characterId, String playerName, long effectiveDamage,
      long nowMs) throws SQLException {
    if (runId <= 0L || characterId <= 0 || effectiveDamage <= 0L) {
      throw new BusinessRejectionException("Invalid expedition damage contribution");
    }
    String safeName = playerName == null ? "" : playerName;
    String sql = "INSERT INTO guild_expedition_contrib("
        + "run_id,character_id,player_name,damage_dealt,clear_points,diamonds_awarded,updated_at) "
        + "VALUES(?,?,?,?,0,0,?) "
        + "ON CONFLICT(run_id,character_id) DO UPDATE SET "
        + "damage_dealt = damage_dealt + excluded.damage_dealt, "
        + "clear_points = 0, "
        + "updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, runId);
      ps.setInt(2, characterId);
      ps.setString(3, safeName);
      ps.setLong(4, effectiveDamage);
      ps.setLong(5, nowMs);
      ps.executeUpdate();
    }
  }

  public static long recordBossDamage(
      P12WaveStateDao dao, long runId, int characterId, String playerName, long damage) {
    if (dao == null || runId <= 0L || characterId <= 0 || damage <= 0L) {
      throw new BusinessRejectionException("Invalid expedition damage report");
    }
    return dao.runAtomic(true, conn -> recordDamageAtomic(conn, runId, characterId, playerName, damage));
  }

  public static boolean hasWeeklyStageLock(
      Connection conn, int characterId, int stageHash, String weekKey, long excludeRunId)
      throws SQLException {
    if (characterId <= 0 || stageHash == 0 || weekKey == null || weekKey.isBlank()) {
      return false;
    }
    if (existsClaimLock(conn, characterId, stageHash, weekKey, excludeRunId)) {
      return true;
    }
    return existsPriorSettledScore(conn, characterId, stageHash, weekKey, excludeRunId);
  }

  public static SettlementScoreResult finalizeSettledClearPoints(
      Connection conn, long runId, int guildId, int stageHash, String weekKey, long nowMs)
      throws SQLException {
    ensureSchema(conn);
    updateRunWeekKey(conn, runId, weekKey);
    List<ContribRow> allContribs = loadRunContributions(conn, runId);
    long totalPoints = 0L;
    int eligibleCount = 0;
    int blockedCount = 0;
    for (ContribRow row : allContribs) {
      boolean activeMember = isGuildMember(conn, guildId, row.characterId());
      boolean locked = hasWeeklyStageLock(conn, row.characterId(), stageHash, weekKey, runId);
      long points = (activeMember && !locked) ? computeClearPoints(row.damageDealt()) : 0L;
      updateContribClearPoints(conn, runId, row.characterId(), points, nowMs);
      if (locked) {
        blockedCount++;
      } else if (activeMember && points > 0L) {
        eligibleCount++;
        totalPoints += points;
      }
    }
    return new SettlementScoreResult(
        runId, guildId, stageHash, weekKey, totalPoints, eligibleCount, blockedCount);
  }

  public static AntiFarmSettlementOutcome settleWithAntiFarm(
      P12WaveStateDao dao, long runId, long diamondPool, Integer actorCharacterId, long nowMs) {
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    String weekKey = RaidInstanceService.weekKey(Instant.ofEpochMilli(ts));
    return settleWithAntiFarm(dao, runId, diamondPool, actorCharacterId, weekKey, ts);
  }

  public static AntiFarmSettlementOutcome settleWithAntiFarm(
      P12WaveStateDao dao, long runId, long diamondPool, Integer actorCharacterId,
      String weekKey, long nowMs) {
    if (dao == null || runId <= 0L || diamondPool < 0L || weekKey == null || weekKey.isBlank()) {
      throw new BusinessRejectionException("Invalid anti-farm settlement request");
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    return dao.runAtomic(true, conn -> settleAtomic(conn, runId, diamondPool, actorCharacterId, weekKey, ts));
  }

  private static long recordDamageAtomic(
      Connection conn, long runId, int characterId, String playerName, long damage)
      throws SQLException {
    ensureSchema(conn);
    RunState run = loadRunState(conn, runId);
    if (run.settled() != 0 || !"ACTIVE".equals(run.state()) || run.remainingHp() <= 0L) {
      throw new BusinessRejectionException("Expedition not active for damage: " + runId);
    }
    long now = System.currentTimeMillis();
    String currentWeek = RaidInstanceService.weekKey(Instant.ofEpochMilli(now));
    if (!currentWeek.equals(resolveEffectiveRunWeek(run))) {
      throw new BusinessRejectionException("Expedition run week expired: " + runId);
    }
    if (!isGuildMember(conn, run.guildId(), characterId)) {
      throw new BusinessRejectionException(
          "Character " + characterId + " is not a member of guild " + run.guildId());
    }
    if (hasWeeklyStageLock(conn, characterId, run.stageHash(), currentWeek, runId)) {
      throw new BusinessRejectionException(
          "Weekly expedition lock active for character " + characterId + " stage " + run.stageHash());
    }
    long effective = Math.min(damage, run.remainingHp());
    long nextHp = run.remainingHp() - effective;
    upsertDamageOnly(conn, runId, characterId, playerName, effective, now);
    updateRunAfterDamage(conn, runId, nextHp, run.startedAt(), now);
    return nextHp;
  }

  private static String resolveEffectiveRunWeek(RunState run) {
    if (run.weekKey() != null && !run.weekKey().isBlank()) {
      return run.weekKey();
    }
    if (run.startedAt() > 0L) {
      return RaidInstanceService.weekKey(Instant.ofEpochMilli(run.startedAt()));
    }
    return "";
  }

  private static AntiFarmSettlementOutcome settleAtomic(
      Connection conn, long runId, long diamondPool, Integer actorCharacterId,
      String weekKey, long nowMs) throws SQLException {
    ensureSchema(conn);
    RunState run = loadRunState(conn, runId);
    if (run.settled() != 0 || !"BOSS_DEFEATED".equals(run.state()) || run.remainingHp() != 0L) {
      throw new BusinessRejectionException("Expedition not eligible for settlement: " + runId);
    }
    if (actorCharacterId != null) {
      requireGuildOfficer(conn, run.guildId(), actorCharacterId);
    }
    SettlementScoreResult scoreResult = finalizeSettledClearPoints(
        conn, runId, run.guildId(), run.stageHash(), weekKey, nowMs);
    List<MemberShare> eligible = loadEligibleDiamondContribs(
        conn, runId, run.guildId(), run.stageHash(), weekKey);
    long totalDamage = eligible.stream().mapToLong(MemberShare::damageDealt).sum();
    if (eligible.isEmpty() || totalDamage <= 0L) {
      if (loadHistoricalDamage(conn, runId) <= 0L) {
        throw new BusinessRejectionException("No damage contributors to split diamonds");
      }
      clearRunClearPoints(conn, runId, nowMs);
      markRunCleared(conn, runId, 0L, weekKey, nowMs);
      SettlementScoreResult zeroScore = new SettlementScoreResult(
          runId, run.guildId(), run.stageHash(), weekKey, 0L, 0, scoreResult.blockedByWeeklyLock());
      return new AntiFarmSettlementOutcome(new DiamondSplitResult(runId, 0L, 0L, List.of()), zeroScore);
    }
    List<MemberShare> shares = allocateDiamondShares(eligible, totalDamage, diamondPool);
    for (MemberShare share : shares) {
      awardMemberDiamonds(conn, runId, run.guildId(), run.stageHash(), weekKey, share, nowMs);
    }
    markRunCleared(conn, runId, diamondPool, weekKey, nowMs);
    return new AntiFarmSettlementOutcome(
        new DiamondSplitResult(runId, diamondPool, totalDamage, shares), scoreResult);
  }

  private static RunState loadRunState(Connection conn, long runId) throws SQLException {
    String sql = "SELECT guild_id, stage_hash, week_key, state, boss_remaining_hp, settled, started_at "
        + "FROM guild_expedition_run WHERE run_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, runId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Expedition not found: " + runId);
        }
        String runWeekKey = rs.getString(3);
        return new RunState(
            rs.getInt(1), rs.getInt(2), runWeekKey == null ? "" : runWeekKey,
            rs.getString(4), rs.getLong(5), rs.getInt(6), rs.getLong(7));
      }
    }
  }

  private static long loadHistoricalDamage(Connection conn, long runId) throws SQLException {
    String sql = "SELECT COALESCE(SUM(damage_dealt), 0) FROM guild_expedition_contrib WHERE run_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, runId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void clearRunClearPoints(Connection conn, long runId, long nowMs)
      throws SQLException {
    String sql = "UPDATE guild_expedition_contrib SET clear_points = 0, updated_at = ? WHERE run_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      ps.setLong(2, runId);
      ps.executeUpdate();
    }
  }

  private static void updateRunAfterDamage(
      Connection conn, long runId, long nextHp, long startedAt, long nowMs) throws SQLException {
    if (nextHp == 0L) {
      long elapsedSec = startedAt > 0L ? (nowMs - startedAt) / 1000L : 1L;
      long clearTimeSec = Math.max(1L, elapsedSec);
      String sql = "UPDATE guild_expedition_run "
          + "SET boss_remaining_hp = 0, state = 'BOSS_DEFEATED', clear_time_sec = ? WHERE run_id = ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, clearTimeSec);
        ps.setLong(2, runId);
        ps.executeUpdate();
      }
      return;
    }
    String sql = "UPDATE guild_expedition_run SET boss_remaining_hp = ?, state = 'ACTIVE' WHERE run_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nextHp);
      ps.setLong(2, runId);
      ps.executeUpdate();
    }
  }

  private static void updateRunWeekKey(Connection conn, long runId, String weekKey) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE guild_expedition_run SET week_key = ? WHERE run_id = ?")) {
      ps.setString(1, weekKey);
      ps.setLong(2, runId);
      ps.executeUpdate();
    }
  }

  private static void markRunCleared(
      Connection conn, long runId, long diamondPool, String weekKey, long nowMs)
      throws SQLException {
    String sql = "UPDATE guild_expedition_run "
        + "SET state = 'CLEARED', diamond_pool = ?, settled = 1, completed_at = ?, week_key = ? "
        + "WHERE run_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, diamondPool);
      ps.setLong(2, nowMs);
      ps.setString(3, weekKey);
      ps.setLong(4, runId);
      ps.executeUpdate();
    }
  }

  private static List<ContribRow> loadRunContributions(Connection conn, long runId)
      throws SQLException {
    List<ContribRow> rows = new ArrayList<>();
    String sql = "SELECT character_id, player_name, damage_dealt "
        + "FROM guild_expedition_contrib WHERE run_id = ? ORDER BY character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, runId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new ContribRow(rs.getInt(1), rs.getString(2), rs.getLong(3)));
        }
      }
    }
    return rows;
  }

  private static void updateContribClearPoints(
      Connection conn, long runId, int characterId, long points, long nowMs) throws SQLException {
    String sql = "UPDATE guild_expedition_contrib "
        + "SET clear_points = ?, updated_at = ? WHERE run_id = ? AND character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, points);
      ps.setLong(2, nowMs);
      ps.setLong(3, runId);
      ps.setInt(4, characterId);
      ps.executeUpdate();
    }
  }

  private static boolean existsClaimLock(
      Connection conn, int characterId, int stageHash, String weekKey, long excludeRunId)
      throws SQLException {
    if (!L005BoundedExpeditionRankQuery.hasTable(conn, "guild_expedition_claim_lock")) {
      return false;
    }
    String sql = "SELECT 1 FROM guild_expedition_claim_lock "
        + "WHERE character_id = ? AND stage_hash = ? AND week_key = ? AND run_id <> ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, stageHash);
      ps.setString(3, weekKey);
      ps.setLong(4, excludeRunId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean existsPriorSettledScore(
      Connection conn, int characterId, int stageHash, String weekKey, long excludeRunId)
      throws SQLException {
    if (!L005BoundedExpeditionRankQuery.hasColumn(conn, "guild_expedition_run", "week_key")) {
      return false;
    }
    String sql = "SELECT 1 FROM guild_expedition_run r "
        + "INNER JOIN guild_expedition_contrib c ON c.run_id = r.run_id "
        + "WHERE r.settled = 1 AND r.week_key = ? AND r.stage_hash = ? "
        + "AND c.character_id = ? AND c.clear_points > 0 AND r.run_id <> ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, weekKey);
      ps.setInt(2, stageHash);
      ps.setInt(3, characterId);
      ps.setLong(4, excludeRunId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static List<MemberShare> loadEligibleDiamondContribs(
      Connection conn, long runId, int guildId, int stageHash, String weekKey)
      throws SQLException {
    String aliveJoin = hasAliveCharacterGuard(conn)
        ? "INNER JOIN game_character ch ON ch.id = c.character_id "
            + "AND (ch.delete_at IS NULL OR trim(ch.delete_at) = '') "
        : "";
    List<MemberShare> list = new ArrayList<>();
    String sql = "SELECT c.character_id, c.player_name, c.damage_dealt "
        + "FROM guild_expedition_contrib c "
        + "INNER JOIN guild_member gm ON gm.character_id = c.character_id AND gm.guild_id = ? "
        + aliveJoin
        + "WHERE c.run_id = ? AND c.damage_dealt > 0 "
        + "AND NOT EXISTS (SELECT 1 FROM guild_expedition_claim_lock l "
        + "WHERE l.character_id = c.character_id AND l.stage_hash = ? AND l.week_key = ?) "
        + "ORDER BY c.character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setLong(2, runId);
      ps.setInt(3, stageHash);
      ps.setString(4, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          list.add(new MemberShare(rs.getInt(1), rs.getString(2), rs.getLong(3), 0L));
        }
      }
    }
    return list;
  }

  private static void awardMemberDiamonds(
      Connection conn, long runId, int guildId, int stageHash, String weekKey,
      MemberShare share, long nowMs) throws SQLException {
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE guild_expedition_contrib SET diamonds_awarded = ?, updated_at = ? "
            + "WHERE run_id = ? AND character_id = ?")) {
      up.setLong(1, share.diamonds());
      up.setLong(2, nowMs);
      up.setLong(3, runId);
      up.setInt(4, share.characterId());
      up.executeUpdate();
    }
    String lockSql = "INSERT OR IGNORE INTO guild_expedition_claim_lock("
        + "character_id,stage_hash,week_key,run_id,guild_id,claimed_at) VALUES(?,?,?,?,?,?)";
    try (PreparedStatement lock = conn.prepareStatement(lockSql)) {
      lock.setInt(1, share.characterId());
      lock.setInt(2, stageHash);
      lock.setString(3, weekKey);
      lock.setLong(4, runId);
      lock.setInt(5, guildId);
      lock.setLong(6, nowMs);
      lock.executeUpdate();
    }
    if (share.diamonds() <= 0L) {
      return;
    }
    String walletSql = "INSERT INTO guild_expedition_wallet(character_id,diamonds,updated_at) "
        + "VALUES(?,?,?) ON CONFLICT(character_id) DO UPDATE SET "
        + "diamonds = CASE WHEN diamonds > 9223372036854775807 - excluded.diamonds "
        + "THEN 9223372036854775807 ELSE diamonds + excluded.diamonds END, "
        + "updated_at = excluded.updated_at";
    try (PreparedStatement wallet = conn.prepareStatement(walletSql)) {
      wallet.setInt(1, share.characterId());
      wallet.setLong(2, share.diamonds());
      wallet.setLong(3, nowMs);
      wallet.executeUpdate();
    }
    creditCharacterDiaIfPresent(conn, share.characterId(), share.diamonds());
  }

  // 与 PvpMatchStore.creditWalletIfPresent(conn, characterId, 0L, diamonds) 对齐的角色主钱包双写（含 int32 溢出钳位）。
  private static void creditCharacterDiaIfPresent(Connection conn, int characterId, long diamonds)
      throws SQLException {
    if (diamonds <= 0L
        || !L005BoundedExpeditionRankQuery.hasTable(conn, "game_character")
        || !L005BoundedExpeditionRankQuery.hasColumn(conn, "game_character", "dia")) {
      return;
    }
    String sql = "UPDATE game_character SET dia = CASE "
        + "WHEN dia >= 2147483647 OR ? > 2147483647 - dia THEN 2147483647 "
        + "ELSE dia + ? END WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, diamonds);
      ps.setLong(2, diamonds);
      ps.setInt(3, characterId);
      ps.executeUpdate();
    }
  }

  // Hamilton 最大余数守恒分红契约（与 GuildExpeditionService.computeHamiltonSplit 一致，不改存量私有方法）：
  // 总和严格等于 diamondPool；余数并列按 damageDealt DESC、characterId ASC 打破平局。
  private static List<MemberShare> allocateDiamondShares(
      List<MemberShare> eligible, long totalDamage, long diamondPool) {
    if (diamondPool <= 0L) {
      return eligible;
    }
    record Remainder(int index, long rem, long dmg, int charId) {}
    long[] floors = new long[eligible.size()];
    long allocated = 0L;
    List<Remainder> rems = new ArrayList<>(eligible.size());
    BigInteger poolBig = BigInteger.valueOf(diamondPool);
    BigInteger totalBig = BigInteger.valueOf(totalDamage);
    for (int i = 0; i < eligible.size(); i++) {
      MemberShare m = eligible.get(i);
      BigInteger[] qr = poolBig.multiply(BigInteger.valueOf(m.damageDealt())).divideAndRemainder(totalBig);
      floors[i] = qr[0].longValueExact();
      allocated += floors[i];
      rems.add(new Remainder(i, qr[1].longValueExact(), m.damageDealt(), m.characterId()));
    }
    rems.sort(Comparator.comparingLong(Remainder::rem).reversed()
        .thenComparing(Comparator.comparingLong(Remainder::dmg).reversed())
        .thenComparingInt(Remainder::charId));
    for (int i = 0; i < diamondPool - allocated; i++) {
      floors[rems.get(i).index()]++;
    }
    List<MemberShare> result = new ArrayList<>(eligible.size());
    for (int i = 0; i < eligible.size(); i++) {
      MemberShare m = eligible.get(i);
      result.add(new MemberShare(m.characterId(), m.playerName(), m.damageDealt(), floors[i]));
    }
    return result;
  }

  private static boolean hasAliveCharacterGuard(Connection conn) throws SQLException {
    String cacheKey = resolveCacheKey(conn);
    if (cacheKey != null) {
      Boolean cached = ALIVE_GUARD_CACHE.get(cacheKey);
      if (cached != null) {
        return cached;
      }
    }
    boolean present = L005BoundedExpeditionRankQuery.hasTable(conn, "game_character")
        && L005BoundedExpeditionRankQuery.hasColumn(conn, "game_character", "delete_at");
    if (cacheKey != null) {
      if (ALIVE_GUARD_CACHE.size() >= MAX_ALIVE_CACHE_ENTRIES) {
        ALIVE_GUARD_CACHE.clear();
      }
      ALIVE_GUARD_CACHE.put(cacheKey, present);
    }
    return present;
  }

  private static String resolveCacheKey(Connection conn) throws SQLException {
    DatabaseMetaData meta = conn.getMetaData();
    String url = meta == null ? null : meta.getURL();
    if (url == null || url.isBlank() || url.contains(":memory:")) {
      return null;
    }
    return url;
  }

  private static boolean isGuildMember(Connection conn, int guildId, int characterId)
      throws SQLException {
    if (!L005BoundedExpeditionRankQuery.hasTable(conn, "guild_member")) {
      return false;
    }
    String sql = hasAliveCharacterGuard(conn)
        ? "SELECT 1 FROM guild_member m LEFT JOIN game_character ch ON ch.id = m.character_id "
            + "WHERE m.character_id = ? AND m.guild_id = ? "
            + "AND (ch.id IS NULL OR ch.delete_at IS NULL OR trim(ch.delete_at) = '') LIMIT 1"
        : "SELECT 1 FROM guild_member WHERE character_id = ? AND guild_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void requireGuildOfficer(Connection conn, int guildId, int actorCharacterId)
      throws SQLException {
    if (!L005BoundedExpeditionRankQuery.hasTable(conn, "guild_member")
        || !L005BoundedExpeditionRankQuery.hasColumn(conn, "guild_member", "grade")) {
      throw new BusinessRejectionException("Guild officer authority metadata unavailable");
    }
    if (L005BoundedExpeditionRankQuery.hasTable(conn, "game_guild")
        && L005BoundedExpeditionRankQuery.hasTable(conn, "game_character")) {
      boolean allowed = L005GuildAuthorityGuard.hasAuthority(
          conn, guildId, actorCharacterId, L005GuildAuthorityGuard.KEY_SIEGE, true);
      if (!allowed) {
        throw new BusinessRejectionException(
            "Character " + actorCharacterId + " lacks officer authority for guild " + guildId);
      }
      return;
    }
    String sql = hasAliveCharacterGuard(conn)
        ? "SELECT m.grade FROM guild_member m LEFT JOIN game_character ch ON ch.id = m.character_id "
            + "WHERE m.character_id = ? AND m.guild_id = ? "
            + "AND (ch.id IS NULL OR ch.delete_at IS NULL OR trim(ch.delete_at) = '') LIMIT 1"
        : "SELECT grade FROM guild_member WHERE character_id = ? AND guild_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, actorCharacterId);
      ps.setInt(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || !GuildExpeditionService.hasAuthority(
            conn, guildId, rs.getString(1), GuildExpeditionService.AUTH_KEY_SIEGE)) {
          throw new BusinessRejectionException(
              "Character " + actorCharacterId + " lacks officer authority for guild " + guildId);
        }
      }
    }
  }
}
