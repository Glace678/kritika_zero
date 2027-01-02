// 【职责】整队结算时计算双方天梯变动与主角历史序号。
// 【上下游】PvpMatchService 调用，沿同一连接逐人写入赛季、每日进度及历史。
// 【不变量】主胜者优先、原队员次序、重复保护与 Glicko 计算不变。
// 【验证】跑团队赛事、评分边界和赛季每日奖励；对照全部分值与账本。
package org.jfzr.pvp;

import static org.jfzr.pvp.PvpMatchService.MatchSettlement;
import static org.jfzr.pvp.PvpMatchService.dayKey;
import static org.jfzr.pvp.PvpMatchService.tierForRating;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.jfzr.pvp.arena.PracticeRating;

final class PvpTeamSettlement {
  private PvpTeamSettlement() {}

  static MatchSettlement recordTeamResult(
      Connection conn, int roomSerial, boolean ranked,
      List<Integer> rawWinners, List<Integer> rawLosers,
      int primaryWinnerId, int primaryLoserId, boolean draw, long now) throws SQLException {
    List<Integer> winners = orderWithPrimaryFirst(rawWinners, primaryWinnerId);
    List<Integer> losers = orderWithPrimaryFirst(rawLosers, primaryLoserId);
    int seasonId = PvpSeasonStore.activeSeasonId(conn);
    boolean sameAccount = hasCrossTeamSameAccount(conn, winners, losers);
    int leadWinner = winners.isEmpty() ? primaryWinnerId : winners.getFirst();
    int leadLoser = losers.isEmpty() ? primaryLoserId : losers.getFirst();
    if (ranked && sameAccount) {
      int wRating = PvpSeasonStore.readRatingPoints(conn, seasonId, leadWinner);
      int lRating = PvpSeasonStore.readRatingPoints(conn, seasonId, leadLoser);
      PvpSeasonStore.markRoomSettled(conn, roomSerial, now);
      return new MatchSettlement(0L, roomSerial, leadWinner, leadLoser, draw,
          wRating, wRating, lRating, lRating, tierForRating(wRating), tierForRating(lRating));
    }
    Map<Integer, int[]> ratingChanges = settleTeamRatings(
        conn, roomSerial, seasonId, ranked, winners, losers, draw, now);
    long primaryMatchId = insertTeamMatchHistory(
        conn, roomSerial, seasonId, winners, losers, ratingChanges, draw, now);
    if (!sameAccount) {
      String day = dayKey(now);
      for (int winnerId : winners) {
        PvpSeasonStore.recordDailyMatchProgress(conn, day, winnerId, !draw, now);
      }
      for (int loserId : losers) {
        PvpSeasonStore.recordDailyMatchProgress(conn, day, loserId, false, now);
      }
    }
    PvpSeasonStore.markRoomSettled(conn, roomSerial, now);
    int[] leadW = ratingChanges.getOrDefault(leadWinner, new int[] {PracticeRating.START, PracticeRating.START});
    int[] leadL = ratingChanges.getOrDefault(leadLoser, new int[] {PracticeRating.START, PracticeRating.START});
    return new MatchSettlement(primaryMatchId, roomSerial, leadWinner, leadLoser, draw,
        leadW[0], leadW[1], leadL[0], leadL[1], tierForRating(leadW[1]), tierForRating(leadL[1]));
  }

  private static Map<Integer, int[]> settleTeamRatings(
      Connection conn, int roomSerial, int seasonId, boolean ranked,
      List<Integer> winners, List<Integer> losers, boolean draw, long now) throws SQLException {
    Map<Integer, int[]> changes = new java.util.LinkedHashMap<>();
    if (!ranked) {
      for (int id : winners) {
        int pts = Math.max(0, PvpSeasonStore.readRatingPoints(conn, seasonId, id));
        changes.put(id, new int[] {pts, pts});
      }
      for (int id : losers) {
        int pts = Math.max(0, PvpSeasonStore.readRatingPoints(conn, seasonId, id));
        changes.put(id, new int[] {pts, pts});
      }
      return changes;
    }
    Map<Integer, String> names = PvpRoundStore.loadParticipantNames(conn, roomSerial);
    Map<Integer, PracticeRating> winnerOld = loadTeamRatings(conn, seasonId, winners, names, now);
    Map<Integer, PracticeRating> loserOld = loadTeamRatings(conn, seasonId, losers, names, now);
    PracticeRating avgWinner = averagePracticeRating(winnerOld.values());
    PracticeRating avgLoser = averagePracticeRating(loserOld.values());
    PracticeRating.Result wRes = draw ? PracticeRating.Result.DRAW : PracticeRating.Result.WIN;
    PracticeRating.Result lRes = draw ? PracticeRating.Result.DRAW : PracticeRating.Result.LOSS;
    int decisive = draw ? 0 : 1;
    int tied = 1 - decisive;
    for (int id : winners) {
      PracticeRating oldR = winnerOld.get(id);
      PracticeRating nextR = oldR.period(List.of(new PracticeRating.Game(avgLoser, wRes)));
      int before = Math.max(0, (int) Math.round(oldR.points()));
      int after = Math.max(0, (int) Math.round(nextR.points()));
      PvpSeasonStore.applyRatingUpdate(conn, seasonId, id, nextR, after, decisive, 0, tied, now);
      changes.put(id, new int[] {before, after});
    }
    for (int id : losers) {
      PracticeRating oldR = loserOld.get(id);
      PracticeRating nextR = oldR.period(List.of(new PracticeRating.Game(avgWinner, lRes)));
      int before = Math.max(0, (int) Math.round(oldR.points()));
      int after = Math.max(0, (int) Math.round(nextR.points()));
      PvpSeasonStore.applyRatingUpdate(conn, seasonId, id, nextR, after, 0, decisive, tied, now);
      changes.put(id, new int[] {before, after});
    }
    return changes;
  }

  private static Map<Integer, PracticeRating> loadTeamRatings(
      Connection conn, int seasonId, List<Integer> members, Map<Integer, String> names, long now)
      throws SQLException {
    Map<Integer, PracticeRating> out = new java.util.LinkedHashMap<>();
    for (int id : members) {
      PvpSeasonStore.ensurePlayerRating(conn, seasonId, id, names.getOrDefault(id, ""), now);
      out.put(id, PvpSeasonStore.loadPracticeRating(conn, seasonId, id, now));
    }
    return out;
  }

  private static PracticeRating averagePracticeRating(Collection<PracticeRating> ratings) {
    if (ratings.isEmpty()) {
      return PracticeRating.initial();
    }
    double sumPts = 0.0;
    double sumDev = 0.0;
    double sumVol = 0.0;
    for (PracticeRating r : ratings) {
      sumPts += r.points();
      sumDev += r.deviation();
      sumVol += r.volatility();
    }
    int count = ratings.size();
    return new PracticeRating(sumPts / count, sumDev / count, sumVol / count);
  }

  private static long insertTeamMatchHistory(
      Connection conn, int roomSerial, int seasonId,
      List<Integer> winners, List<Integer> losers,
      Map<Integer, int[]> ratingChanges, boolean draw, long now) throws SQLException {
    int pairs = Math.max(winners.size(), losers.size());
    long primaryMatchId = 0L;
    for (int i = 0; i < pairs; i++) {
      int wId = winners.get(i % winners.size());
      int lId = losers.get(i % losers.size());
      int[] wChange = ratingChanges.getOrDefault(wId, new int[] {PracticeRating.START, PracticeRating.START});
      int[] lChange = ratingChanges.getOrDefault(lId, new int[] {PracticeRating.START, PracticeRating.START});
      long matchId = PvpSeasonStore.insertMatchHistory(
          conn, roomSerial, seasonId, wId, lId, draw,
          wChange[0], wChange[1], lChange[0], lChange[1], now);
      if (i == 0) {
        primaryMatchId = matchId;
      }
    }
    return primaryMatchId;
  }

  private static List<Integer> orderWithPrimaryFirst(List<Integer> members, int primaryId) {
    java.util.ArrayList<Integer> ordered = new java.util.ArrayList<>(members.size());
    if (primaryId > 0 && members.contains(primaryId)) {
      ordered.add(primaryId);
    }
    for (int id : members) {
      if (!ordered.contains(id)) {
        ordered.add(id);
      }
    }
    return ordered;
  }

  private static boolean hasCrossTeamSameAccount(
      Connection conn, List<Integer> winners, List<Integer> losers) throws SQLException {
    for (int wId : winners) {
      for (int lId : losers) {
        if (PvpMatchmakingStore.sameAccount(conn, wId, lId)) {
          return true;
        }
      }
    }
    return false;
  }
}
