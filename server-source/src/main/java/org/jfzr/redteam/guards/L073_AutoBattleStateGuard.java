/* 【模块职责】自动对战房状态机守卫胶囊，校验下一局开启阶段白名单、未领结算回执入房拦截与战斗锁定判定。
 * 【上游入口与下游输出】供 AutoBattleRooms.startNextRound/create/join 单行接入，拒绝时返回 false 或抛出 BusinessRejectionException。
 * 【线程模型与不变量】无状态纯函数工具类，天然线程安全；默认 fail-closed，仅终态且双方就绪才允许开启下一局。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更阶段白名单或锁定规则后运行 L073_AutoBattleStateGuardTest 与 PvpArenaBettingFuzzTest。
 */

package org.jfzr.redteam.guards;

import java.util.Locale;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

public final class L073_AutoBattleStateGuard {
  public static final String PHASE_LOBBY = "LOBBY";
  public static final String PHASE_CARD_SELECT = "CARD_SELECT";
  public static final String PHASE_POSITIONED = "POSITIONED";
  public static final String PHASE_BATTLE_ACTIVE = "BATTLE_ACTIVE";
  public static final String PHASE_ROUND_ENDED = "ROUND_ENDED";
  public static final String PHASE_ROUND_FINISHED = "ROUND_FINISHED";
  public static final String PHASE_SETTLED = "SETTLED";

  private static final Set<String> ALLOWED_NEXT_ROUND_PHASES =
      Set.of(PHASE_SETTLED, PHASE_ROUND_ENDED, PHASE_ROUND_FINISHED);
  private static final Set<String> COMBAT_LOCKED_SEAT_STATES =
      Set.of("LOCKED", "POSITIONED");

  private L073_AutoBattleStateGuard() {}

  /**
   * 校验当前房间阶段与双方就绪状态是否允许执行 StartNextRound（0xD121）。
   * 仅当房间处于终态白名单（SETTLED / ROUND_ENDED / ROUND_FINISHED）且双方均已确认就绪时放行，
   * 严禁在 LOBBY、CARD_SELECT、POSITIONED、BATTLE_ACTIVE 或未知阶段重置席位。
   */
  public static boolean canStartNextRound(
      String currentPhase, boolean actorReady, boolean opponentReady) {
    if (!actorReady || !opponentReady) {
      return false;
    }
    return isTerminalPhase(currentPhase);
  }

  /**
   * 校验角色是否允许建房（CreateRoom）或入房（JoinRoom）。
   * 存在未领取结算回执（hasPendingReceipt == true）时一律拒绝，防止房间陷入软锁死。
   */
  public static boolean canEnterOrCreateRoom(boolean hasPendingReceipt) {
    return !hasPendingReceipt;
  }

  /**
   * 判断房间阶段是否属于允许开启下一局的终态白名单。
   */
  public static boolean isTerminalPhase(String phase) {
    String normalized = normalizeToken(phase);
    return !normalized.isEmpty() && ALLOWED_NEXT_ROUND_PHASES.contains(normalized);
  }

  /**
   * 纵深战斗锁定判定：席位已锁卡/布阵，或房间阶段处于 BATTLE_ACTIVE 时均视为战斗锁定态。
   */
  public static boolean isCombatLocked(String seatState, String roomPhase) {
    String normalizedSeat = normalizeToken(seatState);
    if (COMBAT_LOCKED_SEAT_STATES.contains(normalizedSeat)) {
      return true;
    }
    return PHASE_BATTLE_ACTIVE.equals(normalizeToken(roomPhase));
  }

  /**
   * 次日单行接线入口：在 AutoBattleRooms.startNextRound 中校验阶段白名单与双方就绪态。
   */
  public static void requireCanStartNextRound(
      String currentPhase, boolean actorReady, boolean opponentReady) {
    if (!canStartNextRound(currentPhase, actorReady, opponentReady)) {
      throw new BusinessRejectionException(
          "start next round rejected: phase=" + normalizeToken(currentPhase));
    }
  }

  /**
   * 次日单行接线入口：在 AutoBattleRooms.create 与 join 中校验角色无未领结算回执。
   */
  public static void requireCanEnterOrCreateRoom(boolean hasPendingReceipt) {
    if (!canEnterOrCreateRoom(hasPendingReceipt)) {
      throw new BusinessRejectionException(
          "settlement receipt pending; claim reward before entering or creating room");
    }
  }

  private static String normalizeToken(String raw) {
    if (raw == null) {
      return "";
    }
    return raw.trim().toUpperCase(Locale.ROOT);
  }
}
