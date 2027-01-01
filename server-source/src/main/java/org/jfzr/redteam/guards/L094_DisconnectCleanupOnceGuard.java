// 【模块职责】提供基于弱引用会话与角色切换代次的断线清理单次防重入胶囊，阻止在线模式与觉醒态清理被双入口重复执行。
// 【上游入口与下游输出】供 GameHandler.onDisconnect/cleanEvictedSharedState 与 SessionGatewayRouter.detachCharacterRuntime 接线调用；输出布尔领取结果并透传清理异常。
// 【线程模型与不变量】WeakHashMap 仅在细粒度锁下检索会话槽，单会话状态原子领取后立即释放锁再执行回调，避免锁顺序反转与 64+ 并发阻塞；同角色代次仅执行 1 次。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改角色代次或未选角边界后，须运行 server-source/build.py 与 L094_DisconnectCleanupOnceTest 回归验证。
package org.jfzr.redteam.guards;

import java.util.Objects;
import java.util.WeakHashMap;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * L094 断线清理单次执行防重入胶囊。
 *
 * <p>针对 {@code GameHandler.onDisconnect}/{@code cleanEvictedSharedState} 与
 * {@code SessionGatewayRouter.detachCharacterRuntime} 各自凭独立闸门重复触发
 * {@code cleanupOnlineModesOnDisconnect}（2 次）与 {@code clearAwakeningState}（3 次）的缺陷，
 * 在会话维度按 (Session 弱引用, characterId, 角色切换代次) 严格保证每轮断线或顶号仅执行 1 次。
 */
public final class L094_DisconnectCleanupOnceGuard {
  private static final Logger log =
      LoggerFactory.getLogger(L094_DisconnectCleanupOnceGuard.class);

  private static final L094_DisconnectCleanupOnceGuard SHARED =
      new L094_DisconnectCleanupOnceGuard();

  private final Object stateLock = new Object();
  private final WeakHashMap<Session, SessionCleanupState> sessionStates = new WeakHashMap<>();

  public L094_DisconnectCleanupOnceGuard() {}

  /** 返回默认共享守卫实例，便于次日最小侵入接线。 */
  public static L094_DisconnectCleanupOnceGuard shared() {
    return SHARED;
  }

  /**
   * 保证同一会话当前角色代次的在线模式清理（5 组 SQLite 事务及附属状态）仅执行 1 次。
   *
   * <p>未选角会话（{@code session == null || session.characterId() <= 0}）保持原样空操作，
   * 不提前消耗防重入标记，也不影响后续选角后的断线清理。
   */
  public boolean runOnlineModesCleanupOnce(Session session, Runnable cleanup) {
    Objects.requireNonNull(cleanup, "cleanup");
    if (session == null) {
      return false;
    }
    int characterId = session.characterId();
    if (characterId <= 0) {
      return false;
    }
    SessionCleanupState state = getOrCreateState(session);
    if (!state.tryClaimOnlineModes(characterId)) {
      log.debug(
          "[L094] 跳过重复在线模式断线清理 session={} characterId={}",
          session.id(),
          characterId);
      return false;
    }
    cleanup.run();
    return true;
  }

  /**
   * 保证同一会话当前角色代次的觉醒态清理（{@code Phase8GameplayRouter.clearAwakeningState}）仅执行 1 次。
   *
   * <p>未选角会话（{@code session == null || session.characterId() <= 0}）直接返回 {@code false}，
   * 不提前消耗防重入标记。
   */
  public boolean clearAwakeningOnce(Session session, Runnable clear) {
    Objects.requireNonNull(clear, "clear");
    if (session == null) {
      return false;
    }
    int characterId = session.characterId();
    if (characterId <= 0) {
      return false;
    }
    SessionCleanupState state = getOrCreateState(session);
    if (!state.tryClaimAwakening(characterId)) {
      log.debug(
          "[L094] 跳过重复觉醒态断线清理 session={} characterId={}",
          session.id(),
          characterId);
      return false;
    }
    clear.run();
    return true;
  }

  /**
   * 在同一会话切换角色（如 {@code Session.resetCharacterRuntimeState()} 或返回选角列表）时推进代次，
   * 确保新选角色或同角色重选（A -> -1 -> A）断线时可重新触发 1 次清理。
   */
  public void resetForCharacterSwitch(Session session) {
    if (session == null) {
      return;
    }
    SessionCleanupState state = getExistingState(session);
    if (state != null) {
      state.advanceGeneration();
    }
  }

  /** 显式移除已彻底关闭连接的会话跟踪记录；未显式调用时仍由 WeakHashMap 在 GC 后自动回收。 */
  public boolean forget(Session session) {
    if (session == null) {
      return false;
    }
    synchronized (stateLock) {
      return sessionStates.remove(session) != null;
    }
  }

  /** 查询指定会话当前角色是否已领取过在线模式断线清理（诊断与测试断言用）。 */
  public boolean isOnlineModesCleaned(Session session) {
    if (session == null || session.characterId() <= 0) {
      return false;
    }
    SessionCleanupState state = getExistingState(session);
    return state != null && state.isOnlineModesCleaned(session.characterId());
  }

  /** 查询指定会话当前角色是否已领取过觉醒态断线清理（诊断与测试断言用）。 */
  public boolean isAwakeningCleared(Session session) {
    if (session == null || session.characterId() <= 0) {
      return false;
    }
    SessionCleanupState state = getExistingState(session);
    return state != null && state.isAwakeningCleared(session.characterId());
  }

  /** 返回当前弱引用映射中的活跃会话记录数（诊断与测试断言用）。 */
  public int trackedSessionCount() {
    synchronized (stateLock) {
      return sessionStates.size();
    }
  }

  private SessionCleanupState getOrCreateState(Session session) {
    synchronized (stateLock) {
      SessionCleanupState existing = sessionStates.get(session);
      if (existing != null) {
        return existing;
      }
      SessionCleanupState created = new SessionCleanupState();
      sessionStates.put(session, created);
      return created;
    }
  }

  private SessionCleanupState getExistingState(Session session) {
    synchronized (stateLock) {
      return sessionStates.get(session);
    }
  }

  private static final class SessionCleanupState {
    private long generation = 0L;
    private int onlineModesClaimedCharId = 0;
    private long onlineModesClaimedGen = -1L;
    private int awakeningClaimedCharId = 0;
    private long awakeningClaimedGen = -1L;

    synchronized boolean tryClaimOnlineModes(int characterId) {
      if (onlineModesClaimedGen == generation && onlineModesClaimedCharId == characterId) {
        return false;
      }
      onlineModesClaimedGen = generation;
      onlineModesClaimedCharId = characterId;
      return true;
    }

    synchronized boolean tryClaimAwakening(int characterId) {
      if (awakeningClaimedGen == generation && awakeningClaimedCharId == characterId) {
        return false;
      }
      awakeningClaimedGen = generation;
      awakeningClaimedCharId = characterId;
      return true;
    }

    synchronized void advanceGeneration() {
      generation++;
      onlineModesClaimedCharId = 0;
      awakeningClaimedCharId = 0;
    }

    synchronized boolean isOnlineModesCleaned(int characterId) {
      return onlineModesClaimedGen == generation && onlineModesClaimedCharId == characterId;
    }

    synchronized boolean isAwakeningCleared(int characterId) {
      return awakeningClaimedGen == generation && awakeningClaimedCharId == characterId;
    }
  }
}
