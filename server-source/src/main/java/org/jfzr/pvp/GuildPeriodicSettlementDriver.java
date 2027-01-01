// 【模块职责】驱动公会竞赛轮次、远征周周期与攻城竞标周期的运行期到期结算与防重入推进。
// 【上游入口与下游输出】GuildHandler 与 GuildExpeditionService 懒触发或定时调用，落库至竞赛/远征/攻城表。
// 【线程模型与不变量】先只读检查表与到期记录，无到期数据零写入不建表；所有结算经幂等键防重入。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更周期判定或结算口径后运行 GuildC07SettlementAndWireRegression。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.pvp.GuildCompetitionStore.CompEntry;
import org.jfzr.pvp.GuildCompetitionStore.CompRound;

public final class GuildPeriodicSettlementDriver {
  private static final long SWEEP_COOLDOWN_MS = 60_000L;
  private static final ConcurrentHashMap<Database, Long> LAST_SWEEP_MS = new ConcurrentHashMap<>();

  public record PeriodicSettlementSummary(
      int competitionsSettled, int expeditionsSettled, int expeditionsExpired,
      int siegeZonesSettled) {
    public int totalSettled() {
      return competitionsSettled + expeditionsSettled + expeditionsExpired + siegeZonesSettled;
    }
  }

  private record DueCompetitionKey(String seasonKey, long guildId) {}

  private record DueExpeditionRow(
      long runId, int guildId, int stageHash, long diamondPool,
      long clearTimeSec, String state, long bossRemainingHp) {}

  private record DueSiegeBidRow(String cycleKey, int zoneId, int winnerGuildId) {}

  private GuildPeriodicSettlementDriver() {}

  public static void maybeSweep(P12WaveStateDao dao, long nowMs) {
    if (dao == null || dao.database() == null || nowMs <= 0L) {
      return;
    }
    Database db = dao.database();
    Long prev = LAST_SWEEP_MS.get(db);
    if (prev != null && nowMs >= prev && (nowMs - prev) < SWEEP_COOLDOWN_MS) {
      return;
    }
    if (prev == null ? LAST_SWEEP_MS.putIfAbsent(db, nowMs) != null
        : !LAST_SWEEP_MS.replace(db, prev, nowMs)) {
      return;
    }
    if (!hasAnyDueWorkReadOnly(db, nowMs)) {
      return;
    }
    sweepDueSettlements(dao, nowMs);
  }

  public static PeriodicSettlementSummary sweepDueSettlements(P12WaveStateDao dao, long nowMs) {
    if (dao == null || dao.database() == null) {
      return new PeriodicSettlementSummary(0, 0, 0, 0);
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    if (!hasAnyDueWorkReadOnly(dao.database(), ts)) {
      return new PeriodicSettlementSummary(0, 0, 0, 0);
    }
    String currentWeek = RaidInstanceService.weekKey(Instant.ofEpochMilli(ts));
    return dao.runAtomic(true, conn -> {
      int comp = settleDueCompetitionsAtomic(conn, currentWeek, ts);
      int[] expCounts = settleDueExpeditionsAtomic(conn, currentWeek, ts);
      int siege = settleDueSiegeBidsAtomic(conn, currentWeek, ts);
      return new PeriodicSettlementSummary(comp, expCounts[0], expCounts[1], siege);
    });
  }

  private static boolean hasAnyDueWorkReadOnly(Database db, long nowMs) {
    String currentWeek = RaidInstanceService.weekKey(Instant.ofEpochMilli(nowMs));
    try (Connection conn = db.open()) {
      return hasDueCompetition(conn, currentWeek, nowMs)
          || hasDueExpedition(conn, currentWeek, nowMs)
          || hasDueSiegeBid(conn, currentWeek, nowMs);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect due guild periodic settlements", failure);
    }
  }

  private static boolean hasDueCompetition(Connection conn, String currentWeek, long nowMs)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_comp_entry")) {
      return false;
    }
    String sql = "SELECT updated_at FROM guild_comp_entry WHERE applied=1 AND state IN (1,2) "
        + "AND updated_at < ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          if (isPriorWeek(rs.getLong(1), currentWeek)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static boolean hasDueExpedition(Connection conn, String currentWeek, long nowMs)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_expedition_run")) {
      return false;
    }
    String sql = "SELECT 1 FROM guild_expedition_run "
        + "WHERE settled=0 AND week_key<>'' AND week_key<>? AND started_at < ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, currentWeek);
      ps.setLong(2, nowMs);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasDueSiegeBid(Connection conn, String currentWeek, long nowMs)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_siege_bid")) {
      return false;
    }
    String sql = "SELECT 1 FROM guild_siege_bid "
        + "WHERE cycle_key<>'' AND cycle_key<>? AND updated_at < ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, currentWeek);
      ps.setLong(2, nowMs);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int settleDueCompetitionsAtomic(Connection conn, String currentWeek, long nowMs)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_comp_entry")) {
      return 0;
    }
    GuildExpeditionService.ensureSchema(conn);
    GuildCompetitionStore.ensureSchema(conn);
    List<DueCompetitionKey> due = loadDueCompetitions(conn, currentWeek, nowMs);
    Set<String> handled = new HashSet<>();
    int settledCount = 0;
    for (DueCompetitionKey key : due) {
      String token = key.seasonKey() + ":" + key.guildId();
      if (!handled.add(token)) {
        continue;
      }
      CompEntry entry = GuildCompetitionStore.loadEntry(conn, key.seasonKey(), key.guildId());
      if (entry == null || !entry.applied() || entry.state() == GuildCompetitionStore.STATE_SETTLED) {
        continue;
      }
      if (entry.isNoOpponent() || entry.opponentGuildId() <= 0L) {
        if (GuildCompetitionStore.markEntrySettledAtomic(conn, entry.seasonKey(), entry.guildId(), nowMs)) {
          settledCount++;
        }
        continue;
      }
      handled.add(entry.seasonKey() + ":" + entry.opponentGuildId());
      settledCount += settlePairedCompetitionAtomic(conn, entry, currentWeek, nowMs);
    }
    return settledCount;
  }

  private static List<DueCompetitionKey> loadDueCompetitions(
      Connection conn, String currentWeek, long nowMs) throws SQLException {
    String sql = "SELECT season_key, guild_id, updated_at FROM guild_comp_entry "
        + "WHERE applied=1 AND state IN (1,2) AND updated_at < ? ORDER BY guild_id ASC";
    List<DueCompetitionKey> list = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          if (isPriorWeek(rs.getLong(3), currentWeek)) {
            list.add(new DueCompetitionKey(rs.getString(1), rs.getLong(2)));
          }
        }
      }
    }
    return list;
  }

  private static int settlePairedCompetitionAtomic(
      Connection conn, CompEntry entryA, String currentWeek, long nowMs) throws SQLException {
    long guildA = entryA.guildId();
    long guildB = entryA.opponentGuildId();
    CompEntry entryB = GuildCompetitionStore.loadEntry(conn, entryA.seasonKey(), guildB);
    List<CompRound> roundsA = GuildCompetitionStore.loadRounds(conn, entryA.seasonKey(), guildA);
    List<CompRound> roundsB = GuildCompetitionStore.loadRounds(conn, entryA.seasonKey(), guildB);
    int scoreA = sumScores(roundsA);
    int scoreB = sumScores(roundsB);
    long bestTimeA = bestClearTime(roundsA);
    long bestTimeB = bestClearTime(roundsB);
    boolean aWins = isWinner(scoreA, bestTimeA, guildA, scoreB, bestTimeB, guildB);
    String winnerName = aWins ? entryA.guildName() : (entryB == null ? "" : entryB.guildName());
    int roundNo = Math.max(1, Math.max(
        GuildCompetitionWire.resolveActiveRoundNo(roundsA),
        GuildCompetitionWire.resolveActiveRoundNo(roundsB)));
    String stageId = resolveRoundStageId(roundsA, roundsB);
    String scopedId = "COMP_CYCLE:" + entryA.seasonKey() + ":" + currentWeek
        + ":" + Math.min(guildA, guildB) + ":" + Math.max(guildA, guildB);
    if (GuildExpeditionService.tryClaimSettlementId(
        conn, scopedId, "GUILD_COMP_CYCLE", (int) guildA, 0, nowMs)) {
      GuildCompetitionStore.recordRoundResultAtomic(
          conn, entryA.seasonKey(), guildA, guildB, roundNo, stageId, bestTimeA,
          scoreA, scoreB, aWins ? 1 : 2, winnerName, 0, 0, nowMs);
      if (entryB != null) {
        GuildCompetitionStore.recordRoundResultAtomic(
            conn, entryA.seasonKey(), guildB, guildA, roundNo, stageId, bestTimeB,
            scoreB, scoreA, aWins ? 2 : 1, winnerName, 0, 0, nowMs);
      }
    }
    int count = 0;
    if (GuildCompetitionStore.markEntrySettledAtomic(conn, entryA.seasonKey(), guildA, nowMs)) {
      count++;
    }
    if (entryB != null
        && GuildCompetitionStore.markEntrySettledAtomic(conn, entryA.seasonKey(), guildB, nowMs)) {
      count++;
    }
    return count;
  }

  private static int[] settleDueExpeditionsAtomic(Connection conn, String currentWeek, long nowMs)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_expedition_run")) {
      return new int[] {0, 0};
    }
    GuildExpeditionService.ensureSchema(conn);
    List<DueExpeditionRow> due = loadDueExpeditions(conn, currentWeek, nowMs);
    int settled = 0;
    int expired = 0;
    for (DueExpeditionRow row : due) {
      if ("BOSS_DEFEATED".equals(row.state()) && row.bossRemainingHp() == 0L) {
        if (GuildExpeditionService.settleExpeditionRunForSweep(
            conn, row.runId(), row.guildId(), row.stageHash(),
            row.diamondPool(), row.clearTimeSec(), nowMs)) {
          settled++;
        }
      } else if (expireExpeditionRunAtomic(conn, row.runId(), nowMs)) {
        expired++;
      }
    }
    return new int[] {settled, expired};
  }

  private static List<DueExpeditionRow> loadDueExpeditions(
      Connection conn, String currentWeek, long nowMs) throws SQLException {
    String sql = "SELECT run_id, guild_id, stage_hash, diamond_pool, clear_time_sec, "
        + "state, boss_remaining_hp FROM guild_expedition_run "
        + "WHERE settled=0 AND week_key<>'' AND week_key<>? AND started_at < ? ORDER BY run_id ASC";
    List<DueExpeditionRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, currentWeek);
      ps.setLong(2, nowMs);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new DueExpeditionRow(
              rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getLong(4),
              rs.getLong(5), rs.getString(6), rs.getLong(7)));
        }
      }
    }
    return rows;
  }

  private static boolean expireExpeditionRunAtomic(Connection conn, long runId, long nowMs)
      throws SQLException {
    String sql = "UPDATE guild_expedition_run SET state='EXPIRED', settled=1, completed_at=? "
        + "WHERE run_id=? AND settled=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowMs);
      ps.setLong(2, runId);
      return ps.executeUpdate() == 1;
    }
  }

  private static int settleDueSiegeBidsAtomic(Connection conn, String currentWeek, long nowMs)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_siege_bid")) {
      return 0;
    }
    GuildExpeditionService.ensureSchema(conn);
    List<DueSiegeBidRow> winners = loadDueSiegeBidWinners(conn, currentWeek, nowMs);
    int settled = 0;
    for (DueSiegeBidRow win : winners) {
      if (GuildExpeditionService.settleSiegeBidCycleAtomic(
          conn, win.cycleKey(), win.zoneId(), win.winnerGuildId(), nowMs)) {
        settled++;
      }
    }
    return settled;
  }

  private static List<DueSiegeBidRow> loadDueSiegeBidWinners(
      Connection conn, String currentWeek, long nowMs) throws SQLException {
    String sql = "SELECT cycle_key, zone_id, guild_id FROM guild_siege_bid "
        + "WHERE cycle_key<>'' AND cycle_key<>? AND updated_at < ? "
        + "ORDER BY cycle_key ASC, zone_id ASC, bid_point DESC, updated_at ASC, guild_id ASC";
    List<DueSiegeBidRow> winners = new ArrayList<>();
    Set<String> seenZone = new HashSet<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, currentWeek);
      ps.setLong(2, nowMs);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String cycleKey = rs.getString(1);
          int zoneId = rs.getInt(2);
          if (seenZone.add(cycleKey + ":" + zoneId)) {
            winners.add(new DueSiegeBidRow(cycleKey, zoneId, rs.getInt(3)));
          }
        }
      }
    }
    return winners;
  }

  private static boolean isPriorWeek(long epochMs, String currentWeek) {
    if (epochMs <= 0L) {
      return false;
    }
    String entryWeek = RaidInstanceService.weekKey(Instant.ofEpochMilli(epochMs));
    return !entryWeek.equals(currentWeek);
  }

  private static int sumScores(List<CompRound> rounds) {
    int total = 0;
    for (CompRound round : rounds) {
      total += Math.max(0, round.myScore());
    }
    return total;
  }

  private static long bestClearTime(List<CompRound> rounds) {
    long best = 0L;
    for (CompRound round : rounds) {
      long t = round.clearTimeMs();
      if (t > 0L && (best == 0L || t < best)) {
        best = t;
      }
    }
    return best;
  }

  private static boolean isWinner(
      int scoreA, long timeA, long guildA, int scoreB, long timeB, long guildB) {
    if (scoreA != scoreB) {
      return scoreA > scoreB;
    }
    if (timeA > 0L && timeB > 0L && timeA != timeB) {
      return timeA < timeB;
    }
    if (timeA > 0L && timeB == 0L) {
      return true;
    }
    if (timeA == 0L && timeB > 0L) {
      return false;
    }
    return guildA <= guildB;
  }

  private static String resolveRoundStageId(List<CompRound> roundsA, List<CompRound> roundsB) {
    if (!roundsA.isEmpty()) {
      return roundsA.get(roundsA.size() - 1).stageId();
    }
    if (!roundsB.isEmpty()) {
      return roundsB.get(roundsB.size() - 1).stageId();
    }
    return "GuildCompStage01";
  }
}
