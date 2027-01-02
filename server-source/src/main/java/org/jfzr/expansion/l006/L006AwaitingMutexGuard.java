// 【模块职责】提供 L006 备战态跨系统静态互斥守卫与断线/进决赛房自动解锁入口。
// 【上游入口与下游输出】供副本、交易、自动战斗与会话断线/决赛拉人处静态查询或释放 l006_pvp_awaiting_state 锁。
// 【线程模型与不变量】所有查询均只读零写盘；自动释放走原子事务并绕过切换冷却与频控，保证不产生幽灵锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增互斥维度或修改释放时机后运行 L006PvpAwaitingTest。
package org.jfzr.expansion.l006;

import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l006.L006PvpAwaitingService.AwaitingReleaseResult;

public final class L006AwaitingMutexGuard {
  public static final int RESULT_ALLOWED = 0;
  public static final int ERR_BLOCKED_BY_PVP_AWAITING = 10;

  public record MutexDecision(boolean allowed, int errorCode, String reason) {
    public static MutexDecision allow() {
      return new MutexDecision(true, RESULT_ALLOWED, "ALLOWED");
    }

    public static MutexDecision block(String reason) {
      return new MutexDecision(false, ERR_BLOCKED_BY_PVP_AWAITING, reason);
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
    return checkTradeInitiation(dao, initiatorId, targetId).allowed();
  }

  public static boolean canEnterAutoBattle(P12WaveStateDao dao, int characterId) {
    return checkAutoBattleEntry(dao, characterId).allowed();
  }

  public static MutexDecision checkDungeonEntry(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return MutexDecision.block("INVALID_MUTEX_ARGUMENTS");
    }
    if (L006PvpAwaitingService.isPvpAwaiting(dao, characterId)) {
      return MutexDecision.block("PVP_AWAITING_BLOCKS_DUNGEON");
    }
    return MutexDecision.allow();
  }

  public static MutexDecision checkTradeInitiation(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return MutexDecision.block("INVALID_MUTEX_ARGUMENTS");
    }
    if (L006PvpAwaitingService.isPvpAwaiting(dao, characterId)) {
      return MutexDecision.block("PVP_AWAITING_BLOCKS_TRADE");
    }
    return MutexDecision.allow();
  }

  public static MutexDecision checkTradeInitiation(
      P12WaveStateDao dao, int initiatorId, int targetId) {
    if (dao == null || initiatorId <= 0 || targetId <= 0) {
      return MutexDecision.block("INVALID_MUTEX_ARGUMENTS");
    }
    if (L006PvpAwaitingService.isAnyPvpAwaiting(dao, initiatorId, targetId)) {
      return MutexDecision.block("PVP_AWAITING_BLOCKS_TRADE");
    }
    return MutexDecision.allow();
  }

  public static MutexDecision checkAutoBattleEntry(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return MutexDecision.block("INVALID_MUTEX_ARGUMENTS");
    }
    if (L006PvpAwaitingService.isPvpAwaiting(dao, characterId)) {
      return MutexDecision.block("PVP_AWAITING_BLOCKS_AUTOBATTLE");
    }
    return MutexDecision.allow();
  }

  public static AwaitingReleaseResult onDisconnect(P12WaveStateDao dao, int characterId) {
    return L006PvpAwaitingService.releaseLock(dao, characterId, "DISCONNECT");
  }

  public static AwaitingReleaseResult onFinalsRoomEntered(P12WaveStateDao dao, int characterId) {
    return L006PvpAwaitingService.releaseLock(dao, characterId, "FINALS_ROOM_ENTERED");
  }
}
