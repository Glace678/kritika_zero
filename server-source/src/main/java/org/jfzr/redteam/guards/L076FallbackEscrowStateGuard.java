// 【模块职责】提供内存回退交易路径的状态机放物守卫、1000ms 冷却下限、同 UID 独占防双花与严格 CAS 索引清理。
// 【上游入口与下游输出】供 P12SocialService、TradeSettlements、TradeEscrowBook 在回退路径挂载调用，无外部副作用。
// 【线程模型与不变量】并发安全；先锁 TRADE_TO_RESERVED_UIDS 再 CAS 更新 RESERVED_UID_TO_TRADE，杜绝索引撕裂与同 UID 双花。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改状态白名单、冷却下限或 CAS 语义后必须复跑 TradeDoubleSpendRaceTest。

package org.jfzr.redteam.guards;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.jfzr.economy.TradeTransactionService;

/**
 * 内存回退交易路径生产级防御胶囊（L076）。
 *
 * <p>用于零冲突加固 {@code P12SocialService} / {@code TradeSettlements} / {@code TradeEscrowBook}
 * 在 {@code -Djfzr.p12.stockSync=false} 或 {@code channel == null} 触发回退路径时的状态机与并发一致性：
 * <ul>
 *   <li>放物状态机守卫：严格仅允许 {@code OPEN}/{@code ESCROW} 状态的合法参与者放物；</li>
 *   <li>冷却下限钳位：与主路径 {@link TradeTransactionService#MIN_CONFIRM_COOLDOWN_MS}（1000ms）对齐；</li>
 *   <li>回退 UID 独占占用与释放：基于 {@code ConcurrentHashMap.putIfAbsent} 与 CAS 移除防止同 UID 重复结算；</li>
 *   <li>角色索引严格 CAS 清理：基于 {@code remove(key, value)} 防止断线清理误删重连新交易映射。</li>
 * </ul>
 */
public final class L076FallbackEscrowStateGuard {
  public static final long MIN_CONFIRM_COOLDOWN_MS =
      TradeTransactionService.MIN_CONFIRM_COOLDOWN_MS;

  private static final String STATUS_OPEN = "OPEN";
  private static final String STATUS_ESCROW = "ESCROW";
  private static final String STATUS_COMMITTED = "COMMITTED";
  private static final String STATUS_ROLLED_BACK = "ROLLED_BACK";
  private static final String STATUS_CONSERVATION_ERROR = "CONSERVATION_ERROR";

  private static final ConcurrentHashMap<Long, String> RESERVED_UID_TO_TRADE =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<String, Set<Long>> TRADE_TO_RESERVED_UIDS =
      new ConcurrentHashMap<>();

  private L076FallbackEscrowStateGuard() {}

  /**
   * 校验回退路径放物状态流转是否合法。
   *
   * <p>严格仅允许 {@code OPEN} 与 {@code ESCROW} 状态的合法参与者放物，拒绝
   * {@code PENDING}/{@code LOCKED}/{@code COMMITTED}/{@code ROLLED_BACK} 及未知或空状态。
   */
  public static boolean validatePutItemTransition(String currentStatus, boolean isParticipant) {
    if (!isParticipant || currentStatus == null) {
      return false;
    }
    return STATUS_OPEN.equals(currentStatus) || STATUS_ESCROW.equals(currentStatus);
  }

  /**
   * 将回退路径确认冷却时间钳位到不低于主路径常量 {@link #MIN_CONFIRM_COOLDOWN_MS}（1000ms）。
   */
  public static long clampConfirmCooldownMs(long configuredMs) {
    return Math.max(MIN_CONFIRM_COOLDOWN_MS, configuredMs);
  }

  /**
   * 计算钳位后的剩余确认冷却时间（毫秒）。
   */
  public static long remainingConfirmCooldownMs(
      long offerUpdatedMs, long nowMs, long configuredCooldownMs) {
    if (offerUpdatedMs <= 0L) {
      return 0L;
    }
    long effectiveCooldownMs = clampConfirmCooldownMs(configuredCooldownMs);
    long elapsedMs = Math.max(0L, nowMs - offerUpdatedMs);
    if (elapsedMs >= effectiveCooldownMs) {
      return 0L;
    }
    return effectiveCooldownMs - elapsedMs;
  }

  /**
   * 为指定回退交易原子独占道具 UID，防止同 UID 跨交易或重复确认双花。
   *
   * <p>调用方在交易取消、异常中止、结算完成或角色断线时，必须在 {@code finally} 中调用
   * {@link #releaseFallbackTradeUids(String)} 释放占用。
   */
  public static boolean tryReserveFallbackItemUid(String tradeId, long itemUid) {
    if (tradeId == null || tradeId.isBlank() || itemUid <= 0L) {
      return false;
    }
    boolean[] reserved = new boolean[1];
    TRADE_TO_RESERVED_UIDS.compute(
        tradeId,
        (id, uids) -> {
          if (RESERVED_UID_TO_TRADE.putIfAbsent(itemUid, id) != null) {
            return uids;
          }
          Set<Long> target = uids == null ? ConcurrentHashMap.newKeySet() : uids;
          target.add(itemUid);
          reserved[0] = true;
          return target;
        });
    return reserved[0];
  }

  /**
   * 幂等释放指定回退交易占用的全部道具 UID（基于 {@code remove(key, value)} 严格 CAS）。
   *
   * @return 实际释放的 UID 数量
   */
  public static int releaseFallbackTradeUids(String tradeId) {
    if (tradeId == null || tradeId.isBlank()) {
      return 0;
    }
    int[] released = new int[1];
    TRADE_TO_RESERVED_UIDS.computeIfPresent(
        tradeId,
        (id, uids) -> {
          for (Long uid : uids) {
            if (RESERVED_UID_TO_TRADE.remove(uid, id)) {
              released[0]++;
            }
          }
          return null;
        });
    return released[0];
  }

  /**
   * 查询指定 UID 当前是否已被某笔回退交易占用。
   */
  public static boolean isFallbackItemUidReserved(long itemUid) {
    return itemUid > 0L && RESERVED_UID_TO_TRADE.containsKey(itemUid);
  }

  /**
   * 查询占用指定 UID 的回退交易 ID，未占用时返回 {@code null}。
   */
  public static String reservedTradeIdForUid(long itemUid) {
    return itemUid > 0L ? RESERVED_UID_TO_TRADE.get(itemUid) : null;
  }

  /**
   * 严格 CAS 清理 {@code charId -> tradeId} 映射（{@code Long} 键版本），防止旧交易断线清理误删重连新交易。
   */
  public static boolean safeRemoveCharIndex(
      ConcurrentMap<Long, String> charToTrade, long charId, String expectedTradeId) {
    if (charToTrade == null || charId <= 0L
        || expectedTradeId == null || expectedTradeId.isEmpty()) {
      return false;
    }
    return charToTrade.remove(charId, expectedTradeId);
  }

  /**
   * 严格 CAS 清理 {@code charId -> tradeId} 映射（{@code Integer} 键重载，适配 {@code TradeEscrowBook}）。
   */
  public static boolean safeRemoveCharIndex(
      ConcurrentMap<Integer, String> charToTrade, int charId, String expectedTradeId) {
    if (charToTrade == null || charId <= 0
        || expectedTradeId == null || expectedTradeId.isEmpty()) {
      return false;
    }
    return charToTrade.remove(charId, expectedTradeId);
  }

  /**
   * 判断交易状态是否已进入终态。
   */
  public static boolean isTerminalStatus(String status) {
    return STATUS_COMMITTED.equals(status)
        || STATUS_ROLLED_BACK.equals(status)
        || STATUS_CONSERVATION_ERROR.equals(status);
  }

  /**
   * 校验延迟 {@code persistEscrow} 是否允许将交易写入 {@code TRADE_DAOS}。
   *
   * <p>已终结交易或已从活跃簿移除的交易严禁回填 {@code TRADE_DAOS}，防止内存泄漏与非终态倒退。
   */
  public static boolean canTrackTradeDao(String status, boolean stillActiveInBook) {
    if (!stillActiveInBook || status == null || status.isBlank()) {
      return false;
    }
    return !isTerminalStatus(status);
  }
}
