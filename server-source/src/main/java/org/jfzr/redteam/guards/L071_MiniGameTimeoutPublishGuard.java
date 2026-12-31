// 【模块职责】提供 L071 小游戏超时结算原子发布守卫，保证广播快照消费完成后再清理房间与序列号映射。
// 【上游入口与下游输出】供 PartyMiniGameService.processTimeouts 与回归测试编排调用，经 PartyMiniGameBroadcaster 下发结算帧。
// 【线程模型与不变量】全静态无状态工具；同场结算严格先发布后清理，即便发布异常也在 finally 内执行清理防止映射泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更编排顺序或清理契约后必须执行 server-source/build.py 与 L071_MiniGameTimeoutTest。
package org.jfzr.redteam.guards;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongConsumer;
import java.util.function.LongFunction;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.PartyMiniGameBroadcaster;
import org.jfzr.session.Session;

/**
 * L071 小游戏超时结算原子发布胶囊。
 *
 * <p>修复 {@code PartyMiniGameService.processTimeouts} 在调用 {@code publishTimeoutSettledMatch}
 * 之前先行清空 {@code MATCH_PLAYER_SERIALS} 与 {@code PartyMiniGameBroadcaster.clearRoom}
 * 导致的二次 {@code clearRoom} 空集合丢包缺陷。
 */
public final class L071_MiniGameTimeoutPublishGuard {
  private L071_MiniGameTimeoutPublishGuard() {}

  /** 有序发布与清理执行结果。 */
  public record PublishResult(
      boolean executed, long matchId, boolean published, boolean cleaned) {}

  /** 超时结算广播与清理汇总。 */
  public record DeliverySummary(
      long matchId,
      int recipientCount,
      int frameCount,
      int deliveredPackets,
      boolean roomCleared,
      boolean serialsCleared) {}

  /**
   * 强制按「先发布、后清理」顺序执行单场小游戏超时结算。
   *
   * <p>保证 {@code publisher} 在 {@code MATCH_PLAYER_SERIALS} 与广播房间映射仍完整时完成编码与发包；
   * 无论 {@code publisher} 正常返回还是抛出异常，{@code cleaner} 都会在 {@code finally} 中执行。
   */
  public static PublishResult settleAndClearInOrder(
      long matchId, LongConsumer publisher, LongConsumer cleaner) {
    Objects.requireNonNull(publisher, "publisher");
    Objects.requireNonNull(cleaner, "cleaner");
    if (matchId <= 0L) {
      return new PublishResult(false, matchId, false, false);
    }
    boolean published = false;
    Throwable publishFailure = null;
    try {
      publisher.accept(matchId);
      published = true;
    } catch (Throwable failure) {
      publishFailure = failure;
      throw failure;
    } finally {
      runCleanerSafely(matchId, cleaner, publishFailure);
    }
    return new PublishResult(true, matchId, published, true);
  }

  /** 无参回调重载，便于直接包裹已有闭包。 */
  public static PublishResult settleAndClearInOrder(
      long matchId, Runnable publisher, Runnable cleaner) {
    Objects.requireNonNull(publisher, "publisher");
    Objects.requireNonNull(cleaner, "cleaner");
    return settleAndClearInOrder(
        matchId,
        ignored -> publisher.run(),
        ignored -> cleaner.run());
  }

  /**
   * 面向 {@link PartyMiniGameBroadcaster} 的标准超时结算发布模板：
   *
   * <ol>
   *   <li>在 {@code MATCH_PLAYER_SERIALS} 与房间映射仍存活时调用 {@code frameBuilder} 构造结算帧；
   *   <li>仅调用一次 {@link PartyMiniGameBroadcaster#clearRoom(long)} 原子取出接收者快照；
   *   <li>向快照内全部成员按序下发结算帧（如 {@code S2C_END_EVENT_STAGE} 与 {@code S2C_END}）；
   *   <li>在 {@code finally} 清理阶段注销 {@code MATCH_PLAYER_SERIALS} 并兜底清理房间映射。
   * </ol>
   */
  public static DeliverySummary publishTimeoutFramesAndClear(
      long matchId, LongFunction<List<Packet>> frameBuilder, LongConsumer serialCleaner) {
    Objects.requireNonNull(frameBuilder, "frameBuilder");
    Objects.requireNonNull(serialCleaner, "serialCleaner");
    if (matchId <= 0L) {
      return new DeliverySummary(matchId, 0, 0, 0, false, false);
    }
    int[] metrics = new int[3];
    boolean[] flags = new boolean[2];
    settleAndClearInOrder(
        matchId,
        id -> deliverFramesSnapshot(id, frameBuilder, metrics, flags),
        id -> clearSerialsAndRoom(id, serialCleaner, flags));
    return new DeliverySummary(
        matchId, metrics[0], metrics[1], metrics[2], flags[0], flags[1]);
  }

  private static void deliverFramesSnapshot(
      long matchId, LongFunction<List<Packet>> frameBuilder, int[] metrics, boolean[] flags) {
    List<Packet> frames = frameBuilder.apply(matchId);
    Map<Integer, Session> recipients = PartyMiniGameBroadcaster.clearRoom(matchId);
    flags[0] = !PartyMiniGameBroadcaster.hasRoom(matchId);
    metrics[0] = recipients.size();
    if (frames == null || frames.isEmpty()) {
      return;
    }
    int validFrames = 0;
    for (Packet frame : frames) {
      if (frame == null) {
        continue;
      }
      validFrames++;
      PartyMiniGameBroadcaster.deliverToMap(recipients, 0, frame);
    }
    metrics[1] = validFrames;
    metrics[2] = validFrames * recipients.size();
  }

  private static void clearSerialsAndRoom(
      long matchId, LongConsumer serialCleaner, boolean[] flags) {
    try {
      serialCleaner.accept(matchId);
      flags[1] = true;
    } finally {
      PartyMiniGameBroadcaster.clearRoom(matchId);
      flags[0] = !PartyMiniGameBroadcaster.hasRoom(matchId);
    }
  }

  private static void runCleanerSafely(
      long matchId, LongConsumer cleaner, Throwable publishFailure) {
    try {
      cleaner.accept(matchId);
    } catch (Throwable cleanFailure) {
      if (publishFailure != null) {
        publishFailure.addSuppressed(cleanFailure);
        return;
      }
      throw cleanFailure;
    }
  }
}
