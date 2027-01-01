// 【模块职责】提供 L006 备战态跨系统静态互斥守卫与断线/进决赛房自动解锁入口。
// 【上游入口与下游输出】供副本、交易、自动战斗与会话断线/决赛拉人处静态查询或释放 l006_pvp_awaiting_state 锁。
// 【线程模型与不变量】所有查询均只读零写盘；自动释放走原子事务并绕过切换冷却与频控，保证不产生幽灵锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增互斥维度或修改释放时机后运行 L006PvpAwaitingTest。
package org.jfzr.expansion.l006;

import java.sql.Connection;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l006.L006PvpAwaitingService.ActivityConflictChecker;
import org.jfzr.expansion.l006.L006PvpAwaitingService.AwaitingReleaseResult;

public final class L006AwaitingMutexGuard {
  public static final int RESULT_ALLOWED = 0;
  public static final int ERR_BLOCKED_BY_PVP_AWAITING = 10;
  public static final int ERR_BLOCKED_BY_CONFLICTING_ACTIVITY =
      L006PvpAwaitingService.ERR_CONFLICTING_ACTIVITY;

  public record MutexDecision(boolean allowed, int errorCode, String reason) {
    public static MutexDecision allow() {
      return new MutexDecision(true, RESULT_ALLOWED, "ALLOWED");
    }

    public static MutexDecision block(String reason) {
      return new MutexDecision(false, ERR_BLOCKED_BY_PVP_AWAITING, reason);
    }

    public static MutexDecision blockConflict(String reason) {
      return new MutexDecision(false, ERR_BLOCKED_BY_CONFLICTING_ACTIVITY, reason);
    }
  }

  private L006AwaitingMutexGuard() {}

  public static boolean canEnterDungeon(P12WaveStateDao dao, int characterId) {
    return checkDungeonEntry(dao, characterId).allowed();
  }

  public static boolean canInitiateTrade(P12WaveStateDao dao, int characterId) {
    return checkTradeInitiation(dao, characterId).allowed();
  }

  public static boolean canInitiateTrade(P12WaveStateDao dao, int initiatorId, int targetId) {
    return canInitiateTrade(dao, initiatorId) && canInitiateTrade(dao, targetId);
  }

  public static boolean canEnterAutoBattle(P12WaveStateDao dao, int characterId) {
    return checkAutoBattleEntry(dao, characterId).allowed();
  }

  public static MutexDecision checkDungeonEntry(P12WaveStateDao dao, int characterId) {
    if (L006PvpAwaitingService.isPvpAwaiting(dao, characterId)) {
      return MutexDecision.block("PVP_AWAITING_BLOCKS_DUNGEON");
    }
    return MutexDecision.allow();
  }

  public static MutexDecision checkTradeInitiation(P12WaveStateDao dao, int characterId) {
    if (L006PvpAwaitingService.isPvpAwaiting(dao, characterId)) {
      return MutexDecision.block("PVP_AWAITING_BLOCKS_TRADE");
    }
    return MutexDecision.allow();
  }

  public static MutexDecision checkAutoBattleEntry(P12WaveStateDao dao, int characterId) {
    if (L006PvpAwaitingService.isPvpAwaiting(dao, characterId)) {
      return MutexDecision.block("PVP_AWAITING_BLOCKS_AUTOBATTLE");
    }
    return MutexDecision.allow();
  }

  public static MutexDecision checkPvpAwaitingEntry(P12WaveStateDao dao, int characterId) {
    return checkPvpAwaitingEntry(dao, characterId, null);
  }

  public static MutexDecision checkPvpAwaitingEntry(
      P12WaveStateDao dao, int characterId, ActivityConflictChecker conflictChecker) {
    if (dao == null || characterId <= 0) {
      return MutexDecision.allow();
    }
    String conflict =
        dao.runRead(
            conn ->
                L006PvpAwaitingService.findReverseMutexConflict(conn, characterId, conflictChecker));
    return conflict == null ? MutexDecision.allow() : MutexDecision.blockConflict(conflict);
  }

  public static AwaitingReleaseResult onDisconnect(P12WaveStateDao dao, int characterId) {
    return L006PvpAwaitingService.releaseLock(dao, characterId, "DISCONNECT");
  }

  public static AwaitingReleaseResult onFinalsRoomEntered(P12WaveStateDao dao, int characterId) {
    return L006PvpAwaitingService.releaseLock(dao, characterId, "FINALS_ROOM_ENTERED");
  }

  public static AwaitingReleaseResult onTournamentCancelled(P12WaveStateDao dao, int characterId) {
    return L006PvpAwaitingService.releaseLock(dao, characterId, "TOURNAMENT_CANCELLED");
  }

  public static AwaitingReleaseResult onEliminatedOrCrowned(P12WaveStateDao dao, int characterId) {
    return L006PvpAwaitingService.releaseLock(dao, characterId, "ELIMINATED_OR_CROWNED");
  }

  public static int onSeasonEnded(P12WaveStateDao dao, int seasonId) {
    return L006PvpAwaitingService.releaseSeasonLocks(dao, seasonId);
  }

  static boolean onTournamentCancelled(Connection conn, int characterId) throws SQLException {
    return L006PvpAwaitingStore.releaseAwaitingRow(conn, characterId);
  }

  static boolean onEliminatedOrCrowned(Connection conn, int characterId) throws SQLException {
    return L006PvpAwaitingStore.releaseAwaitingRow(conn, characterId);
  }

  static int onSeasonEnded(Connection conn, int seasonId) throws SQLException {
    return L006PvpAwaitingStore.releaseSeasonAwaitingRows(conn, seasonId);
  }
}
