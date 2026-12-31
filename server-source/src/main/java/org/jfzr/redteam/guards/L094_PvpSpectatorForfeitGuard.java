/* 【模块职责】PVP 断线判负观战过滤防线胶囊（L094），屏蔽 list_type=1/team=0 观战者导致的孤儿房误判。
 * 【上游入口与下游输出】供 PvpMatchService/PvpMatchStore 接线与 Chaos 靶场调用；输出活跃队伍数、判胜决策与孤儿房回收结果。
 * 【线程模型与不变量】无状态纯函数与原子事务助手；仅统计 listType==0 && team>0 && !disconnected 真实参战选手。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后必须运行 L094_PvpSpectatorOrphanRoomTest 与 PvpLeaveRoomRegression。
 */
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.pvp.PvpMatchService;

public final class L094_PvpSpectatorForfeitGuard {
  public static final int LIST_TYPE_COMBATANT = 0;
  public static final int LIST_TYPE_SPECTATOR = 1;

  private static final String SQL_COUNT_REMAINING_ACTIVE_TEAMS =
      "SELECT COUNT(DISTINCT team) FROM pvp_room_member "
          + "WHERE room_serial=? AND character_id<>? AND list_type=0 AND team>0";

  private static final String SQL_LOAD_ROOM_MEMBERS =
      "SELECT character_id, team, list_type FROM pvp_room_member "
          + "WHERE room_serial=? ORDER BY character_id ASC";

  private static final String SQL_LOAD_ROOM_STATE =
      "SELECT state, is_ranked, mode FROM pvp_room WHERE room_serial=?";

  private L094_PvpSpectatorForfeitGuard() {}

  public record PvpMemberSnapshot(
      int characterId, int team, int listType, boolean disconnected) {
    public boolean isActiveCombatant() {
      return listType == LIST_TYPE_COMBATANT && team > 0 && !disconnected;
    }
  }

  public enum ForfeitAction {
    CONTINUE_MATCH,
    FORFEIT_WIN,
    CANCEL_DRAW_ORPHAN
  }

  public record ForfeitDecision(
      ForfeitAction action,
      int remainingActiveTeams,
      int winningTeam,
      int winnerCharacterId,
      boolean shouldReclaimOrphanRoom) {
    public boolean shouldRecordForfeitWin() {
      return action == ForfeitAction.FORFEIT_WIN && winnerCharacterId > 0;
    }
  }

  private record RoomSettlementMeta(String state, boolean ranked, String mode) {}

  public static int countRemainingActiveTeams(List<PvpMemberSnapshot> members) {
    return countRemainingActiveTeamsExcluding(members, -1);
  }

  public static int countRemainingActiveTeamsExcluding(
      List<PvpMemberSnapshot> members, int excludeCharacterId) {
    if (members == null || members.isEmpty()) {
      return 0;
    }
    Set<Integer> activeTeams = new LinkedHashSet<>();
    for (PvpMemberSnapshot member : members) {
      if (isSurvivingCombatant(member, excludeCharacterId)) {
        activeTeams.add(member.team());
      }
    }
    return activeTeams.size();
  }

  public static ForfeitDecision evaluateForfeitOnDisconnect(List<PvpMemberSnapshot> members) {
    return evaluateForfeitOnDisconnect(members, -1);
  }

  public static ForfeitDecision evaluateForfeitOnDisconnect(
      List<PvpMemberSnapshot> members, int disconnectedCharacterId) {
    Map<Integer, Integer> teamToWinnerId = collectSurvivingTeamLeaders(members, disconnectedCharacterId);
    int remainingTeams = teamToWinnerId.size();
    if (remainingTeams >= 2) {
      return new ForfeitDecision(ForfeitAction.CONTINUE_MATCH, remainingTeams, 0, 0, false);
    }
    if (remainingTeams == 1) {
      Map.Entry<Integer, Integer> winner = teamToWinnerId.entrySet().iterator().next();
      return new ForfeitDecision(
          ForfeitAction.FORFEIT_WIN, 1, winner.getKey(), winner.getValue(), true);
    }
    return new ForfeitDecision(ForfeitAction.CANCEL_DRAW_ORPHAN, 0, 0, 0, true);
  }

  public static int countRemainingActiveTeamsSql(
      Connection conn, int roomSerial, int excludeCharacterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_COUNT_REMAINING_ACTIVE_TEAMS)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, excludeCharacterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  public static List<PvpMemberSnapshot> loadRoomMemberSnapshots(
      Connection conn, int roomSerial) throws SQLException {
    List<PvpMemberSnapshot> result = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(SQL_LOAD_ROOM_MEMBERS)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          result.add(new PvpMemberSnapshot(rs.getInt(1), rs.getInt(2), rs.getInt(3), false));
        }
      }
    }
    return result;
  }

  public static ForfeitDecision applyGuardedDisconnect(
      P12WaveStateDao dao, int roomSerial, int disconnectedCharacterId) {
    return applyGuardedDisconnect(dao, roomSerial, disconnectedCharacterId, List.of());
  }

  public static ForfeitDecision applyGuardedDisconnect(
      P12WaveStateDao dao,
      int roomSerial,
      int disconnectedCharacterId,
      List<Integer> additionalDisconnectedIds) {
    if (dao == null || roomSerial <= 0 || disconnectedCharacterId <= 0) {
      return new ForfeitDecision(ForfeitAction.CONTINUE_MATCH, 0, 0, 0, false);
    }
    Set<Integer> dropped = collectDroppedIds(disconnectedCharacterId, additionalDisconnectedIds);
    RoomSettlementMeta meta = loadRoomMeta(dao, roomSerial);
    if (meta == null || !"PLAYING".equals(meta.state())) {
      PvpMatchService.onDisconnect(dao, disconnectedCharacterId);
      return new ForfeitDecision(ForfeitAction.CONTINUE_MATCH, 0, 0, 0, false);
    }
    List<PvpMemberSnapshot> snapshots = loadSnapshotsWithDropped(dao, roomSerial, dropped);
    ForfeitDecision decision = evaluateForfeitOnDisconnect(snapshots);
    if (decision.action() == ForfeitAction.CONTINUE_MATCH) {
      removeMemberOnly(dao, roomSerial, disconnectedCharacterId);
      return decision;
    }
    executeOrphanSettlement(dao, roomSerial, meta, decision, disconnectedCharacterId);
    return decision;
  }

  private static Map<Integer, Integer> collectSurvivingTeamLeaders(
      List<PvpMemberSnapshot> members, int excludeCharacterId) {
    Map<Integer, Integer> teamToWinnerId = new LinkedHashMap<>();
    if (members == null || members.isEmpty()) {
      return teamToWinnerId;
    }
    for (PvpMemberSnapshot member : members) {
      if (!isSurvivingCombatant(member, excludeCharacterId)) {
        continue;
      }
      int charId = member.characterId();
      teamToWinnerId.merge(member.team(), charId, Math::min);
    }
    return teamToWinnerId;
  }

  private static boolean isSurvivingCombatant(PvpMemberSnapshot member, int excludeCharacterId) {
    if (member == null || !member.isActiveCombatant()) {
      return false;
    }
    return member.characterId() != excludeCharacterId;
  }

  private static Set<Integer> collectDroppedIds(int primaryId, List<Integer> additionalIds) {
    Set<Integer> dropped = new LinkedHashSet<>();
    dropped.add(primaryId);
    if (additionalIds != null) {
      dropped.addAll(additionalIds);
    }
    return dropped;
  }

  private static RoomSettlementMeta loadRoomMeta(P12WaveStateDao dao, int roomSerial) {
    return dao.runAtomic(false, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(SQL_LOAD_ROOM_STATE)) {
        ps.setInt(1, roomSerial);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return null;
          }
          return new RoomSettlementMeta(rs.getString(1), rs.getInt(2) != 0, rs.getString(3));
        }
      }
    });
  }

  private static List<PvpMemberSnapshot> loadSnapshotsWithDropped(
      P12WaveStateDao dao, int roomSerial, Set<Integer> droppedIds) {
    return dao.runAtomic(false, conn -> {
      List<PvpMemberSnapshot> raw = loadRoomMemberSnapshots(conn, roomSerial);
      List<PvpMemberSnapshot> marked = new ArrayList<>(raw.size());
      for (PvpMemberSnapshot m : raw) {
        boolean isDropped = droppedIds.contains(m.characterId());
        marked.add(new PvpMemberSnapshot(m.characterId(), m.team(), m.listType(), isDropped));
      }
      return marked;
    });
  }

  private static void executeOrphanSettlement(
      P12WaveStateDao dao,
      int roomSerial,
      RoomSettlementMeta meta,
      ForfeitDecision decision,
      int disconnectedCharacterId) {
    boolean settleForfeit = meta.ranked()
        || PvpMatchService.MODE_TOURN_PRELIM.equals(meta.mode())
        || PvpMatchService.MODE_TOURN_FINALS.equals(meta.mode());
    if (decision.shouldRecordForfeitWin() && settleForfeit) {
      PvpMatchService.settleMatch(
          dao, roomSerial, decision.winnerCharacterId(), disconnectedCharacterId, false);
      return;
    }
    markRoomSettledAtomic(dao, roomSerial);
  }

  private static void removeMemberOnly(P12WaveStateDao dao, int roomSerial, int characterId) {
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "DELETE FROM pvp_room_member WHERE room_serial=? AND character_id=?")) {
        ps.setInt(1, roomSerial);
        ps.setInt(2, characterId);
        ps.executeUpdate();
      }
      return null;
    });
  }

  private static void markRoomSettledAtomic(P12WaveStateDao dao, int roomSerial) {
    long now = System.currentTimeMillis();
    dao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE pvp_room SET state='SETTLED', is_playing=0, updated_at=? WHERE room_serial=?")) {
        ps.setLong(1, now);
        ps.setInt(2, roomSerial);
        ps.executeUpdate();
      }
      return null;
    });
  }
}
