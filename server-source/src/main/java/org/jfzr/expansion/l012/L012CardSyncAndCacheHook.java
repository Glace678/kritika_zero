// 【模块职责】封装 L012 卡牌写操作提交后的被动属性缓存失效与角色状态同步触发钩子。
// 【上游入口与下游输出】供卡牌写路径与 0x4FBB 处理器在事务提交后调用；下游触发 CollectionPassiveService 与 ActorEquipmentStatusSync。
// 【线程模型与不变量】无状态不可变实例线程安全；仅在事务成功后执行失效与同步，回调缺省为空安全 no-op 不抛 NPE。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更卡牌同步操作码集合后须同步运行 L012SyncAndUseCardItemTest。
package org.jfzr.expansion.l012;

import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.LongConsumer;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.WearSync;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.session.Session;

/**
 * Post-commit hook for L012 card write operations. Invalidates account-level passive collection
 * cache and triggers real-time actor status sync for authoritative card mutation opcodes.
 */
public final class L012CardSyncAndCacheHook {
  /** Authoritative card opcodes whose committed mutations require character status sync. */
  public static final Set<Integer> L012_CARD_STATUS_SYNC_OPCODES =
      Set.of(0x544F, 0x9510, 0xF3B8, 0x1CDC, 0x9077, 0x135B, 0x7151, 0x4FBB);

  private static final L012CardSyncAndCacheHook DEFAULT_INSTANCE =
      new L012CardSyncAndCacheHook(
          CollectionPassiveService::invalidateAccount, L012CardSyncAndCacheHook::publishOnline);

  private final LongConsumer passiveCacheInvalidator;
  private final BiConsumer<GameContext, Session> statusSyncPublisher;
  private final boolean requireOnlineContext;

  /** Outcome of a post-commit hook invocation for callers and diagnostics. */
  public record SyncOutcome(boolean cacheInvalidated, boolean statusSyncTriggered) {}

  private L012CardSyncAndCacheHook(
      LongConsumer passiveCacheInvalidator,
      BiConsumer<GameContext, Session> statusSyncPublisher,
      boolean requireOnlineContext) {
    this.passiveCacheInvalidator = passiveCacheInvalidator;
    this.statusSyncPublisher = statusSyncPublisher;
    this.requireOnlineContext = requireOnlineContext;
  }

  private L012CardSyncAndCacheHook(
      LongConsumer passiveCacheInvalidator,
      BiConsumer<GameContext, Session> statusSyncPublisher) {
    this(passiveCacheInvalidator, statusSyncPublisher, true);
  }

  /** Returns the default production hook wired to CollectionPassiveService and status sync. */
  public static L012CardSyncAndCacheHook defaultHook() {
    return DEFAULT_INSTANCE;
  }

  /**
   * Creates a hook with custom callbacks. Either callback may be {@code null} (treated as a safe
   * no-op in offline or unit-test environments).
   */
  public static L012CardSyncAndCacheHook of(
      LongConsumer passiveCacheInvalidator,
      BiConsumer<GameContext, Session> statusSyncPublisher) {
    return new L012CardSyncAndCacheHook(passiveCacheInvalidator, statusSyncPublisher, false);
  }

  /** Returns true if the given opcode belongs to {@link #L012_CARD_STATUS_SYNC_OPCODES}. */
  public static boolean requiresStatusSync(int opcode) {
    return L012_CARD_STATUS_SYNC_OPCODES.contains(opcode);
  }

  /** Convenience static entry using the default production hook. */
  public static SyncOutcome afterCommit(
      long accountId, int opcode, boolean succeeded, GameContext ctx, Session session) {
    return DEFAULT_INSTANCE.onCardWriteCommitted(accountId, opcode, succeeded, ctx, session);
  }

  /** Null-safe passive cache invalidation for the given account. */
  public boolean invalidateAccount(long accountId) {
    if (accountId <= 0 || passiveCacheInvalidator == null) {
      return false;
    }
    passiveCacheInvalidator.accept(accountId);
    return true;
  }

  /**
   * Runs post-commit passive cache invalidation and, when the opcode requires status sync, pushes
   * a real-time actor status sync frame.
   */
  public SyncOutcome onCardWriteCommitted(
      long accountId, int opcode, boolean succeeded, GameContext ctx, Session session) {
    if (!succeeded) {
      return new SyncOutcome(false, false);
    }
    boolean cacheInvalidated = invalidateAccount(accountId);
    boolean statusTriggered = triggerStatusSync(opcode, ctx, session);
    return new SyncOutcome(cacheInvalidated, statusTriggered);
  }

  private boolean triggerStatusSync(int opcode, GameContext ctx, Session session) {
    if (!requiresStatusSync(opcode) || statusSyncPublisher == null) {
      return false;
    }
    if (requireOnlineContext && !isOnlineSessionReady(ctx, session)) {
      return false;
    }
    statusSyncPublisher.accept(ctx, session);
    return true;
  }

  private static boolean isOnlineSessionReady(GameContext ctx, Session session) {
    return ctx != null && session != null && WearSync.selected(ctx, session);
  }

  private static void publishOnline(GameContext ctx, Session session) {
    if (isOnlineSessionReady(ctx, session)) {
      ActorEquipmentStatusSync.publish(ctx, session);
    }
  }
}
