// 【模块职责】管理 PVP 单局权威击杀、伤害、小回合胜场写入与复活冷却校验状态机。
// 【上游入口与下游输出】PvpMatchService 在 runAtomic 事务内调用；写入 pvp_match_member_stats、pvp_room_member 与 pvp_room。
// 【线程模型与不变量】所有写入共享调用方 SQLite 事务；仅接受 PLAYING 房间内合法对阵成员事件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更计分或复活规则后运行 PvpScoringLedgerRegression 与 PhaseEPvpRaidRegression。
package org.jfzr.pvp.arena;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class PvpCombatLedger {
  public static final long DEFAULT_REVIVE_COOLDOWN_MS = 5_000L;

  public record ReviveOutcome(boolean revived, String playerName, int positionIndex) {
    public static ReviveOutcome rejected() {
      return new ReviveOutcome(false, "", 0);
    }
  }

  public record CombatMutation(
      boolean accepted, int redScore, int blueScore, int fightEndScore, boolean ranked,
      boolean reachedEnd, int winnerId, int loserId) {
    public static CombatMutation rejected() {
      return new CombatMutation(false, 0, 0, 0, false, false, 0, 0);
    }
  }

  record RoomState(String state, boolean ranked, int fightEndScore, int redScore, int blueScore) {}

  record MemberTeam(int team, int slotIndex, String playerName) {}

  private PvpCombatLedger() {}

  public static CombatMutation recordKill(
      Connection conn, int roomSerial, int killerId, int victimId,
      List<Integer> assistIds, long nowMs) throws SQLException {
    RoomState room = loadRoomState(conn, roomSerial);
    if (room == null || !"PLAYING".equals(room.state())) {
      return CombatMutation.rejected();
    }
    MemberTeam killer = loadMember(conn, roomSerial, killerId);
    MemberTeam victim = loadMember(conn, roomSerial, victimId);
    if (killer == null || victim == null || killer.team() == victim.team()) {
      return CombatMutation.rejected();
    }
    if (loadDeathAndReviveCount(conn, roomSerial, victimId)[0] > 0L) {
      return CombatMutation.rejected();
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    applyKillerStats(conn, roomSerial, killerId);
    applyVictimDeath(conn, roomSerial, victimId, ts);
    applyAssists(conn, roomSerial, killerId, victimId, killer.team(), assistIds);
    int nextRed = killer.team() == 1 ? room.redScore() + 1 : room.redScore();
    int nextBlue = killer.team() == 2 ? room.blueScore() + 1 : room.blueScore();
    updateRoomScores(conn, roomSerial, nextRed, nextBlue, ts);
    boolean reached = nextRed >= room.fightEndScore() || nextBlue >= room.fightEndScore();
    return new CombatMutation(true, nextRed, nextBlue, room.fightEndScore(), room.ranked(),
        reached, killerId, victimId);
  }

  public static CombatMutation recordDamage(
      Connection conn, int roomSerial, int attackerId, int defenderId,
      long damageAmount, long nowMs) throws SQLException {
    if (damageAmount <= 0L) {
      return CombatMutation.rejected();
    }
    RoomState room = loadRoomState(conn, roomSerial);
    if (room == null || !"PLAYING".equals(room.state())) {
      return CombatMutation.rejected();
    }
    MemberTeam attacker = loadMember(conn, roomSerial, attackerId);
    MemberTeam defender = loadMember(conn, roomSerial, defenderId);
    if (attacker == null || defender == null || attacker.team() == defender.team()) {
      return CombatMutation.rejected();
    }
    if (loadDeathAndReviveCount(conn, roomSerial, defenderId)[0] > 0L) {
      return CombatMutation.rejected();
    }
    String sql = "INSERT INTO pvp_match_member_stats(room_serial,character_id,damage_dealt) "
        + "VALUES(?,?,?) ON CONFLICT(room_serial,character_id) DO UPDATE SET "
        + "damage_dealt=CASE WHEN damage_dealt >= 9223372036854775807 - excluded.damage_dealt "
        + "THEN 9223372036854775807 ELSE damage_dealt + excluded.damage_dealt END";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, attackerId);
      ps.setLong(3, damageAmount);
      ps.executeUpdate();
    }
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    updateRoomScores(conn, roomSerial, room.redScore(), room.blueScore(), ts);
    return new CombatMutation(true, room.redScore(), room.blueScore(), room.fightEndScore(),
        room.ranked(), false, 0, 0);
  }

  public static CombatMutation recordSubstageWin(
      Connection conn, int roomSerial, int winnerId, long nowMs) throws SQLException {
    RoomState room = loadRoomState(conn, roomSerial);
    if (room == null || !"PLAYING".equals(room.state())) {
      return CombatMutation.rejected();
    }
    MemberTeam winner = loadMember(conn, roomSerial, winnerId);
    if (winner == null) {
      return CombatMutation.rejected();
    }
    int loserId = findOpponent(conn, roomSerial, winner.team());
    if (loserId <= 0) {
      return CombatMutation.rejected();
    }
    applyRoundWinStats(conn, roomSerial, winnerId);
    int nextRed = winner.team() == 1 ? room.redScore() + 1 : room.redScore();
    int nextBlue = winner.team() == 2 ? room.blueScore() + 1 : room.blueScore();
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    updateRoomScores(conn, roomSerial, nextRed, nextBlue, ts);
    boolean reached = nextRed >= room.fightEndScore() || nextBlue >= room.fightEndScore();
    return new CombatMutation(true, nextRed, nextBlue, room.fightEndScore(), room.ranked(),
        reached, winnerId, loserId);
  }

  public static ReviveOutcome attemptRevive(
      Connection conn, int characterId, String fallbackName, long nowMs, long cooldownMs)
      throws SQLException {
    int roomSerial = findPlayingRoom(conn, characterId);
    if (roomSerial <= 0) {
      return ReviveOutcome.rejected();
    }
    MemberTeam member = loadMember(conn, roomSerial, characterId);
    if (member == null) {
      return ReviveOutcome.rejected();
    }
    long[] deathAndRevives = loadDeathAndReviveCount(conn, roomSerial, characterId);
    long lastDeathMs = deathAndRevives[0];
    int reviveCount = (int) deathAndRevives[1];
    long ts = nowMs > 0L ? nowMs : System.currentTimeMillis();
    if (lastDeathMs <= 0L || ts - lastDeathMs < Math.max(0L, cooldownMs)) {
      return ReviveOutcome.rejected();
    }
    int nextReviveCount = reviveCount + 1;
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_match_member_stats SET last_death_ms=0, revive_count=? "
            + "WHERE room_serial=? AND character_id=? AND last_death_ms>0")) {
      ps.setInt(1, nextReviveCount);
      ps.setInt(2, roomSerial);
      ps.setInt(3, characterId);
      if (ps.executeUpdate() <= 0) {
        return ReviveOutcome.rejected();
      }
    }
    int posIndex = 1 + ((Math.max(1, member.team()) - 1) * 4)
        + ((Math.max(0, member.slotIndex()) + nextReviveCount) % 4);
    String safeFallback = fallbackName == null ? "" : fallbackName;
    String name = member.playerName().isEmpty() ? safeFallback : member.playerName();
    return new ReviveOutcome(true, name, posIndex);
  }

  private static void applyKillerStats(Connection conn, int roomSerial, int killerId)
      throws SQLException {
    String statsSql = "INSERT INTO pvp_match_member_stats("
        + "room_serial,character_id,kills,current_streak,max_streak) VALUES(?,?,1,1,1) "
        + "ON CONFLICT(room_serial,character_id) DO UPDATE SET "
        + "kills=kills+1, current_streak=current_streak+1, "
        + "max_streak=MAX(max_streak, current_streak+1)";
    try (PreparedStatement ps = conn.prepareStatement(statsSql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, killerId);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_room_member SET kills=kills+1, score=score+1 WHERE room_serial=? AND character_id=?")) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, killerId);
      ps.executeUpdate();
    }
  }

  private static void applyVictimDeath(Connection conn, int roomSerial, int victimId, long ts)
      throws SQLException {
    String statsSql = "INSERT INTO pvp_match_member_stats("
        + "room_serial,character_id,deaths,current_streak,last_death_ms) VALUES(?,?,1,0,?) "
        + "ON CONFLICT(room_serial,character_id) DO UPDATE SET "
        + "deaths=deaths+1, current_streak=0, last_death_ms=excluded.last_death_ms";
    try (PreparedStatement ps = conn.prepareStatement(statsSql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, victimId);
      ps.setLong(3, ts);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_room_member SET deaths=deaths+1 WHERE room_serial=? AND character_id=?")) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, victimId);
      ps.executeUpdate();
    }
  }

  private static void applyAssists(
      Connection conn, int roomSerial, int killerId, int victimId, int killerTeam,
      List<Integer> assistIds) throws SQLException {
    if (assistIds == null || assistIds.isEmpty()) {
      return;
    }
    Set<Integer> unique = new LinkedHashSet<>(assistIds);
    String sql = "INSERT INTO pvp_match_member_stats(room_serial,character_id,assists) VALUES(?,?,1) "
        + "ON CONFLICT(room_serial,character_id) DO UPDATE SET assists=assists+1";
    for (Integer id : unique) {
      if (id == null || id <= 0 || id == killerId || id == victimId) {
        continue;
      }
      MemberTeam mate = loadMember(conn, roomSerial, id);
      if (mate == null || mate.team() != killerTeam) {
        continue;
      }
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, roomSerial);
        ps.setInt(2, id);
        ps.executeUpdate();
      }
    }
  }

  private static void applyRoundWinStats(Connection conn, int roomSerial, int winnerId)
      throws SQLException {
    String statsSql = "INSERT INTO pvp_match_member_stats(room_serial,character_id,round_wins) "
        + "VALUES(?,?,1) ON CONFLICT(room_serial,character_id) DO UPDATE SET "
        + "round_wins=round_wins+1";
    try (PreparedStatement ps = conn.prepareStatement(statsSql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, winnerId);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_room_member SET score=score+1 WHERE room_serial=? AND character_id=?")) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, winnerId);
      ps.executeUpdate();
    }
  }

  private static void updateRoomScores(
      Connection conn, int roomSerial, int redScore, int blueScore, long ts) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_room SET red_score=?, blue_score=?, updated_at=? WHERE room_serial=?")) {
      ps.setInt(1, redScore);
      ps.setInt(2, blueScore);
      ps.setLong(3, ts);
      ps.setInt(4, roomSerial);
      ps.executeUpdate();
    }
  }

  static RoomState loadRoomState(Connection conn, int roomSerial) throws SQLException {
    String sql = "SELECT state, is_ranked, fight_end_score, red_score, blue_score "
        + "FROM pvp_room WHERE room_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new RoomState(rs.getString(1), rs.getInt(2) != 0,
            rs.getInt(3), rs.getInt(4), rs.getInt(5));
      }
    }
  }

  static MemberTeam loadMember(Connection conn, int roomSerial, int characterId)
      throws SQLException {
    String sql = "SELECT team, slot_index, player_name FROM pvp_room_member "
        + "WHERE room_serial=? AND character_id=? AND list_type=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String name = rs.getString(3);
        return new MemberTeam(rs.getInt(1), rs.getInt(2), name == null ? "" : name);
      }
    }
  }

  private static int findOpponent(Connection conn, int roomSerial, int myTeam) throws SQLException {
    String sql = "SELECT character_id FROM pvp_room_member "
        + "WHERE room_serial=? AND list_type=0 AND team<>? "
        + "ORDER BY character_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, myTeam);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int findPlayingRoom(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT r.room_serial FROM pvp_room r "
        + "JOIN pvp_room_member m ON m.room_serial=r.room_serial "
        + "WHERE m.character_id=? AND m.list_type=0 AND r.state='PLAYING' "
        + "ORDER BY r.room_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long[] loadDeathAndReviveCount(Connection conn, int roomSerial, int characterId)
      throws SQLException {
    String sql = "SELECT last_death_ms, revive_count FROM pvp_match_member_stats "
        + "WHERE room_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new long[] {rs.getLong(1), rs.getInt(2)} : new long[] {0L, 0L};
      }
    }
  }
}
